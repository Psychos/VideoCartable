# VidéoCartable

Application Android qui **réduit une vidéo sous 50 Mo** pour pouvoir l'envoyer sur
[Educartable](https://www.educartable.com/), dont c'est la limite par fichier.

Pensée pour des enseignants : un seul bouton, aucun réglage à comprendre, et la
garantie que le fichier produit passe toujours.

## Ce que fait l'application

- Le résultat fait **toujours strictement moins de 50 Mo**.
- Si la vidéo dépasse le 720p, elle est **ramenée en 720p**. Une vidéo en 720p ou moins
  garde sa résolution.
- Une case **« Garder la résolution d'origine »** désactive ce redimensionnement.
  Ce choix est mémorisé.
- Une vidéo filmée à plus de 30 images par seconde passe à **30 images/s**.
- Le **son est conservé**.
- Les vidéos HDR des téléphones récents sont converties en couleurs standard (SDR),
  lisibles partout.
- Le résultat est enregistré dans la galerie, album **« VideoCartable »**, sous le nom
  `VideoCartable_AAAAMMJJ_hhmmss.mp4`. La vidéo d'origine n'est jamais modifiée.

Une vidéo de téléphone typique (moins de 5 minutes, 300 à 500 Mo) est réduite en
quelques minutes. Au-delà d'une vingtaine de minutes, l'application conseille de couper
la vidéo en plusieurs morceaux : la qualité ne serait plus acceptable.

## Utilisation

1. Ouvrir **VidéoCartable** et toucher **« Choisir une vidéo »**.
   Autre possibilité : dans la galerie, **Partager** une vidéo vers « VidéoCartable ».
2. Attendre la fin de la compression, qui s'affiche en pourcentage.
   L'écran reste allumé pendant le traitement.
3. Toucher **« Partager la vidéo »** pour l'envoyer, ou la retrouver plus tard dans la
   galerie.

Le bouton **« Annuler »** arrête la compression en cours.

## Installation

L'application n'est pas sur le Play Store : on installe directement le fichier APK.

1. Copier `VideoCartable.apk` sur le téléphone (câble, e-mail, cloud…).
2. Ouvrir le fichier depuis le téléphone.
3. Autoriser l'installation d'applications de cette source si Android le demande.

Compatible **Android 10 et plus récent**. Testée sur un Google Pixel 7.

## Comment la taille est garantie

Les encodeurs vidéo des téléphones ne respectent pas tous le débit demandé : certains
produisent un fichier nettement plus gros que prévu. L'application ne fait donc pas
confiance au calcul, elle **mesure le résultat** :

1. Elle calcule le débit qui ferait tenir vidéo et son dans 90 % de la limite.
2. Elle compresse, puis mesure la taille réelle du fichier.
3. Si le fichier dépasse, elle recommence avec un débit corrigé à partir des
   mesures précédentes, en visant 92 % de la limite.
4. Si l'encodeur ignore les baisses de débit, elle baisse la résolution
   (720p → 540p → 480p → 360p).

Il faut au plus 6 passages, et le plus souvent un seul. Seul un fichier sous la limite
est enregistré dans la galerie.

## Technique

| | |
|---|---|
| Langage | Kotlin |
| Compression | [AndroidX Media3 Transformer](https://developer.android.com/media/media3/transformer) 1.6.1 |
| Formats de sortie | MP4, vidéo H.264, son AAC |
| Android | minimum 10 (API 29), cible 15 (API 35) |
| Permissions | aucune : choix par le sélecteur de médias Android, enregistrement via MediaStore |

### Organisation du code

```
app/src/main/
├── AndroidManifest.xml          écran principal + réception du « Partager »
├── java/fr/mollet/petitevideo/
│   ├── MainActivity.kt          interface, galerie, partage
│   └── Compresseur.kt           calcul du débit, compression, passages successifs
└── res/                         écran, couleurs, textes, icône
```

## Compiler

Il faut le SDK Android (installé avec Android Studio) et un JDK 17.

```bash
gradlew.bat assembleRelease
```

L'APK est produit dans `app/build/outputs/apk/release/`. Il est signé avec la clé de
débogage, ce qui suffit pour une installation directe hors Play Store.
