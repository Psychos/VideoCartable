package fr.mollet.petitevideo

import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.util.UnstableApi
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.floor

@UnstableApi
class MainActivity : ComponentActivity(), Compresseur.Ecouteur {

    private lateinit var btnChoisir: Button
    private lateinit var btnPartager: Button
    private lateinit var btnAnnuler: Button
    private lateinit var txtStatut: TextView
    private lateinit var barre: ProgressBar
    private lateinit var chkOriginale: CheckBox

    private lateinit var compresseur: Compresseur
    private var enCours = false
    private var resultat: Uri? = null
    private val main = Handler(Looper.getMainLooper())

    private val choisir = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) traiter(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnChoisir = findViewById(R.id.btnChoisir)
        btnPartager = findViewById(R.id.btnPartager)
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

        compresseur = Compresseur(this, this)

        btnChoisir.setOnClickListener {
            choisir.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
        }
        btnAnnuler.setOnClickListener {
            compresseur.annuler()
            afficherRepos("Compression annulée.")
        }
        btnPartager.setOnClickListener { partager() }

        afficherRepos("Choisissez une vidéo, ou partagez-la\ndepuis la galerie vers « VidéoCartable ».")
        if (savedInstanceState == null) recevoir(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        recevoir(intent)
    }

    /** Vidéo envoyée par « Partager » depuis la galerie. */
    private fun recevoir(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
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

    private fun traiter(uri: Uri) {
        if (enCours) return
        enCours = true
        resultat = null
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        btnChoisir.isEnabled = false
        btnChoisir.alpha = 0.5f
        btnPartager.visibility = View.GONE
        btnAnnuler.visibility = View.VISIBLE
        chkOriginale.isEnabled = false
        barre.progress = 0
        barre.visibility = View.VISIBLE
        compresseur.demarrer(uri, chkOriginale.isChecked)
    }

    private fun afficherRepos(texte: String) {
        enCours = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        btnChoisir.isEnabled = true
        btnChoisir.alpha = 1f
        btnAnnuler.visibility = View.GONE
        chkOriginale.isEnabled = true
        barre.visibility = View.INVISIBLE
        txtStatut.text = texte
    }

    // ---------------------------------------------------------------- Compresseur.Ecouteur

    override fun progression(pourcent: Int, texte: String) {
        barre.progress = pourcent
        txtStatut.text = texte
    }

    override fun termine(fichier: File, taille: Long, largeur: Int, hauteur: Int) {
        txtStatut.text = "Enregistrement dans la galerie…"
        barre.progress = 100
        btnAnnuler.visibility = View.GONE
        Thread {
            val uri = try {
                enregistrer(fichier)
            } catch (e: Exception) {
                null
            }
            fichier.delete()
            main.post {
                if (isDestroyed) return@post
                if (uri == null) {
                    afficherRepos("La vidéo est prête mais n'a pas pu être enregistrée dans la galerie.")
                    return@post
                }
                resultat = uri
                afficherRepos(
                    "C'est prêt ! ${mo(taille)} Mo (${largeur}×${hauteur})\n" +
                        "Elle est dans la galerie, album « VideoCartable »."
                )
                btnPartager.visibility = View.VISIBLE
            }
        }.start()
    }

    override fun echec(message: String) {
        afficherRepos(message)
    }

    // ---------------------------------------------------------------- utilitaires

    /** Taille en Mo arrondie VERS LE BAS : 49,99 s'affiche 49,9 et jamais 50. */
    private fun mo(octets: Long): String {
        val v = floor(octets / 100_000.0) / 10.0
        return String.format(Locale.FRANCE, "%.1f", v)
    }

    /** Copie le résultat dans Films/VideoCartable (visible dans la galerie, aucune permission requise). */
    private fun enregistrer(fichier: File): Uri? {
        val nom = "VideoCartable_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.FRANCE).format(Date()) + ".mp4"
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

    private fun partager() {
        val uri = resultat ?: return
        val envoi = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(envoi, "Envoyer la vidéo"))
    }

    override fun onDestroy() {
        if (isFinishing && enCours) compresseur.annuler()
        super.onDestroy()
    }
}
