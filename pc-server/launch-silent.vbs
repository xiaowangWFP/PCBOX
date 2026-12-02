Set fso = CreateObject("Scripting.FileSystemObject")
Set shell = CreateObject("WScript.Shell")
dir = fso.GetParentFolderName(WScript.ScriptFullName)
shell.CurrentDirectory = dir
Function QuoteArg(s)
    If s = "" Or InStr(s, " ") > 0 Or InStr(s, vbTab) > 0 Or InStr(s, """") > 0 Then
        QuoteArg = """" & Replace(s, """", "\""") & """"
    Else
        QuoteArg = s
    End If
End Function
extra = ""
For i = 0 To WScript.Arguments.Count - 1
    extra = extra & " " & QuoteArg(WScript.Arguments(i))
Next
scriptQuoted = """" & Replace(dir & "\run-silent.ps1", """", "\""") & """"
shell.Run "powershell.exe -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File " & scriptQuoted & extra, 0, False
