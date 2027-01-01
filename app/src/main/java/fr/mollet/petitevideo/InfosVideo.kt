package fr.mollet.petitevideo

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import kotlin.math.ceil
import kotlin.math.max

/** Ce qu'on sait de la vidéo de départ. Largeur/hauteur = telles qu'affichées (rotation appliquée). */
data class InfosVideo(
    val dureeMs: Long,
    val largeur: Int,
    val hauteur: Int,
    val images: Float,
    /** En octets ; 0 si inconnue. */
    val taille: Long,
    /** MP4 H.264/AAC : lisible partout sans conversion. */
    val formatCourant: Boolean,
) {
    /** Déjà sous la limite et lisible partout : la reconvertir ne ferait que l'abîmer. */
    val passeDeja get() = formatCourant && taille in 1 until TAILLE_MAX

    /**
     * Nombre de parties conseillé : 1 jusqu'à 10 minutes (l'image reste correcte),
     * sinon assez de parties égales pour qu'aucune ne dépasse 10 minutes.
     */
    val partiesConseillees get() = max(1, ceil(dureeMs / PARTIE_MAX_MS).toInt())

    private companion object {
        const val PARTIE_MAX_MS = 600_000.0
    }
}

/** Lit la fiche d'une vidéo (à appeler hors du fil principal). Renvoie null si elle est illisible. */
fun lireInfos(context: Context, uri: Uri): InfosVideo? = try {
    analyser(context, uri).takeIf { it.dureeMs > 0 && it.largeur > 0 && it.hauteur > 0 }
} catch (e: Exception) {
    Log.w("VideoCartable", "Lecture impossible : $uri", e)
    null
}

private fun analyser(context: Context, uri: Uri): InfosVideo {
    var duree = 0L
    var l = 0
    var h = 0
    var nbImages = 0L
    var conteneur = ""
    val r = MediaMetadataRetriever()
    try {
        r.setDataSource(context, uri)
        duree = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
        l = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
        h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
        conteneur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE).orEmpty()
        nbImages = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toLongOrNull() ?: 0
        val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        if (rot == 90 || rot == 270) {
            val tmp = l; l = h; h = tmp
        }
    } finally {
        r.release()
    }

    // Cadence réelle par défaut : toutes les vidéos n'annoncent pas la leur.
    var images = if (nbImages > 0 && duree > 0) nbImages * 1000f / duree else 30f
    val formats = mutableListOf<String>()
    val ex = MediaExtractor()
    try {
        ex.setDataSource(context, uri, null)
        for (piste in 0 until ex.trackCount) {
            val f = ex.getTrackFormat(piste)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
            formats += mime
            if (mime.startsWith("video/") && f.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                images = try {
                    f.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
                } catch (e: ClassCastException) {
                    f.getFloat(MediaFormat.KEY_FRAME_RATE)
                }
            }
        }
    } catch (e: Exception) {
        // Pas grave : on garde les valeurs par défaut.
    } finally {
        ex.release()
    }

    var taille = 0L
    try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst() && !it.isNull(0)) taille = it.getLong(0)
        }
    } catch (e: Exception) {
        // Taille inconnue : elle ne sert qu'à ne pas grossir une vidéo déjà légère.
    }
    // Une vidéo est laissée telle quelle seulement si TOUT est au format lisible partout.
    val lisible = conteneur == "video/mp4" && formats.any { it == "video/avc" } &&
        formats.all { it == "video/avc" || it == "audio/mp4a-latm" || !(it.startsWith("video/") || it.startsWith("audio/")) }
    return InfosVideo(duree, l, h, images, taille, lisible)
}
