#!/usr/bin/env bash
# JoynixScribe desktop 3.1 — build Linux (AppImage + .deb), Tauri v2.
# Voir README.md (architecture, dépannage) et LINUX.md (X11/Wayland).
#
# Usage :
#   ./build-linux.sh            # AppImage + deb
#   ./build-linux.sh deb        # un seul format (deb | appimage)
#
# Prérequis (Ubuntu 24.04 / Debian 12+) :
#   sudo apt install build-essential curl wget file libssl-dev \
#     libwebkit2gtk-4.1-dev libgtk-3-dev libayatana-appindicator3-dev \
#     librsvg2-dev libasound2-dev libxkbcommon-dev
#   + Rust stable (https://rustup.rs) et la CLI Tauri v2
#     (cargo install tauri-cli --version "^2" --locked)
#
# Artefacts : src-tauri/target/release/bundle/{appimage,deb}/
set -euo pipefail

cd "$(dirname "$0")"
TARGETS="${1:-appimage,deb}"

echo "==> JoynixScribe desktop — build Linux (cibles : $TARGETS)"

# ── Outils ────────────────────────────────────────────────────────────────
missing=0
for tool in cargo rustc pkg-config; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "ERREUR : '$tool' introuvable." >&2
    missing=1
  fi
done
if [ "$missing" -ne 0 ]; then
  echo "Installe Rust via https://rustup.rs puis relance ce script." >&2
  exit 1
fi

# ── Bibliothèques système (webkit, gtk, tray, ALSA, xkbcommon) ───────────
declare -A PKG=(
  [webkit2gtk-4.1]=libwebkit2gtk-4.1-dev
  [gtk+-3.0]=libgtk-3-dev
  [ayatana-appindicator3-0.1]=libayatana-appindicator3-dev
  [alsa]=libasound2-dev
  [xkbcommon]=libxkbcommon-dev
  [librsvg-2.0]=librsvg2-dev
)
apt_pkgs=()
for pc in "${!PKG[@]}"; do
  if ! pkg-config --exists "$pc" 2>/dev/null; then
    echo "Manquant : $pc (paquet ${PKG[$pc]})"
    apt_pkgs+=("${PKG[$pc]}")
  fi
done
if [ "${#apt_pkgs[@]}" -gt 0 ]; then
  echo >&2
  echo "Installe les prérequis puis relance :" >&2
  echo "  sudo apt install build-essential curl wget file libssl-dev ${apt_pkgs[*]}" >&2
  exit 1
fi

# ── CLI Tauri ─────────────────────────────────────────────────────────────
if cargo tauri --version >/dev/null 2>&1; then
  TAURI=(cargo tauri)
elif command -v npx >/dev/null 2>&1; then
  echo "CLI Tauri absente : utilisation de npx @tauri-apps/cli@^2"
  TAURI=(npx --yes "@tauri-apps/cli@^2")
else
  echo "ERREUR : CLI Tauri v2 introuvable." >&2
  echo "  cargo install tauri-cli --version \"^2\" --locked" >&2
  exit 1
fi

# ── Build ─────────────────────────────────────────────────────────────────
# Le frontend est du HTML/CSS/JS statique (desktop/src) : rien à compiler.
# APPIMAGE_EXTRACT_AND_RUN : linuxdeploy/appimagetool sont eux-mêmes des
# AppImages ; sans FUSE (conteneur, CI), l'extraction évite l'échec.
export APPIMAGE_EXTRACT_AND_RUN="${APPIMAGE_EXTRACT_AND_RUN:-1}"
"${TAURI[@]}" build --bundles "$TARGETS"

echo
echo "==> Artefacts :"
find src-tauri/target/release/bundle -maxdepth 2 -type f \
  \( -name '*.AppImage' -o -name '*.deb' \) -print 2>/dev/null || true
echo
echo "Notes Linux :"
echo " - Session X11 : raccourci global Ctrl+Alt+Espace et insertion directe OK."
echo " - Session Wayland : le raccourci global peut ne pas être capté (limite"
echo "   du protocole) et l'insertion directe exige wtype (sway/Hyprland) ou"
echo "   ydotool ; sinon le texte est copié dans le presse-papiers (Ctrl+V)."
echo "   La bulle flottante reste le moyen fiable de dicter. Voir LINUX.md."
