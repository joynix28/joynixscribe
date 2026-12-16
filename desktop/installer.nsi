; Installeur JoynixScribe pour Windows (NSIS, installation par utilisateur, sans admin)
Unicode true
!include "MUI2.nsh"
!include "FileFunc.nsh"

!define APP_NAME "JoynixScribe"
!define APP_VERSION "3.1.1"
!define APP_PUBLISHER "Joynix"
!define APP_EXE "JoynixScribe.exe"
!define APP_ID "com.joynix.joynixscribe"
!define UNINST_KEY "Software\Microsoft\Windows\CurrentVersion\Uninstall\${APP_NAME}"

Name "${APP_NAME} ${APP_VERSION}"
OutFile "JoynixScribe-Setup-${APP_VERSION}.exe"
InstallDir "$LOCALAPPDATA\Programs\${APP_NAME}"
InstallDirRegKey HKCU "Software\${APP_NAME}" "InstallDir"
RequestExecutionLevel user
SetCompressor /SOLID lzma
BrandingText "${APP_NAME} — dictée vocale IA"
ShowInstDetails show
ShowUninstDetails show

!define MUI_ABORTWARNING
!define MUI_ICON "src-tauri\icons\icon.ico"
!define MUI_UNICON "src-tauri\icons\icon.ico"
!define MUI_WELCOMEPAGE_TITLE "Installer ${APP_NAME}"
!define MUI_WELCOMEPAGE_TEXT "JoynixScribe transforme votre voix en texte avec Gemini, Groq, Cloudflare ou Aperture. Raccourci global configurable, bulle flottante optionnelle, assistant de configuration au premier lancement.$\r$\n$\r$\nAucune capture d'écran, aucune télémétrie : seul l'audio part chez le fournisseur que vous choisissez.$\r$\n$\r$\nL'installation se fait pour votre compte Windows, sans droits administrateur. Au premier lancement, un assistant pas à pas configure le fournisseur, le micro (Windows demandera l'autorisation), le raccourci clavier et la bulle flottante."
!define MUI_FINISHPAGE_RUN "$INSTDIR\${APP_EXE}"
!define MUI_FINISHPAGE_RUN_TEXT "Lancer ${APP_NAME}"
!define MUI_FINISHPAGE_SHOWREADME ""
!define MUI_FINISHPAGE_SHOWREADME_NOTCHECKED
!define MUI_FINISHPAGE_LINK "Dépôt GitHub"
!define MUI_FINISHPAGE_LINK_LOCATION "https://github.com/joynix28/joynixscribe"

!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_COMPONENTS
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH

!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES

!insertmacro MUI_LANGUAGE "French"

LangString DESC_APP ${LANG_FRENCH} "Application JoynixScribe et fichiers nécessaires."
LangString DESC_DESKTOP ${LANG_FRENCH} "Ajoute un raccourci JoynixScribe sur le Bureau."
LangString DESC_AUTOSTART ${LANG_FRENCH} "Démarre JoynixScribe automatiquement à l'ouverture de session."

; Le runtime Microsoft Edge WebView2 est requis (préinstallé sur Windows 11
; et la plupart des Windows 10 à jour). Sans lui, l'application ne peut pas
; afficher son interface : on prévient AVANT d'installer, avec le lien
; officiel, plutôt que de laisser un échec silencieux au premier lancement.
Function .onInit
  ReadRegStr $0 HKLM "SOFTWARE\WOW6432Node\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}" "pv"
  StrCmp $0 "" 0 WebView2Ok
  ReadRegStr $0 HKCU "Software\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}" "pv"
  StrCmp $0 "" 0 WebView2Ok
  MessageBox MB_YESNO|MB_ICONEXCLAMATION "Le runtime Microsoft Edge WebView2, nécessaire à JoynixScribe, semble absent de ce PC.$\r$\n$\r$\nOuvrir la page officielle de téléchargement Microsoft ? (Installez le runtime, puis relancez cet installeur. Choisir Non pour installer quand même.)" IDYES OpenWebView2 IDNO WebView2Ok
  OpenWebView2:
    ExecShell "open" "https://developer.microsoft.com/microsoft-edge/webview2/"
    Abort
  WebView2Ok:
FunctionEnd

Section "Application JoynixScribe" SEC_APP
  ; Mise a jour sur place : meme dossier d'installation et meme identifier
  ; (com.joynix.joynixscribe), donc reglages, cles API et historique sont
  ; conserves. Ne pas changer APP_ID ni InstallDir sans migration.
  SectionIn RO
  SetOutPath "$INSTDIR"
  SetOverwrite on

  ; Ferme une instance éventuellement ouverte pour pouvoir remplacer l'exécutable.
  nsExec::Exec 'taskkill /IM "${APP_EXE}" /F'
  Pop $0
  Sleep 400

  File "/oname=${APP_EXE}" "src-tauri\target\x86_64-pc-windows-gnu\release\joynixscribe-desktop.exe"
  ; Le runtime WebView2 est fourni par Windows, mais son chargeur (binaire
  ; GNU) doit accompagner l'exécutable, sinon l'application ne démarre pas.
  File "/oname=WebView2Loader.dll" "src-tauri\target\x86_64-pc-windows-gnu\release\WebView2Loader.dll"
  File "/oname=LICENSE.txt" "..\LICENSE"
  File "/oname=README.txt" "README.md"

  WriteUninstaller "$INSTDIR\Uninstall.exe"

  CreateDirectory "$SMPROGRAMS\${APP_NAME}"
  CreateShortcut "$SMPROGRAMS\${APP_NAME}\${APP_NAME}.lnk" "$INSTDIR\${APP_EXE}" "" "$INSTDIR\${APP_EXE}" 0
  CreateShortcut "$SMPROGRAMS\${APP_NAME}\Désinstaller.lnk" "$INSTDIR\Uninstall.exe"

  WriteRegStr HKCU "Software\${APP_NAME}" "InstallDir" "$INSTDIR"
  WriteRegStr HKCU "Software\${APP_NAME}" "Version" "${APP_VERSION}"

  WriteRegStr HKCU "${UNINST_KEY}" "DisplayName" "${APP_NAME}"
  WriteRegStr HKCU "${UNINST_KEY}" "DisplayVersion" "${APP_VERSION}"
  WriteRegStr HKCU "${UNINST_KEY}" "Publisher" "${APP_PUBLISHER}"
  WriteRegStr HKCU "${UNINST_KEY}" "DisplayIcon" "$INSTDIR\${APP_EXE}"
  WriteRegStr HKCU "${UNINST_KEY}" "UninstallString" '"$INSTDIR\Uninstall.exe"'
  WriteRegStr HKCU "${UNINST_KEY}" "QuietUninstallString" '"$INSTDIR\Uninstall.exe" /S'
  WriteRegStr HKCU "${UNINST_KEY}" "InstallLocation" "$INSTDIR"
  WriteRegStr HKCU "${UNINST_KEY}" "URLInfoAbout" "https://github.com/joynix28/joynixscribe"
  WriteRegDWORD HKCU "${UNINST_KEY}" "NoModify" 1
  WriteRegDWORD HKCU "${UNINST_KEY}" "NoRepair" 1

  ${GetSize} "$INSTDIR" "/S=0K" $0 $1 $2
  IntFmt $0 "0x%08X" $0
  WriteRegDWORD HKCU "${UNINST_KEY}" "EstimatedSize" "$0"
SectionEnd

Section "Raccourci sur le Bureau" SEC_DESKTOP
  CreateShortcut "$DESKTOP\${APP_NAME}.lnk" "$INSTDIR\${APP_EXE}" "" "$INSTDIR\${APP_EXE}" 0
SectionEnd

Section /o "Démarrer avec Windows" SEC_AUTOSTART
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Run" "${APP_NAME}" '"$INSTDIR\${APP_EXE}"'
SectionEnd

!insertmacro MUI_FUNCTION_DESCRIPTION_BEGIN
  !insertmacro MUI_DESCRIPTION_TEXT ${SEC_APP} $(DESC_APP)
  !insertmacro MUI_DESCRIPTION_TEXT ${SEC_DESKTOP} $(DESC_DESKTOP)
  !insertmacro MUI_DESCRIPTION_TEXT ${SEC_AUTOSTART} $(DESC_AUTOSTART)
!insertmacro MUI_FUNCTION_DESCRIPTION_END

Section "Uninstall"
  nsExec::Exec 'taskkill /IM "${APP_EXE}" /F'
  Pop $0

  Delete "$DESKTOP\${APP_NAME}.lnk"
  Delete "$SMPROGRAMS\${APP_NAME}\${APP_NAME}.lnk"
  Delete "$SMPROGRAMS\${APP_NAME}\Désinstaller.lnk"
  RMDir "$SMPROGRAMS\${APP_NAME}"

  Delete "$INSTDIR\${APP_EXE}"
  Delete "$INSTDIR\WebView2Loader.dll"
  Delete "$INSTDIR\LICENSE.txt"
  Delete "$INSTDIR\README.txt"
  Delete "$INSTDIR\Uninstall.exe"
  RMDir "$INSTDIR"

  DeleteRegValue HKCU "Software\Microsoft\Windows\CurrentVersion\Run" "${APP_NAME}"
  DeleteRegKey HKCU "Software\${APP_NAME}"
  DeleteRegKey HKCU "${UNINST_KEY}"

  MessageBox MB_YESNO|MB_ICONQUESTION "Supprimer aussi vos réglages, vos clés API et votre historique ?" IDNO KeepData
  RMDir /r "$APPDATA\${APP_ID}"
  KeepData:
SectionEnd
