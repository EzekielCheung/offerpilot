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

' No MsgBox: a non-zero code is normal when the user closes the client,
' and the leftover dialog looks like a black console window.
If rc <> 0 Then
    Dim stamp
    stamp = Year(Now) & "-" & Right("0" & Month(Now), 2) & "-" & Right("0" & Day(Now), 2) & " " & Right("0" & Hour(Now), 2) & ":" & Right("0" & Minute(Now), 2) & ":" & Right("0" & Second(Now), 2)
    With fso.OpenTextFile(logPath, 8, True)
        .WriteLine(stamp & " [launcher] client exited with code " & rc)
        .Close
    End With
End If
