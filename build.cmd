@echo off
rem Builds VidComp.exe with the C# compiler included in Windows. Nothing to install.
cd /d "%~dp0"
"%WINDIR%\Microsoft.NET\Framework64\v4.0.30319\csc.exe" /nologo /target:winexe /optimize+ /warn:4 ^
  /win32manifest:app.manifest /win32icon:app.ico /resource:app.ico /r:System.Web.Extensions.dll /out:VidComp.exe VidComp.cs
if errorlevel 1 exit /b 1
echo Built %~dp0VidComp.exe
