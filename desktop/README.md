# JoynixScribe desktop — Windows et Linux

Application de dictée vocale IA pour Windows et Linux, réécrite en 3.1 :
interface noire épurée à contour néon violet, assistant de configuration
pas à pas, raccourci global configurable, bulle flottante optionnelle.

## Ce qu'elle fait

- **Dicter partout** : raccourci global (défaut `Ctrl+Alt+Espace`,
  configurable, désactivable), bulle flottante optionnelle, icône de
  notification (Afficher / Dicter / Bulle / Quitter), ou bouton micro de la
  fenêtre principale.
- **Streaming par segments** : le texte s'écrit pendant que tu parles
  (découpe sur les silences), sans doublon ; mode classique possible.
- **Insertion honnête** : frappe directe dans l'application active, ou
  copie presse-papiers — l'interface dit toujours ce qui s'est passé.
- **Fournisseurs** : Gemini, Groq Whisper, Cloudflare Workers AI, et
  Aperture en secours sans clé. Test de clé intégré, sans consommer de
  transcription.
- **Micro** : choix du périphérique, jauge de niveau en direct, messages
  d'erreur explicites avec l'action à faire.
- **Historique local** (300 dictées), compteur journalier optionnel,
  démarrage automatique optionnel.
- Aucune capture d'écran, aucune télémétrie : seul l'audio part chez le
  fournisseur choisi.

## Premier lancement

Un assistant pas à pas configure : fournisseur + clé API (avec test),
micro (choix, jauge, autorisation système), raccourci clavier (capture de
touches, conflit détecté immédiatement), bulle flottante et mode
d'insertion, puis une dictée de test. Il est réouvrable depuis
Réglages → « Relancer l'assistant ».

Les réglages et clés des versions 2.x/3.0 sont relus tels quels (même
identifier `com.joynix.joynixscribe`, même dossier de données) ; un
utilisateur déjà configuré ne voit pas l'assistant.

## Où vivent les données

Jamais dans le dossier d'installation :

- Windows : `%APPDATA%\com.joynix.joynixscribe`
- Linux : `~/.config/com.joynix.joynixscribe` (ou `$XDG_CONFIG_HOME`)

Contenu : `settings.json` (réglages et clés API), `history.json`,
`bubble-position.json`. Le bouton « Ouvrir » des réglages ouvre ce dossier.
Le désinstalleur Windows demande avant de supprimer ces données.

## Architecture

Tauri v2 (Rust) + HTML/CSS/JS statique, sans bundler ni framework.
Un seul moteur de dictée, dans la fenêtre principale ; la bulle est une
vue minimale non-focusable qui la commande par événements, pour ne jamais
voler le focus à l'application où l'utilisateur écrit.

```
desktop/
├── src/                  Interface (index.html, styles.css, app.js,
│                         bubble.html/css/js)
├── src-tauri/
│   ├── src/
│   │   ├── main.rs       Fenêtres, tray, raccourci, démarrage
│   │   ├── commands.rs   Surface IPC exposée à l'interface
│   │   ├── settings.rs   Réglages + migration depuis 2.x/3.0
│   │   ├── store.rs      Persistance (réglages, historique, bulle)
│   │   ├── audio.rs      Capture micro (cpal), jauge, WAV
│   │   ├── providers.rs  Gemini / Groq / Cloudflare / Aperture
│   │   ├── dictation.rs  Fusion des segments sans doublon
│   │   ├── insert.rs     Frappe / presse-papiers, Wayland honnête
│   │   ├── hotkey.rs     Parsing/validation du raccourci
│   │   └── system.rs     Autostart, réglages micro, liens
│   ├── capabilities/     Permissions Tauri par fenêtre
│   └── tauri.conf.json   Fenêtres, CSP stricte, bundles
├── installer.nsi         Installeur Windows (NSIS, par utilisateur)
├── build-linux.sh        Build Linux AppImage + .deb
└── LINUX.md              Spécificités et dépannage Linux
```

## Compiler

Prérequis communs : Rust stable, Node (pour la CLI Tauri via `npx`) ou
`cargo install tauri-cli --version "^2" --locked`.

### Linux

```bash
sudo apt install build-essential curl wget file libssl-dev \
  libwebkit2gtk-4.1-dev libgtk-3-dev libayatana-appindicator3-dev \
  librsvg2-dev libasound2-dev libxkbcommon-dev
desktop/build-linux.sh            # AppImage + .deb
desktop/build-linux.sh deb        # un seul format
```

Artefacts : `src-tauri/target/release/bundle/{appimage,deb}/`.
Détails X11/Wayland : voir [LINUX.md](./LINUX.md).

### Windows

Depuis Windows (MSVC) ou en cross-compilation depuis Linux (GNU, comme
les releases) :

```bash
rustup target add x86_64-pc-windows-gnu
# + mingw-w64 (gcc-mingw-w64-x86-64) et NSIS (makensis)
cd desktop/src-tauri
CARGO_TARGET_X86_64_PC_WINDOWS_GNU_LINKER=x86_64-w64-mingw32-gcc \
  cargo build --release --target x86_64-pc-windows-gnu
cd ..
makensis installer.nsi
```

L'installeur NSIS installe **par utilisateur, sans droits
administrateur** (`RequestExecutionLevel user`), dans
`%LOCALAPPDATA%\Programs\JoynixScribe`, avec raccourcis menu Démarrer et
Bureau (optionnel), démarrage avec Windows (optionnel) et désinstalleur.
Il vérifie la présence du runtime Microsoft Edge WebView2 et propose la
page officielle Microsoft s'il est absent. `WebView2Loader.dll` doit
rester à côté de `JoynixScribe.exe` (version portable comprise).

### Tests

```bash
cd desktop/src-tauri && cargo test && cargo check
node --check ../src/app.js && node --check ../src/bubble.js
```

Les tests unitaires couvrent la migration des réglages, le parsing du
raccourci, la fusion de segments sans doublon, le filtre
anti-hallucination et l'encodage WAV.

## Dépannage

### Le micro ne marche pas (Windows)

1. Réglages → Micro → **Tester** : la jauge doit bouger quand tu parles.
   Le premier test déclenche la demande d'autorisation Windows : accepte.
2. Si l'accès est refusé : bouton « Ouvrir les réglages micro du
   système » (ou Paramètres → Confidentialité et sécurité → Microphone) :
   active « Accès au microphone » et l'accès pour les applications de
   bureau, puis reteste.
3. Vérifie le périphérique choisi dans la liste (un casque débranché
   retombe sur le micro par défaut, mais autant choisir le bon).
4. Une autre application peut monopoliser le micro en mode exclusif :
   ferme-la ou désactive le mode exclusif dans les propriétés du micro.

### Le micro ne marche pas (Linux)

Voir [LINUX.md](./LINUX.md) : PipeWire/PulseAudio, périphérique par
défaut, permissions du groupe `audio`.

### Le raccourci ne répond pas

- Conflit avec une autre application : l'assistant et les réglages le
  détectent à l'enregistrement et proposent d'en choisir un autre.
- Linux Wayland natif : le raccourci global peut ne pas être capté quand
  une application Wayland a le focus (limite du protocole). Utilise la
  bulle flottante ou le tray. Voir [LINUX.md](./LINUX.md).

### Le texte n'est pas inséré, il est copié

C'est le comportement de repli, annoncé dans l'interface : colle avec
Ctrl+V. Causes fréquentes : mode d'insertion « Copier » choisi, session
Wayland sans `wtype`/`ydotool`, ou fenêtre cible qui refuse la frappe
synthétique. Voir [LINUX.md](./LINUX.md) pour Wayland.

### L'application ne démarre pas (Windows)

Runtime WebView2 absent ou `WebView2Loader.dll` manquante à côté de
l'exécutable. Réinstalle avec l'installeur (il vérifie WebView2) ou
installe le runtime depuis
<https://developer.microsoft.com/microsoft-edge/webview2/>.

## Licence

Licence d'attribution JoynixScribe (JAL) v1.0 — voir `../LICENSE`.
