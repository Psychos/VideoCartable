package fr.mollet.petitevideo

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** La limite d'Educartable : le fichier produit fait TOUJOURS strictement moins que ça. */
const val TAILLE_MAX = 50_000_000L

/**
 * Compresse une vidéo en MP4 H.264/AAC pour qu'elle passe sous [TAILLE_MAX].
 *
 * Règles (demandées par Olivier) :
 * - côté court > 720 px → ramené à 720 (720p), sinon résolution d'origine ;
 * - option « garder la résolution d'origine » : aucun redimensionnement ;
 * - plus de 30 images/s → 30 images/s ;
 * - le débit est calculé depuis la durée, puis la taille RÉELLE est vérifiée :
 *   si l'encodeur du téléphone a dépassé, on recommence avec un débit plus bas.
 */
@UnstableApi
class Compresseur(private val context: Context, private val ecouteur: Ecouteur) {

    interface Ecouteur {
        /** [passage] vaut 1, puis 2, 3… si le téléphone a dépassé la taille et qu'on recommence. */
        fun progression(pourcent: Int, passage: Int)
        fun termine(fichier: File, taille: Long, largeur: Int, hauteur: Int)
        fun echec(message: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private var transformer: Transformer? = null
    private var annule = false

    /** Nom unique : deux compressions ne peuvent jamais écrire dans le même fichier. */
    private val sortie = File(context.cacheDir, "sortie_${System.nanoTime()}.mp4")

    /** Fichier remis à l'écran, qui l'enregistre puis le supprime lui-même : ne plus y toucher. */
    private var livre = false

    private lateinit var infos: InfosVideo
    private var garderOrigine = false
    private var extrait: LongRange? = null
    private var debitVideo = 0
    private var essai = 0

    /** Passages faits à la résolution courante : (débit demandé, taille obtenue). */
    private val mesures = mutableListOf<Pair<Int, Long>>()

    // Résolution de sortie, choisie UNE fois au départ : les nouveaux passages ne baissent
    // que le débit (sinon une vidéo à 720p pouvait retomber à 540p au 2e passage).
    private var largeurSortie = 0
    private var hauteurSortie = 0

    /**
     * Convertit [uri], ou seulement l'extrait [extrait] (début/fin en ms) ; [lu] décrit
     * alors cet extrait (durée et taille de la partie, pas de la vidéo entière).
     */
    fun demarrer(uri: Uri, lu: InfosVideo, garderOrigine: Boolean, extrait: LongRange? = null) {
        this.garderOrigine = garderOrigine
        this.extrait = extrait
        infos = lu
        annule = false
        livre = false
        essai = 0
        mesures.clear()
        nettoyer()
        if (context.cacheDir.usableSpace < PLACE_MIN) {
            ecouteur.echec(
                "Il n'y a presque plus de place sur le téléphone. " +
                    "Supprimez quelques photos ou vidéos, puis recommencez."
            )
            return
        }
        debitVideo = debitInitial(lu)
        lancerEssai(uri)
    }

    fun annuler() {
        annule = true
        transformer?.cancel()
        transformer = null
        if (!livre) sortie.delete()
    }

    /** Supprime les fichiers laissés par une compression interrompue (appli tuée par Android). */
    private fun nettoyer() {
        val limite = System.currentTimeMillis() - 3_600_000L
        context.cacheDir.listFiles()?.forEach {
            if (it.name.startsWith("sortie") && it.lastModified() < limite) it.delete()
        }
    }

    // ---------------------------------------------------------------- calculs

    /** Débit vidéo (bits/s) pour que vidéo + son tiennent dans 90 % de la limite. */
    private fun debitInitial(i: InfosVideo): Int {
        val (l, h) = dimensions(i, budgetBrut(i).toInt())
        largeurSortie = l
        hauteurSortie = h
        return budgetVideo(i, l, h)
    }

    /** Budget borné par la qualité utile à cette résolution et par le débit de la source. */
    private fun budgetVideo(i: InfosVideo, l: Int, h: Int): Int {
        // Au-delà, la qualité ne s'améliore plus visiblement : inutile de grossir le fichier.
        val plafondQualite = (4_000_000.0 * l * h / (1280 * 720)).coerceIn(1_500_000.0, 12_000_000.0)
        // Jamais plus que la vidéo de départ (une vidéo déjà légère ne doit pas grossir).
        val debitSource = if (i.taille > 0) i.taille * 8 / secondes(i) else Double.MAX_VALUE
        return max(min(budgetBrut(i), min(plafondQualite, debitSource)).toInt(), DEBIT_VIDEO_MIN)
    }

    /** En dessous, l'image se dégrade trop : mieux vaut baisser la résolution. */
    private fun debitPlancher(l: Int, h: Int) = max(DEBIT_VIDEO_MIN, (l.toDouble() * h * 30 * 0.015).toInt())

    /**
     * Dernier recours quand l'encodeur ne veut pas descendre en débit : palier de résolution
     * inférieur (540, 480 puis 360). S'applique aussi avec « garder la résolution d'origine » :
     * la limite de 50 Mo passe avant tout.
     */
    private fun baisserResolution(suggestion: Int): Boolean {
        val courtActuel = min(largeurSortie, hauteurSortie)
        val courtOrigine = min(infos.largeur, infos.hauteur)
        val palier = intArrayOf(720, 540, 480, 360).firstOrNull { it < courtActuel } ?: return false
        val echelle = palier.toDouble() / courtOrigine
        val (l, h) = pair((infos.largeur * echelle).roundToInt(), (infos.hauteur * echelle).roundToInt())
        largeurSortie = l
        hauteurSortie = h
        // Les mesures faites à l'ancienne résolution ne valent plus rien.
        mesures.clear()
        // On repart du débit que les passages précédents ont jugé nécessaire (moins de pixels
        // à ce débit = meilleure image), sans descendre sous le plancher de la nouvelle taille.
        debitVideo = min(budgetVideo(infos, l, h), max(suggestion, debitPlancher(l, h)))
        Log.d(TAG, "Résolution abaissée à ${l}x$h, débit $debitVideo")
        return true
    }

    /**
     * Débit du passage suivant d'après les passages déjà faits à cette résolution.
     * Avec deux mesures, on estime la « réactivité » k de l'encodeur (taille ∝ débit^k) :
     * certains encodeurs (Exynos) ne suivent le débit demandé que de loin.
     * Renvoie null si l'encodeur ne réagit presque plus (inutile d'insister à cette résolution).
     */
    private fun prochainDebit(): Int? {
        val cible = TAILLE_MAX * CIBLE
        val (b2, s2) = mesures.last()
        var suivant = b2 * cible / s2
        if (mesures.size >= 2) {
            val (b1, s1) = mesures[mesures.size - 2]
            if (b1 != b2 && s1 > 0) {
                val k = ln(s2.toDouble() / s1) / ln(b2.toDouble() / b1)
                Log.d(TAG, "Réactivité de l'encodeur k = $k")
                if (k < 0.3) return null
                if (k <= 1.5) suivant = b2 * (cible / s2).pow(1.0 / k)
            }
        }
        return min(suivant, b2 * 0.85).toInt()
    }

    /**
     * Dimensions de sortie (paires). Côté court ramené à 720 ; si le débit ne suffit plus
     * pour du 720p correct (vidéo très longue), on descend à 540, 480 puis 360.
     */
    private fun dimensions(i: InfosVideo, debit: Int): Pair<Int, Int> {
        val court = min(i.largeur, i.hauteur)
        if (garderOrigine) return pair(i.largeur, i.hauteur)
        var cible = 720
        for (palier in intArrayOf(720, 540, 480, 360)) {
            cible = palier
            val l = i.largeur * palier.toDouble() / court
            val h = i.hauteur * palier.toDouble() / court
            if (debit >= l * h * 30 * 0.03) break
        }
        if (court <= cible) return pair(i.largeur, i.hauteur)
        val echelle = cible.toDouble() / court
        return pair((i.largeur * echelle).roundToInt(), (i.hauteur * echelle).roundToInt())
    }

    private fun pair(l: Int, h: Int) = Pair(l and 1.inv(), h and 1.inv())

    // ---------------------------------------------------------------- encodage

    private fun lancerEssai(uri: Uri) {
        essai++
        sortie.delete()
        val l = largeurSortie
        val h = hauteurSortie

        val effets = mutableListOf<Effect>()
        if (l != (infos.largeur and 1.inv()) || h != (infos.hauteur and 1.inv())) {
            effets += Presentation.createForWidthAndHeight(l, h, Presentation.LAYOUT_SCALE_TO_FIT)
        }
        if (infos.images > 31f) {
            effets += FrameDropEffect.createDefaultFrameDropEffect(30f)
        }

        val source = MediaItem.Builder().setUri(uri)
        extrait?.let {
            source.setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(it.first)
                    .setEndPositionMs(it.last)
                    .build()
            )
        }
        val element = EditedMediaItem.Builder(source.build())
            .setEffects(Effects(emptyList(), effets))
            .build()
        val composition = Composition.Builder(EditedMediaItemSequence(element))
            // Les vidéos HDR des téléphones récents sont converties en vidéo normale (lisible partout).
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()

        val encodeurs = DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(
                VideoEncoderSettings.Builder()
                    .setBitrate(debitVideo)
                    // Une image clé toutes les 2 s : moins coûteux en octets qu'une par seconde.
                    .setiFrameIntervalSeconds(2f)
                    .build()
            )
            .setRequestedAudioEncoderSettings(
                AudioEncoderSettings.Builder().setBitrate(DEBIT_AUDIO).build()
            )
            .build()

        val t = Transformer.Builder(context)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setEncoderFactory(encodeurs)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    fin(uri, l, h, exportResult)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException,
                ) {
                    if (annule) return
                    transformer = null
                    sortie.delete()
                    Log.w(TAG, "Passage $essai en échec", exportException)
                    ecouteur.echec(messageErreur(exportException))
                }
            })
            .build()
        transformer = t
        t.start(composition, sortie.absolutePath)
        suivreProgression(t)
    }

    private fun fin(uri: Uri, l: Int, h: Int, r: ExportResult) {
        if (annule) return
        transformer = null
        val taille = sortie.length()
        Log.d(
            TAG,
            "Passage $essai : ${l}x$h, demandé $debitVideo b/s, obtenu ${r.averageVideoBitrate} b/s " +
                "(${r.videoEncoderName}), $taille octets"
        )
        if (taille in 1 until TAILLE_MAX) {
            livre = true
            // L'encodeur peut avoir choisi une taille voisine : on annonce la vraie.
            val (rl, rh) = if (r.width > 0 && r.height > 0) {
                val petit = min(r.width, r.height)
                val grand = max(r.width, r.height)
                if (l >= h) grand to petit else petit to grand
            } else {
                l to h
            }
            ecouteur.termine(sortie, taille, rl, rh)
            return
        }
        if (essai >= ESSAIS_MAX || taille <= 0) {
            sortie.delete()
            ecouteur.echec("Impossible de descendre sous 50 Mo avec ce téléphone.")
            return
        }
        // L'encodeur a dépassé : on recalcule le débit d'après ce qu'il a réellement produit.
        mesures += debitVideo to taille
        val suivant = prochainDebit()
        if (suivant == null || suivant < debitPlancher(l, h)) {
            // Il ne descend plus assez (ou l'image deviendrait trop mauvaise) : moins de pixels.
            if (!baisserResolution(suivant ?: (debitVideo * 0.85).toInt())) {
                sortie.delete()
                ecouteur.echec("Impossible de descendre sous 50 Mo avec ce téléphone.")
                return
            }
        } else {
            debitVideo = suivant
        }
        lancerEssai(uri)
    }

    private fun messageErreur(e: ExportException): String =
        if (context.cacheDir.usableSpace < PLACE_MIN / 4) {
            "Il n'y a plus de place sur le téléphone. " +
                "Supprimez quelques photos ou vidéos, puis recommencez."
        } else {
            "Ce téléphone n'a pas réussi à convertir cette vidéo. Essayez une seconde fois.\n" +
                "(${e.errorCodeName})"
        }

    private fun suivreProgression(t: Transformer) {
        val porteur = ProgressHolder()
        val passage = essai
        main.post(object : Runnable {
            override fun run() {
                if (transformer !== t) return
                val etat = t.getProgress(porteur)
                val p = if (etat == Transformer.PROGRESS_STATE_AVAILABLE) porteur.progress else 0
                ecouteur.progression(p, passage)
                main.postDelayed(this, 500)
            }
        })
    }

    companion object {
        private fun secondes(i: InfosVideo) = max(i.dureeMs, 1000L) / 1000.0

        private fun budgetBrut(i: InfosVideo) = TAILLE_MAX * 8 * MARGE / secondes(i) - DEBIT_AUDIO_PREVU

        /** Vrai si la vidéo entière peut tenir dans un seul fichier (environ 20 minutes). */
        fun tientEnUnFichier(i: InfosVideo) = budgetBrut(i) >= DEBIT_VIDEO_MIN

        private const val MARGE = 0.90
        /** Taille visée lors d'un nouveau passage (marge sous la limite). */
        private const val CIBLE = 0.92
        private const val ESSAIS_MAX = 6
        private const val DEBIT_VIDEO_MIN = 150_000
        /** Le son est toujours réencodé à ce débit, quel que soit celui d'origine. */
        private const val DEBIT_AUDIO = 96_000
        /** Place réservée au son et à l'enveloppe MP4 dans le calcul. */
        private const val DEBIT_AUDIO_PREVU = 128_000
        /** Place libre exigée : un passage trop gros, puis la copie dans la galerie. */
        private const val PLACE_MIN = 300_000_000L
        private const val TAG = "VideoCartable"
    }
}
