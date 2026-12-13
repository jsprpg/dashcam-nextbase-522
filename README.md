# DashSync 522

Application Android (Kotlin, Jetpack Compose, Material 3) pour dashcam **Nextbase 522GW** :

- **Récupère les vidéos** de la caméra en Wi-Fi, ou depuis la carte SD (lecteur USB-OTG).
- **Les envoie sur un compte MEGA**, chiffrées de bout en bout. L'envoi tourne en arrière-plan avec WorkManager.
- **Applique un stockage maximum sur MEGA**. Quand le plafond est atteint, l'application supprime les clips les plus anciens (les clips protégés sont gardés) ou arrête l'envoi, selon votre choix. Le quota réel du compte est aussi respecté.
- **Lit les trajets** : les clips de 1 à 3 minutes sont alignés sur l'heure réelle et joués à la suite. Une frise montre les trous entre les clips et un curseur couvre tout le trajet. La lecture peut être accélérée (×2, ×4, ×8). La trace GPS s'affiche avec la vitesse. Les clips locaux et les clips MEGA sont lus en streaming déchiffré.

Configuration requise : Android 10 (API 29) ou plus récent.

---

## Construire l'APK

Prérequis : JDK 17 ou plus récent, et le SDK Android (plateforme 35). Indiquez le chemin du SDK dans `local.properties` :

```properties
sdk.dir=C\:\\Users\\<vous>\\AppData\\Local\\Android\\Sdk
```

```bash
./gradlew :app:testDebugUnitTest   # tests unitaires
./gradlew :app:assembleDebug       # APK de debug
```

L'APK est produit dans `app/build/outputs/apk/debug/app-debug.apk`. Installation :

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Vous pouvez aussi copier l'APK sur le téléphone et l'ouvrir. Il faut alors autoriser les « sources inconnues ».

### Signature d'une version release

1. Créez une clé (à garder hors du dépôt) :
   ```bash
   keytool -genkeypair -v -keystore dashsync.jks -keyalg RSA -keysize 4096 -validity 10000 -alias dashsync
   ```
2. Créez `keystore.properties` à la racine. Ce fichier est ignoré par git.
   ```properties
   storeFile=dashsync.jks
   storePassword=...
   keyAlias=dashsync
   keyPassword=...
   ```
3. Lancez `./gradlew :app:assembleRelease`, qui produit `app/build/outputs/apk/release/app-release.apk`.

Sans `keystore.properties`, la release est signée avec la clé de debug. Cela convient pour un usage personnel, mais pas pour une distribution.

---

## Appairage avec la caméra

1. **Choisissez la caméra en Bluetooth** : **Réglages → Caméra (Bluetooth) → Choisir l'appareil**, puis sélectionnez votre Nextbase dans la liste. Les appareils qui ressemblent à une Nextbase sont en tête. Au début de chaque import, l'application se connecte d'abord à cet appareil en Bluetooth, comme l'application officielle, et garde la liaison pendant l'import. Si la caméra annonce le nom de son Wi-Fi en Bluetooth et qu'un mot de passe est enregistré, ce nom est utilisé automatiquement.
   Sur la 522GW, activez si besoin le Wi-Fi depuis le menu de la caméra. La caméra crée son propre réseau.
2. Dans **Réglages → Caméra**, deux possibilités :
   - **Laisser le SSID vide** : connectez le téléphone au Wi-Fi de la caméra depuis les paramètres Android, puis lancez l'import.
   - **Renseigner le SSID et le mot de passe** : l'application demande à Android de se connecter à ce réseau le temps de l'import, avec une confirmation système. Les données mobiles restent actives. Le mot de passe est chiffré par l'Android Keystore.
3. Utilisez **Tester la connexion** pour vérifier que la caméra répond et voir combien de vidéos elle contient. Si la caméra ne répond pas à l'adresse configurée, l'application essaie automatiquement la passerelle du réseau Wi-Fi (l'adresse réelle de la caméra) et la mémorise.

> **Utilisation en même temps que l'application officielle** : sur un même téléphone, MyNextbase Connect et DashSync partagent la liaison Bluetooth avec la caméra, et les deux peuvent rester connectées. Pour le Wi-Fi, Android réserve un réseau ouvert par une application à cette seule application. Renseignez donc le Wi-Fi de la caméra dans DashSync (**Choisir le réseau Wi-Fi** et le mot de passe) pour que DashSync ouvre sa propre connexion.
>
> **Désactivez tout VPN** pendant l'import : un VPN empêche d'atteindre la caméra sur le réseau local.

### Diagnostic de connexion

**Réglages → Caméra → Diagnostic** analyse ce que la caméra expose réellement :

- **Wi-Fi** : réseau, passerelle, ports ouverts (HTTP, RTSP, FTP, 7878…) et réponses aux requêtes connues. Si une liste de vidéos est reconnue, le bouton **Utiliser cette configuration** l'applique.
- **Bluetooth** : appareils BLE proches, puis services et caractéristiques GATT des appareils nommés comme une Nextbase. C'est par ce canal que l'application officielle appaire la caméra.

Le rapport peut être copié ou partagé pour adapter l'application à votre firmware. Il ne contient pas le mot de passe Wi-Fi saisi dans DashSync. Les valeurs Bluetooth lues peuvent en revanche contenir les identifiants Wi-Fi de la caméra.

### Protocole Wi-Fi : à vérifier sur votre caméra

Nextbase ne documente pas publiquement l'API Wi-Fi de la 522GW. Deux modes sont donc proposés, avec une adresse configurable (par défaut `http://192.168.1.254`) :

| Mode | Fonctionnement |
|---|---|
| **API Novatek** (par défaut) | `GET /?custom=1&cmd=3015` renvoie la liste XML des fichiers (nom, chemin, taille, date). Le téléchargement passe par le chemin HTTP de chaque fichier. C'est le protocole des puces Novatek, très répandu sur les dashcams. |
| **Listing HTTP** | Parcourt les pages de listing de répertoires (par défaut `/DCIM/`) à la recherche des fichiers `.MP4` ou `.MOV`. |

Si aucun des deux modes ne fonctionne avec votre firmware, utilisez **Depuis carte SD** : retirez la carte, branchez-la au téléphone avec un lecteur USB-C, puis choisissez le dossier `DCIM`. Cette méthode fonctionne toujours. Pour adapter le mode Wi-Fi, capturez le trafic de l'application officielle (par exemple avec PCAPdroid). Il suffira ensuite d'ajouter une implémentation de `ClipSource` dans `camera/Camera.kt`.

Les téléchargements reprennent là où ils s'étaient arrêtés si la caméra accepte les requêtes `Range`. Les clips des dossiers protégés (`Protected`, `EVENT`, `RO`…) sont marqués « Protégé ».

---

## Configuration MEGA

### Pas d'OAuth chez MEGA

**MEGA ne propose pas d'OAuth** aux applications tierces. MEGA chiffre tout de bout en bout, et les clés du compte sont dérivées du mot de passe. Aucun jeton OAuth ne pourrait donc déchiffrer ni chiffrer vos fichiers. L'application utilise le protocole natif de MEGA, comme le SDK officiel :

- Le mot de passe sert uniquement **sur le téléphone** à dériver la clé (PBKDF2-SHA512, 100 000 itérations). Il n'est **jamais enregistré** et ne transite jamais en clair.
- La double authentification (2FA) est prise en charge.
- Seule la **session** (identifiant de session et clé maître) est conservée, chiffrée en AES-256-GCM avec une clé non exportable de l'**Android Keystore**.
- **Se déconnecter** invalide la session côté MEGA et efface les secrets locaux.

### Clé d'application (facultative)

Une clé d'application MEGA peut être ajoutée dans `local.properties`. Elle est alors transmise à l'API avec le paramètre `ak` :

```properties
mega.appKey=VOTRE_CLE_APP_MEGA
```

### Stockage

- Les vidéos sont rangées dans un dossier de votre Cloud Drive, par défaut `Dashcam Nextbase 522`, modifiable dans Réglages.
- **Stockage maximum** : de 1 à 500 Go réservés aux vidéos de la dashcam. Avant chaque envoi, l'application vérifie deux limites : votre plafond et l'espace libre réel du compte. En mode « Supprimer les plus anciennes », elle supprime définitivement les vidéos les plus anciennes du dossier (hors clips protégés si l'option est active) jusqu'à avoir assez de place. En mode « Arrêter l'envoi », elle s'arrête et affiche un message.
- **Envoi** : déclenché automatiquement après chaque import, avec option « Wi-Fi uniquement ». Un envoi de rattrapage passe aussi toutes les 6 heures. La copie locale peut être supprimée après envoi.

---

## Architecture

```
app/src/main/java/com/dashsync/nb522/
├── core/        Analyse des noms de fichiers, regroupement en trajets (TripBuilder), formats
├── data/        Room (ClipEntity / ClipDao), réglages, coffre-fort Keystore
├── camera/      Sources de clips : Wi-Fi (Novatek / listing HTTP), carte SD, liaison au réseau de la caméra
├── gps/         Extraction des trames NMEA ($GPRMC) intégrées aux MP4, stockage des traces
├── mega/        Crypto MEGA, API, client (connexion, envoi, quota…), DataSource Media3 de streaming déchiffré,
│                MegaRepository (inventaire, politique de stockage)
├── sync/        ClipImporter, workers (import, envoi MEGA), planification
└── ui/          Écrans Compose : Synchro, Trajets, Lecteur, Réglages, Connexion MEGA
```

- **Reconstitution des trajets** : les noms de fichiers Nextbase (`AAMMJJ_HHMMSS_xxx_FH.MP4`, `_R…` pour la caméra arrière) donnent l'heure de début de chaque clip. Les clips d'une même caméra sont triés, puis regroupés tant que la pause entre deux clips ne dépasse pas le seuil réglé (5 minutes par défaut). La durée réelle de chaque clip est mémorisée à la première lecture, ce qui affine l'alignement.
- **GPS** : la 522GW enregistre des trames NMEA dans ses fichiers vidéo. Elles sont extraites à l'import et conservées même après suppression de la vidéo locale. La trajectoire est dessinée sans fond de carte.

## Limites connues

- Protocole Wi-Fi de la 522GW non confirmé : voir la section « Protocole Wi-Fi : à vérifier sur votre caméra ».
- La trace GPS n'est disponible que pour les clips importés sur ce téléphone. Les clips seulement présents sur MEGA n'ont pas de trace tant qu'ils n'ont pas été téléchargés.
- Un envoi MEGA interrompu reprend depuis le début du clip concerné.
- Seuls les fichiers de votre propre Cloud Drive sont gérés (pas de dossiers partagés).
