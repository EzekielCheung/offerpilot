' ============================================================
'  OfferPilot desktop client - silent launcher
'
'  Same thing as the .bat launcher, but with no console window.
'  Output goes to launcher.log next to this file; once the
'  client is up, use Ctrl+Shift+L inside it for live logs.
'
'  Keep this file ASCII-only: wscript reads .vbs as ANSI, so
'  UTF-8 Chinese in here turns into mojibake in the dialog.
' ============================================================
Option Explicit

Dim shell, fso, here, logPath, cmd, rc

Set shell = CreateObject("WScript.Shell")
Set fso = CreateObject("Scripting.FileSystemObject")

here = fso.GetParentFolderName(WScript.ScriptFullName)
logPath = here & "\launcher.log"

' Electron must start as a GUI app. If ELECTRON_RUN_AS_NODE leaks in from the
' parent environment, electron.exe runs as plain Node and dies on "app is undefined".
Dim envProc
Set envProc = shell.Environment("PROCESS")
envProc("ELECTRON_RUN_AS_NODE") = ""

' ????????????? PROCESS ????cmd ???????????
cmd = "cmd /c set ""ELECTRON_RUN_AS_NODE="" && cd /d """ & here & """ && npm run dev > """ & logPath & """ 2>&1"

' 0 = hidden window, True = wait until the client exits
rc = shell.Run(cmd, 0, True)

If rc <> 0 Then
    MsgBox "OfferPilot failed to start (exit code " & rc & ")." & vbCrLf & vbCrLf & _
           "Details:" & vbCrLf & logPath, vbCritical, "OfferPilot"
End If
