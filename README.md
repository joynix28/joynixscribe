# JoynixScribe

**Dictée vocale universelle pour Android, Windows et Linux** — une bulle
flottante partout, un raccourci pour parler : le texte est transcrit par IA
puis écrit directement dans le champ actif de n'importe quelle application.

JoynixScribe est open source (Kotlin + Jetpack Compose pour Android, Tauri v2 +
Rust pour Windows/Linux) et transforme la voix en texte là où tu tapes : SMS,
e-mail, Discord, navigateur, notes, formulaires, n'importe quel logiciel.

## Téléchargement — version 3.0.0

Tous les fichiers sont dans la
[dernière release GitHub](https://github.com/joynix28/joynixscribe/releases/latest) :

| Plateforme | Fichier |
|---|---|
| Android (APK signé) | `JoynixScribe-3.0.0.apk` |
| Windows (installeur, recommandé) | `JoynixScribe-Setup-3.0.0.exe` |
| Windows (portable, sans installation) | `JoynixScribe-3.0.0-portable.zip` |
| Linux (AppImage) | `JoynixScribe-3.0.0-x86_64.AppImage` |
| Linux (Debian/Ubuntu) | `JoynixScribe-3.0.0-amd64.deb` |

> **Android, passage de la 2.x à la 3.0.0 : installation neuve obligatoire.**
> La 3.0.0 est signée avec une nouvelle clé (l'ancienne n'était pas
> récupérable). Android refusera donc de l'installer par-dessus la 2.4.0 :
> désinstalle d'abord l'ancienne version, installe la 3.0.0, puis ressaisis
> tes clés API une fois. À partir de la 3.0.0, la clé de signature est
> conservée en secrets GitHub et les mises à jour se feront sur place, sans
> perte de clés ni de réglages.

La version portable Windows est une archive : décompressez-la et gardez
`WebView2Loader.dll` à côté de `JoynixScribe.exe`. Windows 10/11 doit disposer
du runtime [Microsoft Edge WebView2](https://developer.microsoft.com/microsoft-edge/webview2/)
(préinstallé sur Windows 11 et sur la plupart des Windows 10 à jour).

Sous Linux, l'AppImage se lance directement (`chmod +x` puis exécuter) ; le
`.deb` s'installe avec `sudo apt install ./JoynixScribe-3.0.0-amd64.deb`.
Détails et limites X11/Wayland : voir [`desktop/LINUX.md`](./desktop/LINUX.md).

## Nouveautés 3.0.1 (Android)

- **Mode micro brut** : nouveau réglage **Réglages → Micro → Mode de
  capture**, avec trois choix. **Brut, sans antibruit** (défaut depuis la
  3.0.1) capture en source brute `UNPROCESSED` quand le téléphone la
  supporte, sinon en source micro générique, avec antibruit, annulation
  d'écho et gain automatique désactivés : aucun traitement, volume
  possiblement plus faible et bruit ambiant conservé. **Comme
  l'enregistreur** utilise la source micro générique, effets désactivés.
  **Standard** garde l'ancien comportement (source reconnaissance vocale,
  traitement du téléphone actif). Utile quand la voix est étouffée en
  dictée alors que l'enregistreur du téléphone est propre, signe d'un
  antibruit système agressif (constaté sur Xiaomi 15) : dicte la même
  phrase dans chaque mode pour comparer. Mise à jour sur place depuis la
  3.0.0, clés et réglages conservés.

## Nouveautés 3.0.0

- **Écriture directe Android** : nouveau **clavier JoynixScribe** (IME) qui
  écrit le texte dans le champ actif, en direct pendant la dictée, sans passer
  par le presse-papiers. Le service d'accessibilité corrigé (champ focalisé
  uniquement, collage fiable) reste en secours ; le presse-papiers n'est plus
  que le dernier recours. Réglages → Écriture directe pour activer le clavier.
- **Streaming Gemini quasi instantané** : nouveau mode **Gemini Live**
  (`gemini-transcribe-live-1`, WebSocket) — le texte partiel s'affiche pendant
  que tu parles et les phrases finalisées s'écrivent au fil de l'eau. Repli
  automatique sur le streaming par segments si la connexion Live échoue : la
  dictée n'est jamais perdue.
- **Windows refait** : même identité visuelle que l'Android (encre, violet,
  menthe, cartes arrondies) et vraie **bulle flottante** toujours au-dessus,
  déplaçable, qui se déploie en panneau avec le texte en direct sans voler le
  focus à l'application où tu écris.
- **Version Linux** : même application Tauri, bulle flottante, insertion X11,
  `wtype`/`ydotool` sous Wayland quand ils sont présents, sinon copie
  presse-papiers annoncée clairement.
- **Modèles à jour** (doc AI Studio et Groq vérifiées le 2026-12-14) : Gemini
  `gemini-3.5-flash-lite` par défaut, `gemini-transcribe-1` proposé,
  `gemini-2.5-flash` déprécié migré automatiquement ; Groq
  `whisper-large-v3-turbo`, réponses allégées.
- Streaming par segments corrigé et accéléré sur toutes les plateformes
  (découpe sur les silences ~0,7–0,8 s, insertion par segment, sans doublon).

## Présentation

- **Bulle flottante** toujours accessible : Android (couleur, icône, taille,
  opacité, geste tap ou maintenir-pour-parler), Windows/Linux (clic pour
  parler, glisser pour déplacer, panneau déployable).
- **3 moteurs IA à clé** : Google Gemini, Groq Whisper, Cloudflare Workers AI,
  avec **Aperture Sciences en secours sans clé**.
- **Streaming** : Gemini Live quasi instantané sur Android, segments rapides
  partout ailleurs ; le texte apparaît pendant que tu parles.
- **Styles adaptatifs** (Android) : le style de sortie se choisit selon
  l'application active. En mode Gemini Live, le style est simplifié
  (transcription intelligente + dictionnaire) ; désactive Live pour le style
  complet.
- **Dictionnaire personnel**, ponctuation automatique, typographie française.
- **Confidentialité** : l'écran n'est jamais lu ni capturé ; l'audio ne quitte
  l'appareil que pour le fournisseur choisi.
- **Compteurs d'usage** par clé et plafond quotidien optionnel (Android).
- **Open source**, sans analytics, sans serveur intermédiaire.

## Confidentialité

- L'écran n'est jamais lu ni capturé. Seuls le nom et le package de
  l'application active peuvent être transmis au modèle, et uniquement si
  l'option est activée (Android).
- L'audio est envoyé uniquement au fournisseur choisi, puis oublié.
- Les clés API Android sont chiffrées par le Keystore. Elles ne sont jamais
  incluses dans l'export ni dans un dépôt Git. Sur desktop, elles vivent dans
  le dossier de configuration de l'application, jamais dans le dossier
  d'installation.
- Le clavier JoynixScribe refuse les champs mot de passe et ne lit pas ce que
  tu tapes : il ne fait qu'écrire la dictée.
- Aucune analytics, aucun serveur intermédiaire.

## Fournisseurs et limites gratuites

| Fournisseur | Limite gratuite | Remarque |
|---|---|---|
| Google Gemini | Selon le projet Google AI Studio | Quota partagé par le projet, pas par clé |
| Groq Whisper | 20 req/min · 2 000 req/jour · 7 200 s audio/heure · 28 800 s/jour | Quota partagé par le compte |
| Cloudflare Workers AI | 10 000 neurons/jour/compte | ~1,5 neuron pour 2 s de whisper-turbo |

Plusieurs clés du même compte ne contournent pas les quotas : ils sont liés au
compte/projet.

Modèles proposés :

- Gemini : `gemini-3.5-flash-lite` (défaut), `gemini-transcribe-1`,
  `gemini-3.8-flash`, `gemini-3.5-flash`, `gemini-2.5-flash-lite` ;
  streaming Live : `gemini-transcribe-live-1`.
- Groq : `whisper-large-v3-turbo` (défaut), `whisper-large-v3`.

## Configurer Cloudflare Workers AI

1. Crée un compte sur <https://dash.cloudflare.com>.
2. Dans le menu AI → Workers AI, clique sur « Get Account ID » (32 caractères,
   non secret).
3. Crée un token API avec la permission « Workers AI : Read/Edit ».
4. Dans JoynixScribe → Clés → Cloudflare, colle `accountId|token`.
5. Touche la fiole pour tester : aucun crédit audio consommé.

Le token reste sur l'appareil. Ne le colle jamais dans un dépôt Git, une
capture ou un message public.

## Secours audio : Aperture

L'endpoint `https://aperture-sciences.com/api/audio/transcribe` accepte les
URLs publiques et l'envoi direct d'un fichier en `multipart/form-data`.
Aucune clé API n'est nécessaire. JoynixScribe l'utilise comme **secours**,
uniquement après l'échec des fournisseurs à clé. L'API limite le fichier à
environ 1 Mio : l'app découpe donc le WAV en tranches et recolle les textes.

## Compilation Android

Prérequis : JDK 17, Android SDK (compileSdk 35), Gradle wrapper 8.11.1.

```bash
export JAVA_HOME=/path/to/jdk
export ANDROID_HOME=/path/to/sdk
./gradlew assembleRelease --no-daemon --max-workers=2
```

Pour signer, place un fichier `keystore.properties` à la racine (ignoré par
Git) ou définis les variables `JOYNIXSCRIBE_STORE_FILE`,
`JOYNIXSCRIBE_STORE_PASSWORD`, `JOYNIXSCRIBE_KEY_ALIAS`,
`JOYNIXSCRIBE_KEY_PASSWORD`. Le workflow GitHub Actions
`.github/workflows/android-release.yml` construit l'APK signé à partir des
secrets du dépôt (`JOYNIXSCRIBE_KEYSTORE_BASE64` + mots de passe) et l'attache
aux releases taguées `v*`.

## Application desktop (Windows + Linux)

Le client desktop vit dans `desktop/`. C'est une vraie application **Tauri v2**
(backend Rust + interface HTML/CSS/JS, sans bundler), même code pour Windows
et Linux.

### Fonctionnalités

- **Bulle flottante** toujours au-dessus, déplaçable, pulse + minuteur pendant
  l'écoute, panneau déployable (texte en direct, Copier / Insérer / Ouvrir).
  Elle ne prend pas le focus : le texte s'insère dans la fenêtre où tu
  travaillais.
- **Fenêtre principale** même identité visuelle que l'Android : dictée,
  historique (300 entrées, recherche), réglages, thème clair/sombre.
- **Icône de notification (tray)** et **raccourci global `Ctrl+Alt+Espace`**
  (souvent non capté sous Wayland natif : la bulle et le tray prennent le
  relais).
- **Quatre fournisseurs** : Gemini, Groq, Cloudflare Workers AI, Aperture.
- **Streaming par segments rapides** (~0,7 s de silence) avec insertion au fil
  de l'eau et sans doublon. Le vrai Live WebSocket Gemini est sur Android.
- **Insertion honnête** : l'UI dit toujours si le texte a été tapé ou copié
  (Ctrl+V), jamais de silence. Sous Wayland, insertion directe via `wtype`
  (wlroots) ou `ydotool` s'ils sont installés, sinon presse-papiers.
- **Démarrage automatique** optionnel (Windows : registre ; Linux :
  `~/.config/autostart/joynixscribe.desktop`).
- **Aucune capture d'écran.**

Réglages et historique : `%APPDATA%\com.joynix.joynixscribe` sous Windows,
`~/.config/com.joynix.joynixscribe` sous Linux — jamais le dossier
d'installation, donc les mises à jour desktop conservent clés et réglages.

### Compilation

Linux (AppImage + .deb) :

```bash
desktop/build-linux.sh
```

Windows (cross-compilation depuis Linux, comme les releases) :

```bash
cd desktop/src-tauri
cargo build --target x86_64-pc-windows-gnu --release
cd ..
makensis installer.nsi
```

L'installeur NSIS installe **par utilisateur**, sans droits administrateur,
dans `%LOCALAPPDATA%\Programs\JoynixScribe`, avec raccourcis menu Démarrer et
Bureau, option « démarrer avec Windows » et désinstalleur.

## Licence

Licence d'attribution JoynixScribe (JAL) v1.0 — voir `LICENSE`.

Toute réutilisation du code, des idées ou du concept doit créditer **Joynix**
et **JoynixScribe** avec un lien vers le dépôt :
https://github.com/joynix28/joynixscribe
