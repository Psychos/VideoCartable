package fr.mollet.petitevideo

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor

/** Ce que l'écran doit montrer. */
sealed interface Etat {
    data object Repos : Etat
    data class EnCours(val pourcent: Int, val texte: String, val annulable: Boolean = true) : Etat
    data class Fini(val videos: List<Uri>, val texte: String) : Etat
    data class Echec(val message: String) : Etat
}

/** État partagé entre le service et l'écran. Fil principal uniquement. */
object Conversion {
    var etat: Etat = Etat.Repos
        set(valeur) {
            field = valeur
            observateur?.invoke(valeur)
        }

    /** L'écran, quand il est visible ; null sinon. */
    var observateur: ((Etat) -> Unit)? = null
}

/**
 * Fait la conversion dans un service au premier plan : elle continue écran éteint,
 * dans une autre appli, ou si l'écran de VidéoCartable est fermé.
 */
@UnstableApi
class ServiceConversion : Service(), Compresseur.Ecouteur {

    private lateinit var compresseur: Compresseur
    private val main = Handler(Looper.getMainLooper())
    private var verrou: PowerManager.WakeLock? = null

    private lateinit var source: Uri
    private lateinit var infos: InfosVideo
    private var garderOrigine = false
    private var parties = 1
    private var partie = 1
    private var horodatage = ""
    private var actif = false

    private val enregistrees = mutableListOf<Uri>()
    private var tailleTotale = 0L

    private var passage = 0
    private var debutPassage = 0L
    private var dernierTexteNotifie = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        compresseur = Compresseur(this, this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_ARRETER -> if (actif) abandonner(Etat.Echec("Conversion arrêtée.")) else stopSelf()
            ACTION_DEMARRER -> {
                // Android exige l'affichage de la notification, même si on ignore la demande.
                premierPlan("Préparation…", 0)
                if (!actif) demarrer(intent)
            }
            else -> if (!actif) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun demarrer(intent: Intent) {
        val lu = aConvertir
        val uri = intent.data
        aConvertir = null
        if (lu == null || uri == null) {
            abandonner(Etat.Echec("Impossible de lire cette vidéo."))
            return
        }
        actif = true
        source = uri
        infos = lu
        garderOrigine = intent.getBooleanExtra(EXTRA_ORIGINALE, false)
        parties = intent.getIntExtra(EXTRA_PARTIES, 1).coerceAtLeast(1)
        partie = 1
        enregistrees.clear()
        tailleTotale = 0
        horodatage = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.FRANCE).format(Date())
        verrou = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VideoCartable:conversion")
            .apply { acquire(DUREE_MAX_MS) }
        lancerPartie()
    }

    private fun lancerPartie() {
        passage = 0
        if (parties == 1) {
            compresseur.demarrer(source, infos, garderOrigine)
            return
        }
        val debut = infos.dureeMs * (partie - 1) / parties
        val fin = infos.dureeMs * partie / parties
        compresseur.demarrer(
            source,
            infos.copy(dureeMs = fin - debut, taille = infos.taille / parties),
            garderOrigine,
            debut..fin,
        )
    }

    // ---------------------------------------------------------------- Compresseur.Ecouteur

    override fun progression(pourcent: Int, passage: Int) {
        if (!actif) return
        if (passage != this.passage) {
            this.passage = passage
            debutPassage = SystemClock.elapsedRealtime()
        }
        val titre = when {
            passage > 1 -> "Encore un petit effort…"
            parties > 1 -> "Partie $partie sur $parties…"
            else -> "Conversion…"
        }
        val texte = "$titre $pourcent %"
        val global = ((partie - 1) * 100 + pourcent) / parties
        val reste = tempsRestant(pourcent)
        Conversion.etat = Etat.EnCours(global, if (reste == null) "$texte\n" else "$texte\n$reste")
        if (texte != dernierTexteNotifie) premierPlan(texte, global)
    }

    /** « Encore 2 minutes environ », d'après la vitesse du passage en cours. Null au tout début. */
    private fun tempsRestant(pourcent: Int): String? {
        val ecoule = SystemClock.elapsedRealtime() - debutPassage
        if (pourcent < 3 || ecoule < 4000) return null
        val total = ecoule * 100.0 / pourcent
        val minutes = ceil((total - ecoule + (parties - partie) * total) / 60_000).toInt()
        return if (minutes <= 1) "Encore une minute environ" else "Encore $minutes minutes environ"
    }

    override fun termine(fichier: File, taille: Long, largeur: Int, hauteur: Int) {
        val suffixe = if (parties > 1) "_partie${partie}sur$parties" else ""
        val nom = "VideoCartable_$horodatage$suffixe.mp4"
        Conversion.etat = Etat.EnCours(partie * 100 / parties, "Enregistrement dans la galerie…\n", annulable = false)
        Thread {
            val uri = try {
                enregistrer(fichier, nom)
            } catch (e: Exception) {
                Log.w(TAG, "Enregistrement impossible", e)
                null
            }
            fichier.delete()
            main.post {
                if (!actif) {
                    // Service arrêté entre-temps : ne pas laisser une partie orpheline.
                    if (uri != null) supprimer(uri)
                    return@post
                }
                if (uri == null) {
                    abandonner(Etat.Echec("La vidéo est prête mais n'a pas pu être enregistrée dans la galerie."))
                    return@post
                }
                enregistrees += uri
                tailleTotale += taille
                if (partie < parties) {
                    partie++
                    lancerPartie()
                } else {
                    reussir()
                }
            }
        }.start()
    }

    override fun echec(message: String) = abandonner(Etat.Echec(message))

    // ---------------------------------------------------------------- fin

    private fun reussir() {
        val avant = if (infos.taille > tailleTotale) "${mo(infos.taille)} Mo → " else ""
        val texte = if (parties == 1) {
            "C'est prêt ! $avant${mo(tailleTotale)} Mo\nElle est dans la galerie, album « VideoCartable »."
        } else {
            "C'est prêt ! $parties parties de moins de 50 Mo.\n" +
                "Elles sont dans la galerie, album « VideoCartable »."
        }
        terminer(Etat.Fini(enregistrees.toList(), texte))
    }

    /** Échec ou arrêt demandé : rien d'incomplet ne reste dans la galerie. */
    private fun abandonner(etat: Etat.Echec) {
        compresseur.annuler()
        enregistrees.forEach(::supprimer)
        terminer(etat)
    }

    private fun terminer(etat: Etat) {
        actif = false
        enregistrees.clear()
        verrou?.takeIf { it.isHeld }?.release()
        verrou = null
        Conversion.etat = etat
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // Prévenir seulement si l'écran de l'appli n'est pas sous les yeux.
        if (Conversion.observateur == null) {
            val (titre, texte) = when (etat) {
                is Etat.Fini -> "C'est prêt !" to "Touchez pour partager la vidéo."
                is Etat.Echec -> "La vidéo n'a pas été convertie" to etat.message
                else -> return stopSelf()
            }
            notifications().notify(
                NOTIF_FIN,
                NotificationCompat.Builder(this, CANAL_FIN)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(titre)
                    .setContentText(texte)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(texte))
                    .setContentIntent(ouvrirAppli())
                    .setAutoCancel(true)
                    .build()
            )
        }
        stopSelf()
    }

    /** Android limite ces services à 6 heures par jour : on s'arrête proprement. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        abandonner(Etat.Echec("La conversion a pris trop de temps et a été arrêtée."))
    }

    override fun onDestroy() {
        if (actif) abandonner(Etat.Echec("La conversion a été interrompue. Recommencez."))
        super.onDestroy()
    }

    // ---------------------------------------------------------------- notifications

    private fun notifications() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun ouvrirAppli(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
    )

    private fun premierPlan(texte: String, pourcent: Int) {
        dernierTexteNotifie = texte
        notifications().createNotificationChannel(
            NotificationChannel(CANAL_PROGRES, "Conversion en cours", NotificationManager.IMPORTANCE_LOW)
        )
        notifications().createNotificationChannel(
            NotificationChannel(CANAL_FIN, "Vidéo prête", NotificationManager.IMPORTANCE_DEFAULT)
        )
        notifications().cancel(NOTIF_FIN)
        val notification: Notification = NotificationCompat.Builder(this, CANAL_PROGRES)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("VidéoCartable")
            .setContentText(texte)
            .setProgress(100, pourcent, false)
            .setContentIntent(ouvrirAppli())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
        val type = if (Build.VERSION.SDK_INT >= 35) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        // Pas ServiceCompat : sa version actuelle efface le type « mediaProcessing » d'Android 15.
        startForeground(NOTIF_PROGRES, notification, type)
    }

    // ---------------------------------------------------------------- galerie

    /** Copie le résultat dans Films/VideoCartable (visible dans la galerie, aucune permission requise). */
    private fun enregistrer(fichier: File, nom: String): Uri? {
        val valeurs = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, nom)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/VideoCartable")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = contentResolver.insert(collection, valeurs) ?: return null
        try {
            contentResolver.openOutputStream(uri)?.use { sortie ->
                fichier.inputStream().use { it.copyTo(sortie) }
            } ?: throw IllegalStateException("flux indisponible")
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
        valeurs.clear()
        valeurs.put(MediaStore.Video.Media.IS_PENDING, 0)
        contentResolver.update(uri, valeurs, null, null)
        return uri
    }

    private fun supprimer(uri: Uri) {
        try {
            contentResolver.delete(uri, null, null)
        } catch (e: Exception) {
            Log.w(TAG, "Suppression impossible : $uri", e)
        }
    }

    companion object {
        private const val TAG = "VideoCartable"
        private const val ACTION_DEMARRER = "demarrer"
        private const val ACTION_ARRETER = "arreter"
        private const val EXTRA_ORIGINALE = "originale"
        private const val EXTRA_PARTIES = "parties"
        private const val CANAL_PROGRES = "progression"
        private const val CANAL_FIN = "fin"
        private const val NOTIF_PROGRES = 1
        const val NOTIF_FIN = 2
        private const val DUREE_MAX_MS = 6 * 3_600_000L

        /** Fiche déjà lue par l'écran : même processus, inutile de la relire. */
        private var aConvertir: InfosVideo? = null

        fun demarrer(context: Context, uri: Uri, infos: InfosVideo, garderOrigine: Boolean, parties: Int) {
            aConvertir = infos
            Conversion.etat = Etat.EnCours(0, "Préparation…\n")
            ContextCompat.startForegroundService(
                context,
                Intent(context, ServiceConversion::class.java)
                    .setAction(ACTION_DEMARRER)
                    .setData(uri)
                    // Le service garde ainsi le droit de lire la vidéo, même écran fermé.
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .putExtra(EXTRA_ORIGINALE, garderOrigine)
                    .putExtra(EXTRA_PARTIES, parties)
            )
        }

        fun arreter(context: Context) {
            context.startService(Intent(context, ServiceConversion::class.java).setAction(ACTION_ARRETER))
        }

        /** Taille en Mo arrondie VERS LE BAS : 49,99 s'affiche 49,9 et jamais 50. */
        fun mo(octets: Long): String {
            val v = floor(octets / 100_000.0) / 10.0
            return if (v >= 100) v.toInt().toString() else String.format(Locale.FRANCE, "%.1f", v)
        }
    }
}
