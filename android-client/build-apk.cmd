@echo off
rem 一键打包签名 APK，产物：dist\phone-console-<版本>-release.apk
setlocal EnableDelayedExpansion
cd /d "%~dp0"

if not defined ANDROID_HOME if exist "..\sdk" set "ANDROID_HOME=%~dp0..\sdk"
if not defined ANDROID_HOME set "ANDROID_HOME=D:\android-sdk"
if not defined ANDROID_SDK_ROOT set "ANDROID_SDK_ROOT=%ANDROID_HOME%"

rem AGP 8.5.2 与 JDK 22+ 存在 Lint/构建兼容问题，优先检测 JDK 17~21
call :resolve_jdk

call gradlew.bat --no-daemon assembleRelease
if errorlevel 1 (
    echo [失败] 打包中断，请检查上方日志。
    exit /b 1
)

if not exist "..\dist" mkdir "..\dist"
copy /y "app\build\outputs\apk\release\*.apk" "..\dist\" >nul
if errorlevel 1 (
    echo [失败] 拷贝 APK 产物失败。
    exit /b 1
)
echo [完成] 产物已复制到 ..\dist\
endlocal
exit /b 0

:resolve_jdk
set "CURRENT_VER="
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\javac.exe" (
    for /f "tokens=2" %%V in ('"%JAVA_HOME%\bin\javac.exe" -version 2^>^&1') do set "CURRENT_VER=%%V"
) else (
    for /f "tokens=2" %%V in ('javac -version 2^>^&1') do set "CURRENT_VER=%%V"
)
for /f "tokens=1 delims=." %%M in ("!CURRENT_VER!") do set "CURRENT_MAJOR=%%M"
if defined CURRENT_MAJOR (
    if !CURRENT_MAJOR! GEQ 17 if !CURRENT_MAJOR! LEQ 21 (
        exit /b 0
    )
)
for %%D in ("%~dp0..\deps\jdk" "D:\Java21" "D:\Java17") do (
    if exist "%%~D\bin\javac.exe" (
        set "JAVA_HOME=%%~D"
        set "PATH=%%~D\bin;!PATH!"
        exit /b 0
    )
)
for /d %%D in ("%ProgramFiles%\Java\jdk-21*" "%ProgramFiles%\Eclipse Adoptium\jdk-21*" "%ProgramFiles%\Microsoft\jdk-21*") do (
    if exist "%%~D\bin\javac.exe" (
        set "JAVA_HOME=%%~D"
        set "PATH=%%~D\bin;!PATH!"
        exit /b 0
    )
)
exit /b 0
