; SPDX-License-Identifier: AGPL-3.0-or-later

Var AuloudDeleteAppData

!macro NSIS_HOOK_PREUNINSTALL
  StrCpy $AuloudDeleteAppData $DeleteAppDataCheckboxState
  ; Tauri's identifier directories can also contain a user-selected workspace.
  StrCpy $DeleteAppDataCheckboxState 0
  InitPluginsDir
  ; Stage the executable now, but defer app-data cleanup until after uninstall.
  ClearErrors
  CopyFiles /SILENT "$INSTDIR\${MAINBINARYNAME}.exe" "$PLUGINSDIR"
  ${If} ${Errors}
    Abort "Could not verify which folders the uninstaller can safely remove."
  ${EndIf}
  ClearErrors
  ExecWait '"$PLUGINSDIR\${MAINBINARYNAME}.exe" --auloud-uninstall-check "$INSTDIR\."' $1
  ${If} ${Errors}
  ${OrIf} $1 != 0
    Abort "Could not verify that the install folder is safe to remove. Check that the workspace is separate from the install folder and that the install folder contains no directory links."
  ${EndIf}
!macroend

!macro NSIS_HOOK_POSTUNINSTALL
  ${If} $UpdateMode != 1
    StrCpy $0 "Your books folder was kept. Some app data could not be safely removed."
    ${If} ${FileExists} "$PLUGINSDIR\${MAINBINARYNAME}.exe"
      SetOutPath "$PLUGINSDIR"
      ClearErrors
      ExecWait '"$PLUGINSDIR\${MAINBINARYNAME}.exe" --auloud-uninstall "$AuloudDeleteAppData" "$PLUGINSDIR\auloud-uninstall-result.txt"' $1
      ${IfNot} ${Errors}
      ${AndIf} $1 = 0
        ClearErrors
        FileOpen $1 "$PLUGINSDIR\auloud-uninstall-result.txt" r
        ${IfNot} ${Errors}
          FileReadUTF16LE $1 $2
          FileClose $1
          ${If} $2 != ""
            StrCpy $0 $2
          ${EndIf}
        ${EndIf}
      ${EndIf}
      SetOutPath "$TEMP"
    ${EndIf}
    DetailPrint "$0"
    ${IfNot} ${Silent}
    ${AndIf} $PassiveMode != 1
      MessageBox MB_OK|MB_ICONINFORMATION "$0"
    ${EndIf}
  ${EndIf}
!macroend
