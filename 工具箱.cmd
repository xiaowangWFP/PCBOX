@echo off
chcp 65001 >nul
setlocal EnableExtensions EnableDelayedExpansion

rem 所有路径从脚本位置推导，整个工作区复制到任意目录后仍可使用
for %%i in ("%~dp0.") do set "ROOT=%%~fi"
set "DIST=%ROOT%\dist"
set "ADB=%ROOT%\platform-tools\adb.exe"
set "AND=%ROOT%\android-client"
set "SRV=%ROOT%\pc-server"
set "DRV=%ROOT%\drivers"

rem Windows 保留端口（Hyper-V / WSL / Docker）可能占用 adb 默认端口 5037，导致 USB 端口转发（adb reverse）失效
set "ADB_BIN=%ROOT%\deps\platform-tools\adb.exe"
if not exist "!ADB_BIN!" set "ADB_BIN=%ADB%"
if not exist "!ADB_BIN!" set "ADB_BIN=adb"
set "ADB_PORT="
"!ADB_BIN!" -P 5037 start-server >nul 2>&1 && set "ADB_PORT=5037"
if not defined ADB_PORT ( "!ADB_BIN!" -P 20000 start-server >nul 2>&1 && set "ADB_PORT=20000" )
if not defined ADB_PORT ( "!ADB_BIN!" -P 20001 start-server >nul 2>&1 && set "ADB_PORT=20001" )
if not defined ADB_PORT ( "!ADB_BIN!" -P 20002 start-server >nul 2>&1 && set "ADB_PORT=20002" )
if defined ADB_PORT if not "!ADB_PORT!"=="5037" set "ANDROID_ADB_SERVER_PORT=!ADB_PORT!"

:MENU
cls
echo.
echo  ==========================================================
echo   手机连接电脑方案  -  工具箱
echo  ==========================================================
echo   工作区: %ROOT%
echo.
echo   [1]  环境检查 (JDK 21+ / Maven / Android SDK / ADB / ffmpeg)
echo.
echo   -- 虚拟屏幕 --
echo   [2]  安装驱动              (需管理员)
echo   [3]  绑定/刷新驱动         (需管理员)
echo.
echo   -- 虚拟摄像头 --
echo   [12] 注册虚拟摄像头驱动    (需管理员)
echo   [13] 卸载虚拟摄像头驱动    (需管理员)
echo.
echo   -- 安卓端 --
echo   [4]  构建 Debug APK
echo   [5]  构建 Release APK
echo   [6]  安装 APK 到手机       (ADB)
echo   [7]  查看已连接设备        (ADB)
echo.
echo   -- PC 服务端 --
echo   [8]  构建 jar
echo   [9]  启动服务（自动重启并打开控制台）
echo   [14] 静默后台启动（无黑框，缩进系统托盘）
echo   [15] 绑定全局启动快捷键（如 Ctrl+Alt+P）
echo.
echo   -- 共享 --
echo   [10] 打开发布目录 dist
echo   [11] 打包为 zip
echo   [0]  退出
echo  ==========================================================
set "CH="
set /p "CH=请选择 [0-15]: "

if "!CH!"=="0" exit /b 0
if "!CH!"=="1" goto ENV
if "!CH!"=="2" goto VDD_INSTALL
if "!CH!"=="3" goto VDD_BIND
if "!CH!"=="4" goto BLD_DEBUG
if "!CH!"=="5" goto BLD_RELEASE
if "!CH!"=="6" goto ADB_INSTALL
if "!CH!"=="7" goto ADB_DEVICES
if "!CH!"=="8" goto SRV_BUILD
if "!CH!"=="9" goto SRV_RUN
if "!CH!"=="10" goto OPEN_DIST
if "!CH!"=="11" goto PACKAGE
if "!CH!"=="12" goto SOFTCAM_INSTALL
if "!CH!"=="13" goto SOFTCAM_UNINSTALL
if "!CH!"=="14" goto SRV_SILENT
if "!CH!"=="15" goto SRV_SHORTCUT
goto MENU

:ENV
cls
echo  ---- 环境检查 ----
echo.
set "PC_ROOT=%ROOT%"
powershell -NoProfile -ExecutionPolicy Bypass -Command "& { $root=$env:PC_ROOT; $q=[char]34; function Get-JavaMajor([string]$exe){ $p=$ErrorActionPreference; $ErrorActionPreference='Continue'; try { $o=& $exe -version 2>&1 | Out-String; if($o -match ('version ' + $q + '(\d+)(?:\.(\d+))?')){ $m=[int]$Matches[1]; if($m -eq 1 -and $Matches[2]){$m=[int]$Matches[2]}; return $m } } catch {} finally { $ErrorActionPreference=$p }; return 0 }; Write-Host ' [Java / JDK]'; $jc=@(); $dj=Join-Path $root 'deps\jre\bin\java.exe'; if(Test-Path -LiteralPath $dj){$jc+=$dj}; if($env:JAVA_HOME){$hj=Join-Path $env:JAVA_HOME 'bin\java.exe'; if(Test-Path -LiteralPath $hj){$jc+=$hj}}; foreach($c in @(Get-Command java -All -ErrorAction SilentlyContinue)){if($c.Source){$jc+=$c.Source}}; $jc=@($jc|Select-Object -Unique); if($jc.Count -eq 0){ Write-Host '   [x] 未找到 java，需要 Java 21+（运行 pc-server\run.cmd 可自动下载 JRE 21）' } else { $ok21=$false; foreach($x in $jc){ $maj=Get-JavaMajor $x; if($maj -ge 21){ $ok21=$true; Write-Host ('   [v] Java ' + $maj + ' : ' + $x) } else { Write-Host ('   [!] Java ' + $maj + ' (过旧，服务端需 21+) : ' + $x) } }; if(-not $ok21){ Write-Host '   [x] 未检测到 Java 21+，运行服务端将会失败' } }; $jcc=Get-Command javac -ErrorAction SilentlyContinue; if($jcc){ Write-Host ('   [v] javac : ' + $jcc.Source) } elseif($env:JAVA_HOME -and (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin\javac.exe'))){ Write-Host ('   [v] javac : ' + (Join-Path $env:JAVA_HOME 'bin\javac.exe')) } else { Write-Host '   [.] 未检测到 javac（仅运行 jar 可用 JRE，源码编译 jar 需安装 JDK 21+）' }; Write-Host ''; Write-Host ' [Maven]'; $mc=Get-Command mvn -ErrorAction SilentlyContinue; if($mc){ $p=$ErrorActionPreference; $ErrorActionPreference='Continue'; $vl=(& $mc.Source -version 2>$null | Select-String -Pattern 'Apache Maven' | Select-Object -First 1); $ErrorActionPreference=$p; if($vl){ Write-Host ('   [v] ' + $vl.Line) } else { Write-Host ('   [v] ' + $mc.Source) } } else { Write-Host '   [x] 未找到 mvn，构建 pc-server jar 需安装 Maven 并加入 PATH' }; Write-Host ''; Write-Host ' [Android SDK]'; $sc=@(); if($env:ANDROID_HOME){$sc+=$env:ANDROID_HOME}; if($env:ANDROID_SDK_ROOT){$sc+=$env:ANDROID_SDK_ROOT}; $lp=Join-Path $root 'android-client\local.properties'; if(Test-Path -LiteralPath $lp){ foreach($ln in (Get-Content -LiteralPath $lp -Encoding UTF8 -ErrorAction SilentlyContinue)){ if($ln -match '^\s*sdk\.dir\s*=\s*(.+)$'){ $v=$Matches[1].Trim().Replace('\:',':').Replace('\\','\'); if($v){$sc+=$v} } } }; $sc+=@((Join-Path $root 'sdk'),'D:\android-sdk'); $sf=$null; foreach($s in ($sc|Where-Object{$_}|Select-Object -Unique)){ if(Test-Path -LiteralPath (Join-Path $s 'platforms\android-34')){$sf=$s; break} }; if($sf){ Write-Host ('   [v] ' + $sf) } else { Write-Host '   [x] 未找到含 platforms\android-34 的 Android SDK（已查 ANDROID_HOME / local.properties / sdk / D:\android-sdk）' }; Write-Host ''; Write-Host ' [ADB]'; $ac=@((Join-Path $root 'deps\platform-tools\adb.exe'),(Join-Path $root 'platform-tools\adb.exe')); $ap=Get-Command adb -ErrorAction SilentlyContinue; if($ap){$ac+=$ap.Source}; $af=$ac|Where-Object{$_ -and (Test-Path -LiteralPath $_)}|Select-Object -First 1; if($af){ Write-Host ('   [v] ' + $af) } else { Write-Host '   [x] 未找到 adb.exe' }; Write-Host ''; Write-Host ' [ffmpeg]'; $fc=@((Join-Path $root 'deps\ffmpeg\bin\ffmpeg.exe')); $fp=Get-Command ffmpeg -ErrorAction SilentlyContinue; if($fp){$fc+=$fp.Source}; $ff=$fc|Where-Object{$_ -and (Test-Path -LiteralPath $_)}|Select-Object -First 1; if($ff){ Write-Host ('   [v] ' + $ff) } else { Write-Host '   [x] 未找到 ffmpeg（运行服务端时 setup-env.ps1 可自动下载）' } }"
echo.
echo  [Gradle Wrapper]
if exist "%AND%\gradlew.bat" (echo    [v] %AND%\gradlew.bat) else (echo    [x] 缺少 %AND%\gradlew.bat)
echo.
echo  [PC 服务端 jar]
if exist "%SRV%\target\phone-console-pc.jar" (echo    [v] 已构建) else (echo    [.] 未构建，可用菜单 [8] 构建)
echo.
pause
goto MENU

:VDD_INSTALL
cls
echo  ---- 安装虚拟屏幕驱动（需管理员）----
echo.
net session >nul 2>&1
if errorlevel 1 (
    echo 当前非管理员，正在弹出 UAC 提权窗口...
    set "PC_TARGET_PS1=%DRV%\install-vdd.ps1"
    powershell -NoProfile -Command "try { Start-Process powershell.exe -Verb RunAs -ArgumentList @('-NoProfile','-ExecutionPolicy','Bypass','-NoExit','-File',([char]34 + $env:PC_TARGET_PS1 + [char]34)) } catch { Write-Host ('[取消或失败] ' + $_.Exception.Message) -ForegroundColor Yellow; exit 1 }"
    if errorlevel 1 pause
) else (
    powershell -NoProfile -ExecutionPolicy Bypass -File "%DRV%\install-vdd.ps1"
    pause
)
goto MENU

:VDD_BIND
cls
echo  ---- 绑定/刷新虚拟屏幕驱动（需管理员）----
echo.
net session >nul 2>&1
if errorlevel 1 (
    echo 当前非管理员，正在弹出 UAC 提权窗口...
    set "PC_TARGET_PS1=%DRV%\bind-vdd.ps1"
    powershell -NoProfile -Command "try { Start-Process powershell.exe -Verb RunAs -ArgumentList @('-NoProfile','-ExecutionPolicy','Bypass','-NoExit','-File',([char]34 + $env:PC_TARGET_PS1 + [char]34)) } catch { Write-Host ('[取消或失败] ' + $_.Exception.Message) -ForegroundColor Yellow; exit 1 }"
    if errorlevel 1 pause
) else (
    powershell -NoProfile -ExecutionPolicy Bypass -File "%DRV%\bind-vdd.ps1"
    pause
)
goto MENU

:SOFTCAM_INSTALL
cls
echo  ---- 注册虚拟摄像头驱动（需管理员）----
echo.
net session >nul 2>&1
if errorlevel 1 (
    echo 当前非管理员，正在弹出 UAC 提权窗口...
    set "PC_TARGET_PS1=%DRV%\install-softcam.ps1"
    powershell -NoProfile -Command "try { Start-Process powershell.exe -Verb RunAs -ArgumentList @('-NoProfile','-ExecutionPolicy','Bypass','-NoExit','-File',([char]34 + $env:PC_TARGET_PS1 + [char]34)) } catch { Write-Host ('[取消或失败] ' + $_.Exception.Message) -ForegroundColor Yellow; exit 1 }"
    if errorlevel 1 pause
) else (
    powershell -NoProfile -ExecutionPolicy Bypass -File "%DRV%\install-softcam.ps1"
    pause
)
goto MENU

:SOFTCAM_UNINSTALL
cls
echo  ---- 卸载虚拟摄像头驱动（需管理员）----
echo.
net session >nul 2>&1
if errorlevel 1 (
    echo 当前非管理员，正在弹出 UAC 提权窗口...
    set "PC_TARGET_PS1=%DRV%\uninstall-softcam.ps1"
    powershell -NoProfile -Command "try { Start-Process powershell.exe -Verb RunAs -ArgumentList @('-NoProfile','-ExecutionPolicy','Bypass','-NoExit','-File',([char]34 + $env:PC_TARGET_PS1 + [char]34)) } catch { Write-Host ('[取消或失败] ' + $_.Exception.Message) -ForegroundColor Yellow; exit 1 }"
    if errorlevel 1 pause
) else (
    powershell -NoProfile -ExecutionPolicy Bypass -File "%DRV%\uninstall-softcam.ps1"
    pause
)
goto MENU

:BLD_DEBUG
cls
echo  ---- 构建 Debug APK ----
echo.
pushd "%AND%" || (
    echo  [失败] 找不到目录 "%AND%"
    pause
    goto MENU
)
call gradlew.bat --no-daemon assembleDebug
set "RC=%errorlevel%"
popd
if "%RC%"=="0" (
    if not exist "%DIST%" mkdir "%DIST%"
    copy /y "%AND%\app\build\outputs\apk\debug\*.apk" "%DIST%\" >nul
    if errorlevel 1 (
        echo  [失败] 未能复制 Debug APK 到 %DIST%
    ) else (
        echo  [完成] APK 已输出到 %DIST%
    )
) else (
    echo  [失败] 构建失败，请查看上方日志。
)
pause
goto MENU

:BLD_RELEASE
cls
echo  ---- 构建 Release APK ----
echo.
if not exist "%AND%\keystore.properties" echo  [提示] 未配置 keystore.properties，产物将是未签名包。
echo.
pushd "%AND%" || (
    echo  [失败] 找不到目录 "%AND%"
    pause
    goto MENU
)
call gradlew.bat --no-daemon assembleRelease
set "RC=%errorlevel%"
popd
if "%RC%"=="0" (
    if not exist "%DIST%" mkdir "%DIST%"
    copy /y "%AND%\app\build\outputs\apk\release\*.apk" "%DIST%\" >nul
    if errorlevel 1 (
        echo  [失败] 未能复制 Release APK 到 %DIST%
    ) else (
        echo  [完成] APK 已输出到 %DIST%
    )
) else (
    echo  [失败] 构建失败，请查看上方日志。
)
pause
goto MENU

:ADB_INSTALL
cls
echo  ---- 安装 APK 到手机 ----
echo.
set "ADB_EXE=%ROOT%\deps\platform-tools\adb.exe"
if not exist "!ADB_EXE!" set "ADB_EXE=%ADB%"
if not exist "!ADB_EXE!" (
    for /f "delims=" %%p in ('where adb 2^>nul') do if not exist "!ADB_EXE!" set "ADB_EXE=%%p"
)
if not exist "!ADB_EXE!" (
    echo  [失败] 找不到 adb.exe（%ADB%）
    pause
    goto MENU
)
"!ADB_EXE!" devices
echo.
set "SEL="
set /p "SEL=输入 APK 路径（直接回车 = 使用 dist 中最新的 release 包）: "
if defined SEL set "SEL=!SEL:"=!"
if "!SEL!"=="" (
    for /f "delims=" %%f in ('dir /b /o-n "%DIST%\*release*.apk" 2^>nul') do (
        if not defined SEL set "SEL=%DIST%\%%f"
    )
)
if not defined SEL (
    echo  [失败] 未找到可安装的 APK。
    pause
    goto MENU
)
if not exist "!SEL!" (
    echo  [失败] 找不到 APK 文件: !SEL!
    pause
    goto MENU
)
echo.
echo 正在安装: !SEL!
"!ADB_EXE!" install -r "!SEL!"
pause
goto MENU

:ADB_DEVICES
cls
echo  ---- ADB 设备列表 ----
echo.
set "ADB_EXE=%ROOT%\deps\platform-tools\adb.exe"
if not exist "!ADB_EXE!" set "ADB_EXE=%ADB%"
if not exist "!ADB_EXE!" (
    for /f "delims=" %%p in ('where adb 2^>nul') do if not exist "!ADB_EXE!" set "ADB_EXE=%%p"
)
if not exist "!ADB_EXE!" (
    echo  [失败] 找不到 adb.exe（%ADB%）
) else (
    "!ADB_EXE!" devices -l
)
pause
goto MENU

:SRV_BUILD
cls
echo  ---- 构建 PC 服务端 jar ----
echo.
pushd "%SRV%" || (
    echo  [失败] 找不到目录 "%SRV%"
    pause
    goto MENU
)
call mvn -q -DskipTests package
set "RC=%errorlevel%"
popd
if "%RC%"=="0" (echo  [完成] %SRV%\target\phone-console-pc.jar) else (echo  [失败] 请检查 Maven / JDK 21+ 环境。)
pause
goto MENU

:SRV_RUN
cls
call "%SRV%\run.cmd"
goto MENU

:SRV_SILENT
cls
echo  ---- 静默后台启动 PC 服务端 ----
echo.
if not exist "%SRV%\launch-silent.vbs" (
    echo  [失败] 未找到 %SRV%\launch-silent.vbs
    pause
    goto MENU
)
wscript.exe "%SRV%\launch-silent.vbs"
echo  [已触发] 正在后台拉起服务端（若服务已在运行，则直接打开管理网页；若启动失败将弹窗提示）。
echo  启动成功后可在屏幕右下角系统托盘找到「手机控制台 PC 服务端」图标。
echo.
pause
goto MENU

:SRV_SHORTCUT
cls
echo  ---- 绑定全局启动快捷键 ----
echo.
set "PC_SHORTCUT_PS1=%SRV%\bind-shortcut.ps1"
powershell -NoProfile -ExecutionPolicy Bypass -Command "& { try { $raw = & $env:PC_SHORTCUT_PS1 -Action status; $r = $raw | ConvertFrom-Json; if (-not $r -or -not $r.ok) { Write-Host ('  [读取状态失败] ' + $r.error) } else { if ($r.bound) { Write-Host ('  当前已绑定快捷键: ' + $r.hotkey) } else { Write-Host '  当前状态: 尚未绑定快捷键' }; if ($r.desktopShortcut) { Write-Host '  桌面快捷方式: 已生成' }; if ($r.autoStart) { Write-Host '  开机静默自启: 已开启' } } } catch { Write-Host ('  [读取状态异常] ' + $_.Exception.Message) } }"
echo.
echo  说明: 绑定后在桌面按组合键即可直接无黑框启动服务；输入 unbind 可解除绑定。
set "HK="
set /p "HK=请输入快捷键（直接回车默认 Ctrl+Alt+P，输入 unbind 解除）: "
if /i "!HK!"=="unbind" goto SRV_SHORTCUT_UNBIND
if not defined HK set "HK=Ctrl+Alt+P"
set "DESK="
set /p "DESK=是否同时创建桌面快捷方式？[y/n，直接回车=保持不变]: "
set "AUTO="
set /p "AUTO=是否开启开机自动静默启动？[y/n，直接回车=保持不变]: "
set "PC_HOTKEY=!HK!"
set "PC_DESK=keep"
if /i "!DESK!"=="y" set "PC_DESK=enable"
if /i "!DESK!"=="n" set "PC_DESK=disable"
set "PC_AUTO=keep"
if /i "!AUTO!"=="y" set "PC_AUTO=enable"
if /i "!AUTO!"=="n" set "PC_AUTO=disable"
echo.
powershell -NoProfile -ExecutionPolicy Bypass -Command "& { try { $argsMap = @{ Action='bind'; Hotkey=$env:PC_HOTKEY; AutoStartMode=$env:PC_AUTO }; if ($env:PC_DESK -eq 'enable') { $argsMap.Desktop = $true } elseif ($env:PC_DESK -eq 'disable') { $argsMap.RemoveDesktop = $true }; $raw = & $env:PC_SHORTCUT_PS1 @argsMap; $r = $raw | ConvertFrom-Json; if ($r -and $r.ok) { Write-Host ('  [成功] 已绑定全局快捷键: ' + $r.hotkey); Write-Host ('  开始菜单捷径: ' + $r.startMenuPath) } else { Write-Host ('  [失败] ' + ($r.error)) } } catch { Write-Host ('  [失败] ' + $_.Exception.Message) } }"
echo.
pause
goto MENU

:SRV_SHORTCUT_UNBIND
echo.
set "PC_SHORTCUT_PS1=%SRV%\bind-shortcut.ps1"
powershell -NoProfile -ExecutionPolicy Bypass -Command "& { try { $raw = & $env:PC_SHORTCUT_PS1 -Action unbind -RemoveDesktop -AutoStartMode disable; $r = $raw | ConvertFrom-Json; if ($r -and $r.ok) { Write-Host '  [成功] 已解除启动快捷键及相关快捷方式。' } else { Write-Host ('  [失败] ' + ($r.error)) } } catch { Write-Host ('  [失败] ' + $_.Exception.Message) } }"
echo.
pause
goto MENU

:OPEN_DIST
if not exist "%DIST%" mkdir "%DIST%"
start "" explorer "%DIST%"
goto MENU

:PACKAGE
cls
echo  ---- 打包分享 ----
echo.
set "OUT=%ROOT%\分享包.zip"
set "PC_PKG_ROOT=%ROOT%"
set "PC_PKG_OUT=%OUT%"
powershell -NoProfile -Command "$ErrorActionPreference='Stop'; $root=$env:PC_PKG_ROOT; $out=$env:PC_PKG_OUT; $stage=Join-Path $env:TEMP ('phone-console-pkg-' + [guid]::NewGuid().ToString('N').Substring(0,8)); New-Item -ItemType Directory -Path $stage | Out-Null; try { $dirs=@('android-client','pc-server','drivers','platform-tools','dist'); foreach ($d in $dirs) { $src=Join-Path $root $d; if (-not (Test-Path -LiteralPath $src)) { continue }; $dst=Join-Path $stage $d; & robocopy $src $dst /E /XD .gradle .idea build target keystore .cxx /XF local.properties keystore.properties config.json '*.log' '*.lnk' '*.bak' /NFL /NDL /NJH /NJS /NC /NS /NP | Out-Null; if ($LASTEXITCODE -ge 8) { throw ('robocopy failed: ' + $d) } }; foreach ($rf in @('工具箱.cmd','README.MD')) { $rp=Join-Path $root $rf; if (Test-Path -LiteralPath $rp) { Copy-Item -LiteralPath $rp -Destination $stage } }; if (Test-Path -LiteralPath $out) { Remove-Item -LiteralPath $out -Force }; Compress-Archive -Path (Join-Path $stage '*') -DestinationPath $out -Force -CompressionLevel Optimal; Write-Host ('[完成] ' + $out) } finally { if (Test-Path -LiteralPath $stage) { Remove-Item -LiteralPath $stage -Recurse -Force -ErrorAction SilentlyContinue } }"
echo.
echo 该文件包含源代码、工具、驱动与产物，可直接发给其他电脑使用。
echo 复制到新电脑后，重新运行 环境检查 确认 JDK 21+ / Maven / Android SDK 即可。
echo.
pause
goto MENU
