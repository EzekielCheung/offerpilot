' OfferPilot client - silent launcher (ASCII filename on purpose).
'
' cmd.exe cannot reliably parse a .vbs path containing full-width brackets,
' so the Chinese-named launcher is kept as documentation only; the .bat
' calls this fixed ASCII path instead.
'
' Window style 0 = hidden, True = wait until the client exits.
Option Explicit

Dim shell, fso, here, logPath, command, envProc

Set shell = CreateObject("WScript.Shell")
Set fso = CreateObject("Scripting.FileSystemObject")

here = fso.GetParentFolderName(WScript.ScriptFullName)
logPath = here & "\launcher.log"

' ELECTRON_RUN_AS_NODE makes electron.exe run as plain Node and crash on
' "app is undefined". Clear it in the process block and again in the
' command line (the PROCESS block alone was not inherited reliably).
Set envProc = shell.Environment("PROCESS")
envProc("ELECTRON_RUN_AS_NODE") = ""

command = "cmd /c set ""ELECTRON_RUN_AS_NODE="" && cd /d """ & here & """ && npm run dev > """ & logPath & """ 2>&1"

rc = shell.Run(command, 0, True)

' NEVER show a MsgBox here. A non-zero exit is normal whenever the user
' closes the client, and the dialog left behind is what users perceive as
' the "black console window". Failures are recorded in launcher.log instead.
stamp = Year(Now) & "-" & Right("0" & Month(Now), 2) & "-" & Right("0" & Day(Now), 2) _
      & " " & Right("0" & Hour(Now), 2) & ":" & Right("0" & Minute(Now), 2) & ":" & Right("0" & Second(Now), 2)
If rc <> 0 Then
    With fso.OpenTextFile(logPath, 8, True)
        .WriteLine(stamp & " [launcher] client exited with code " & rc)
        .Close
    End With
End If
