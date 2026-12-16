# JoynixScribe

**Dictée vocale IA pour Android, Windows, Linux et macOS.** Tu parles, le texte
s'écrit là où tu tapes : SMS, e-mail, Discord, navigateur, notes, code,
n'importe quel logiciel. Open source, sans compte, sans analytics, sans
serveur intermédiaire : l'audio ne va qu'au fournisseur IA que tu choisis,
avec ta propre clé.

## Téléchargement — version 3.1.1

Tous les fichiers sont dans la
[dernière release GitHub](https://github.com/joynix28/joynixscribe/releases/latest) :

| Plateforme | Fichier |
|---|---|
| Android universel (APK signé) | `JoynixScribe-3.1.1.apk` |
| Android arm64 (presque tous les téléphones récents) | `JoynixScribe-3.1.1-arm64-v8a.apk` |
| Android arm 32 bits (vieux téléphones) | `JoynixScribe-3.1.1-armeabi-v7a.apk` |
| Android x86_64 (émulateurs, rares tablettes Intel/AMD) | `JoynixScribe-3.1.1-x86_64.apk` |
| Android x86 (vieux émulateurs) | `JoynixScribe-3.1.1-x86.apk` |
| macOS Apple Silicon (M1/M2/M3/M4) | `JoynixScribe-3.1.1-macos-apple-silicon.dmg` |
| macOS Intel | `JoynixScribe-3.1.1-macos-intel.dmg` |
| Windows (installeur, recommandé) | `JoynixScribe-Setup-3.1.1.exe` |
| Windows (portable, sans installation) | `JoynixScribe-3.1.1-portable.zip` |
| Linux (AppImage) | `JoynixScribe-3.1.1-x86_64.AppImage` |
| Linux (Debian/Ubuntu) | `JoynixScribe-3.1.1-amd64.deb` |

`SHA256SUMS.txt` dans la release contient les empreintes des fichiers.

### Android

- Depuis la 3.0.x : mise à jour sur place, clés et réglages conservés.
- Depuis la 2.x : installation neuve obligatoire (la clé de signature a
  changé en 3.0.0). Désinstalle l'ancienne version, installe la 3.1.1,
  ressaisis tes clés API une fois.

### macOS

Ouvre le DMG de ton processeur (menu Apple → À propos : « Puce Apple M… »
= Apple Silicon, « Processeur Intel » = Intel), glisse l'app dans
Applications. L'app n'est pas notarisée par Apple (pas de compte
développeur payant) : au premier lancement, **clic droit → Ouvrir**, ou
dans un terminal : `xattr -dr com.apple.quarantine /Applications/JoynixScribe.app`.
macOS demandera le micro, et l'autorisation Accessibilité
(Réglages → Confidentialité et sécurité → Accessibilité) pour taper le
texte dans les autres apps ; sans elle, le texte est copié (Cmd+V).

### Windows

L'installeur s'installe **par utilisateur, sans droits administrateur**
(c'est normal qu'il ne demande pas d'élévation). Il vérifie la présence du
runtime [Microsoft Edge WebView2](https://developer.microsoft.com/microsoft-edge/webview2/)
(préinstallé sur Windows 11 et la plupart des Windows 10 à jour) et te donne
le lien officiel s'il manque. La version portable est une archive :
décompresse-la et garde `WebView2Loader.dll` à côté de `JoynixScribe.exe`.

Au premier lancement, un **assistant pas à pas** te guide : fournisseur et
clé API (avec test), **test du micro avec jauge de niveau** (et bouton vers
les réglages de confidentialité Windows si le micro est bloqué), raccourci
clavier, bulle flottante, zone d'essai.

### Linux

AppImage : `chmod +x JoynixScribe-3.1.1-x86_64.AppImage` puis lance-la.
Debian/Ubuntu : `sudo apt install ./JoynixScribe-3.1.1-amd64.deb`.
Même assistant de premier lancement que Windows. Détails X11/Wayland dans
[`desktop/LINUX.md`](./desktop/LINUX.md).

## Nouveautés 3.1.1

- **macOS** : versions Apple Silicon (M1/M2/M3/M4) et Intel.
- **Android allégé** : APK par architecture (arm64, arm 32 bits, x86_64,
  x86) + universel, et compression R8 : ~4 Mo au lieu de ~45 Mo.
- **Desktop** : la fin de phrase arrive sans devoir stopper la dictée
  (seuil de parole adaptatif au bruit de fond, envoi toutes les ~6 s).

## Nouveautés 3.1.0

- **Windows/Linux réécrits de zéro** : nouvelle interface noire à contour
  néon violet, légère et lisible, code restructuré en modules propres.
- **Assistant de premier lancement pas à pas** : clé API testée, micro testé
  avec jauge en direct, raccourci choisi, bulle activée ou non, dictée
  d'essai. Réouvrable à tout moment depuis les réglages.
- **Raccourci clavier configurable** (défaut `Ctrl+Alt+Espace`), capturé au
  clavier, désactivable, conflit signalé clairement.
- **Bulle flottante optionnelle** : petite pilule toujours au-dessus, clic
  pour dicter, glisser pour déplacer, ne vole pas le focus.
- **Micro robuste** : choix du périphérique, erreurs traduites en langage
  clair avec l'action à faire, lien direct vers les réglages micro du
  système.
- Android inchangé fonctionnellement ; connexions fournisseurs préchauffées
  pendant la dictée pour réduire la latence.

## Android en bref

- **Bulle flottante** personnalisable (couleur, icône, taille, opacité, tap
  ou maintenir-pour-parler).
- **Écriture directe** : clavier JoynixScribe qui écrit dans le champ actif
  en direct, sans presse-papiers ; accessibilité en secours, presse-papiers
  en dernier recours.
- **Gemini Live quasi instantané** (`gemini-transcribe-live-1`) : texte
  pendant que tu parles, repli automatique par segments si la connexion
  échoue.
- **Modes micro** (Réglages → Micro) : Brut sans antibruit système, Comme
  l'enregistreur, Standard — utile sur les téléphones qui écrasent la voix.
- Styles adaptatifs selon l'application, dictionnaire personnel, typographie
  française, compteurs d'usage et plafond quotidien par clé.

## Windows/Linux/macOS en bref

- Dictée par **segments rapides** sur les silences, insertion au fil de
  l'eau sans doublon, ou mode classique.
- Insertion **honnête** : l'app dit toujours si le texte a été tapé ou copié
  (Ctrl+V). Sous Wayland, frappe directe via `wtype`/`ydotool` si présents.
- Icône tray, démarrage automatique optionnel, historique local (300),
  limite journalière optionnelle.
- Réglages et clés conservés entre versions :
  `%APPDATA%\com.joynix.joynixscribe` (Windows),
  `~/.config/com.joynix.joynixscribe` (Linux).

## Fournisseurs

| Fournisseur | Remarque |
|---|---|
| Google Gemini | `gemini-3.5-flash-lite` par défaut, `gemini-transcribe-1` proposé ; Live sur Android. Quota lié au projet AI Studio. |
| Groq Whisper | `whisper-large-v3-turbo` par défaut. Gratuit : 20 req/min, 2 000 req/jour, 7 200 s audio/heure. Quota lié au compte. |
| Cloudflare Workers AI | 10 000 neurons/jour/compte. Clé au format `accountId|token`. |
| Aperture Sciences | Secours sans clé, utilisé seulement après échec des autres. |

Plusieurs clés du même compte ne contournent pas les quotas. Sur Android,
jusqu'à 9 clés par fournisseur avec rotation et refroidissement.

### Configurer Cloudflare

1. Compte sur <https://dash.cloudflare.com>, menu AI → Workers AI :
   « Get Account ID ».
2. Token API avec la permission Workers AI Edit.
3. Dans JoynixScribe, colle `accountId|token`, puis teste.

## Confidentialité

- L'écran n'est jamais lu ni capturé.
- L'audio part uniquement chez le fournisseur choisi, puis est oublié.
- Les clés Android sont chiffrées par le Keystore ; sur desktop elles vivent
  dans le dossier de configuration, jamais dans le dossier d'installation
  ni dans un dépôt Git.
- Le clavier Android refuse les champs mot de passe et ne lit pas ta frappe.
- Aucune analytics, aucun serveur intermédiaire.

## Compiler

Android (JDK 17, SDK 35) :

```bash
./gradlew assembleRelease --no-daemon --max-workers=2
```

Signature via `keystore.properties` local (ignoré par Git) ou variables
`JOYNIXSCRIBE_STORE_FILE`, `JOYNIXSCRIBE_STORE_PASSWORD`,
`JOYNIXSCRIBE_KEY_ALIAS`, `JOYNIXSCRIBE_KEY_PASSWORD`. Le workflow
`.github/workflows/android-release.yml` construit l'APK signé depuis les
secrets GitHub et l'attache aux releases taguées `v*`.

Desktop : voir [`desktop/README.md`](./desktop/README.md) (architecture,
builds Windows/Linux, dépannage micro/raccourci/Wayland/WebView2).

## Licence

Licence d'attribution JoynixScribe (JAL) v1.0 — voir `LICENSE`. Toute
réutilisation du code, des idées ou du concept doit créditer **Joynix** et
**JoynixScribe** avec un lien vers le dépôt :
https://github.com/joynix28/joynixscribe
