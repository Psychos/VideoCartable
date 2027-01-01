package fr.mollet.petitevideo

import android.Manifest
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.util.UnstableApi
import kotlin.math.roundToInt

/** L'unique écran. La conversion elle-même vit dans [ServiceConversion]. */
@UnstableApi
class MainActivity : ComponentActivity() {

    private lateinit var btnChoisir: Button
    private lateinit var btnPartager: Button
    private lateinit var btnVoir: Button
    private lateinit var btnAnnuler: Button
    private lateinit var txtStatut: TextView
    private lateinit var barre: ProgressBar
    private lateinit var chkOriginale: CheckBox

    private val main = Handler(Looper.getMainLooper())
    private var dialogue: AlertDialog? = null

    /** Lecture de la fiche d'une vidéo, avant la conversion. */
    private var lecture = false

    private val enCours get() = lecture || Conversion.etat is Etat.EnCours

    private val choisir = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) traiter(uri)
    }

    // Refusée ou acceptée, la conversion marche pareil : seule l'alerte « C'est prêt » en dépend.
    private val demanderNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** Retour pendant une conversion : on range l'appli sans rien perdre. */
    private val retour = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            Toast.makeText(this@MainActivity, "La conversion continue…", Toast.LENGTH_SHORT).show()
            moveTaskToBack(true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnChoisir = findViewById(R.id.btnChoisir)
        btnPartager = findViewById(R.id.btnPartager)
        btnVoir = findViewById(R.id.btnVoir)
        btnAnnuler = findViewById(R.id.btnAnnuler)
        txtStatut = findViewById(R.id.txtStatut)
        barre = findViewById(R.id.barre)
        chkOriginale = findViewById(R.id.chkOriginale)

        // Android 15 dessine l'appli sous les barres système : on garde une marge autour.
        val racine = findViewById<View>(R.id.racine)
        val marge = (24 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(racine) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(marge + b.left, marge + b.top, marge + b.right, marge + b.bottom)
            insets
        }

        val prefs = getSharedPreferences("reglages", MODE_PRIVATE)
        chkOriginale.isChecked = prefs.getBoolean("originale", false)
        chkOriginale.setOnCheckedChangeListener { _, coche ->
            prefs.edit().putBoolean("originale", coche).apply()
        }

        btnChoisir.setOnClickListener {
            choisir.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
        }
        btnAnnuler.setOnClickListener { confirmerArret() }
        btnPartager.setOnClickListener { partager() }
        btnVoir.setOnClickListener { voir() }
        onBackPressedDispatcher.addCallback(this, retour)

        if (savedInstanceState == null) recevoir(intent)
    }

    override fun onStart() {
        super.onStart()
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(ServiceConversion.NOTIF_FIN)
        Conversion.observateur = ::afficher
        if (!lecture) afficher(Conversion.etat)
    }

    override fun onStop() {
        Conversion.observateur = null
        super.onStop()
    }

    override fun onDestroy() {
        dialogue?.dismiss()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        recevoir(intent)
    }

    /** Vidéo envoyée par « Partager » depuis la galerie. */
    private fun recevoir(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        // Appli rouverte depuis la liste des applis récentes : ce partage a déjà été traité.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        if (enCours) {
            Toast.makeText(
                this, "Une vidéo est déjà en cours. Attendez la fin, puis recommencez.", Toast.LENGTH_LONG
            ).show()
            return
        }
        val flux: Uri? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        // Certaines galeries ne remplissent que ClipData (ou data) : on les accepte aussi.
        val uri = flux ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri ?: intent.data
        if (uri != null) traiter(uri)
    }

    // ---------------------------------------------------------------- avant la conversion

    /** Lit la fiche de la vidéo, puis décide : rien à faire, proposer de couper, ou convertir. */
    private fun traiter(uri: Uri) {
        if (enCours) return
        dialogue?.dismiss()
        lecture = true
        afficher(Etat.EnCours(0, "Lecture de la vidéo…\n", annulable = false))
        Thread {
            val infos = lireInfos(applicationContext, uri)
            main.post {
                lecture = false
                if (isDestroyed) return@post
                when {
                    infos == null -> Conversion.etat = Etat.Echec("Impossible de lire cette vidéo.")
                    infos.passeDeja -> Conversion.etat = Etat.Fini(
                        listOf(uri),
                        "Cette vidéo passe déjà (${ServiceConversion.mo(infos.taille)} Mo).\n" +
                            "Rien à faire : vous pouvez l'envoyer telle quelle."
                    )
                    infos.partiesConseillees > 1 -> proposerDeCouper(uri, infos)
                    else -> convertir(uri, infos, 1)
                }
                // L'écran peut être caché à cet instant : il se mettra à jour à son retour.
                if (Conversion.observateur != null) afficher(Conversion.etat)
            }
        }.start()
    }

    /** Vidéo de plus de 10 minutes : le choix est fait AVANT de commencer. */
    private fun proposerDeCouper(uri: Uri, infos: InfosVideo) {
        Conversion.etat = Etat.Repos
        val parties = infos.partiesConseillees
        val minutes = (infos.dureeMs / 60_000.0).roundToInt()
        val parPartie = (infos.dureeMs / 60_000.0 / parties).roundToInt()
        val possible = Compresseur.tientEnUnFichier(infos)
        val message = if (possible) {
            "Elle dure $minutes minutes. En un seul fichier de moins de 50 Mo, l'image sera moins nette.\n\n" +
                "Vous pouvez la couper en $parties parties d'environ $parPartie minutes, plus nettes."
        } else {
            "Elle dure $minutes minutes : c'est trop pour un seul fichier de moins de 50 Mo.\n\n" +
                "Voulez-vous la couper en $parties parties d'environ $parPartie minutes ?"
        }
        dialogue = AlertDialog.Builder(this)
            .setTitle("Cette vidéo est longue")
            .setMessage(message)
            .setPositiveButton("Couper en $parties parties") { _, _ -> convertir(uri, infos, parties) }
            .apply {
                if (possible) setNeutralButton("Un seul fichier") { _, _ -> convertir(uri, infos, 1) }
            }
            .setNegativeButton("Annuler", null)
            .show()
            .enMinuscules()
    }

    private fun convertir(uri: Uri, infos: InfosVideo, parties: Int) {
        ServiceConversion.demarrer(this, uri, infos, chkOriginale.isChecked, parties)
        val prefs = getSharedPreferences("reglages", MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("notifications_demandees", false)) {
            prefs.edit().putBoolean("notifications_demandees", true).apply()
            demanderNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /** Boutons en minuscules, plus faciles à lire que les capitales d'Android. */
    private fun AlertDialog.enMinuscules() = apply {
        for (b in intArrayOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)) {
            getButton(b)?.isAllCaps = false
        }
    }

    private fun confirmerArret() {
        dialogue?.dismiss()
        dialogue = AlertDialog.Builder(this)
            .setTitle("Arrêter la conversion ?")
            .setMessage("Il faudra tout recommencer. La vidéo d'origine n'est pas touchée.")
            .setPositiveButton("Continuer la conversion", null)
            .setNegativeButton("Arrêter") { _, _ ->
                if (Conversion.etat is Etat.EnCours) ServiceConversion.arreter(this)
            }
            .show()
            .enMinuscules()
    }

    // ---------------------------------------------------------------- affichage

    private fun afficher(etat: Etat) {
        val travail = etat as? Etat.EnCours
        val fini = etat as? Etat.Fini
        retour.isEnabled = travail != null
        btnChoisir.isEnabled = travail == null
        btnChoisir.alpha = if (travail == null) 1f else 0.5f
        chkOriginale.isEnabled = travail == null
        btnAnnuler.visibility = if (travail?.annulable == true) View.VISIBLE else View.GONE
        barre.visibility = if (travail != null) View.VISIBLE else View.INVISIBLE
        barre.progress = travail?.pourcent ?: 0
        btnPartager.visibility = if (fini != null) View.VISIBLE else View.GONE
        btnVoir.visibility = btnPartager.visibility
        if (travail != null) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        txtStatut.text = when (etat) {
            is Etat.Repos -> "Choisissez une vidéo, ou partagez-la\ndepuis la galerie vers « VidéoCartable »."
            is Etat.EnCours -> etat.texte
            is Etat.Echec -> etat.message
            is Etat.Fini -> {
                val plusieurs = etat.videos.size > 1
                btnPartager.text = if (plusieurs) "Partager les ${etat.videos.size} parties" else "Partager la vidéo"
                btnVoir.text = if (plusieurs) "Voir la première partie" else "Voir la vidéo"
                etat.texte
            }
        }
    }

    // ---------------------------------------------------------------- une fois prête

    private fun partager() {
        val videos = (Conversion.etat as? Etat.Fini)?.videos ?: return
        val envoi = if (videos.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, videos[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(videos))
        }
        envoi.type = "video/mp4"
        envoi.clipData = ClipData.newRawUri(null, videos[0]).apply {
            videos.drop(1).forEach { addItem(ClipData.Item(it)) }
        }
        envoi.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ouvrir(Intent.createChooser(envoi, if (videos.size == 1) "Envoyer la vidéo" else "Envoyer les vidéos"))
    }

    private fun voir() {
        val video = (Conversion.etat as? Etat.Fini)?.videos?.firstOrNull() ?: return
        ouvrir(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(video, "video/mp4")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        )
    }

    private fun ouvrir(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            message("Aucune appli ne peut ouvrir cette vidéo. Regardez-la dans la galerie.")
        } catch (e: SecurityException) {
            message("Cette vidéo n'est plus accessible. Choisissez-la de nouveau.")
        }
    }

    private fun message(texte: String) = Toast.makeText(this, texte, Toast.LENGTH_LONG).show()
}
