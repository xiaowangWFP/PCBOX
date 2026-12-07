@echo off

chcp 65001 >nul
setlocal EnableExtensions
cd /d "%~dp0"
title PC 服务端

echo ================================================================
echo  * 首次启动可能会慢一点
echo  * 启动完成后会自动打开网页控制台
echo ================================================================
echo.

set "PC_WS_PORT=8500"
set "PC_HTTP_PORT=8501"
for /f "tokens=1,2 delims=," %%a in ('powershell -NoProfile -ExecutionPolicy Bypass -Command "$ws=8500;$http=8501; if (Test-Path -LiteralPath 'config.json') { try { $c = ConvertFrom-Json ([System.IO.File]::ReadAllText('config.json', [System.Text.Encoding]::UTF8)); if ($c.network.wsPort) { $ws=[int]$c.network.wsPort }; if ($c.network.httpPort) { $http=[int]$c.network.httpPort } } catch {} }; Write-Output ($ws.ToString()+','+$http.ToString())"') do (
    set "PC_WS_PORT=%%a"
    set "PC_HTTP_PORT=%%b"
)

echo [1/4] 结束旧实例（端口 %PC_WS_PORT% / %PC_HTTP_PORT%）...
powershell -NoProfile -ExecutionPolicy Bypass -Command "$ports=@([int]$env:PC_WS_PORT,[int]$env:PC_HTTP_PORT); $ids = Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue | Where-Object { $ports -contains $_.LocalPort } | Select-Object -ExpandProperty OwningProcess -Unique; foreach ($id in $ids) { $p = Get-Process -Id $id -ErrorAction SilentlyContinue; if ($p -and ($p.ProcessName -eq 'java' -or $p.ProcessName -eq 'javaw')) { Write-Host ('  结束旧实例 PID ' + $id); Stop-Process -Id $id -Force -ErrorAction SilentlyContinue } }"
powershell -NoProfile -ExecutionPolicy Bypass -Command "$q=[char]39; $flt=('Name='+$q+'java.exe'+$q+' OR Name='+$q+'javaw.exe'+$q); $procs = Get-CimInstance Win32_Process -Filter $flt -ErrorAction SilentlyContinue | Where-Object { $_.CommandLine -like '*phone-console-pc.jar*' }; foreach ($p in $procs) { Write-Host ('  结束残留进程 PID ' + $p.ProcessId); Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue }"

rem 等端口真正释放，避免新旧实例抢端口
powershell -NoProfile -ExecutionPolicy Bypass -Command "$ports=@([int]$env:PC_WS_PORT,[int]$env:PC_HTTP_PORT); for ($i=0; $i -lt 24; $i++) { $used = Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue | Where-Object { $ports -contains $_.LocalPort }; if (-not $used) { exit 0 }; Start-Sleep -Milliseconds 250 }; exit 1"
if errorlevel 1 (
    echo   端口 %PC_WS_PORT% / %PC_HTTP_PORT% 仍被占用，且占用者不是 java 进程。
    echo   请检查是否有其他程序占用了这两个端口，或在 config.json 中修改端口后重试。
    pause
    exit /b 1
)
echo   旧实例已清理完成
echo.

echo [2/4] 检查运行环境...
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0setup-env.ps1"
if errorlevel 1 (
    echo.
    echo 环境未就绪，已中止启动。补齐依赖后重新双击本脚本即可。
    pause
    exit /b 1
)
echo.

rem 把本地依赖目录加入 PATH，服务端默认配置里的 adb / ffmpeg 即可直接命中
set "DEPS=%~dp0..\deps"
if exist "%~dp0..\platform-tools\adb.exe" set "PATH=%~dp0..\platform-tools;%PATH%"
if exist "%DEPS%\platform-tools\adb.exe" set "PATH=%DEPS%\platform-tools;%PATH%"
if exist "%DEPS%\ffmpeg\bin\ffmpeg.exe" set "PATH=%DEPS%\ffmpeg\bin;%PATH%"
if exist "%DEPS%\jre\bin\java.exe" set "PATH=%DEPS%\jre\bin;%PATH%"
echo.

rem Hyper-V / WSL / Docker 常把 5037 划入 Windows 保留端口段，导致 adb 服务无法启动、adb reverse 失效（手机端连不上 8500）
set "PC_ADB_PORT="
adb -P 5037 start-server >nul 2>&1 && set "PC_ADB_PORT=5037"
if not defined PC_ADB_PORT ( adb -P 20000 start-server >nul 2>&1 && set "PC_ADB_PORT=20000" )
if not defined PC_ADB_PORT ( adb -P 20001 start-server >nul 2>&1 && set "PC_ADB_PORT=20001" )
if not defined PC_ADB_PORT ( adb -P 20002 start-server >nul 2>&1 && set "PC_ADB_PORT=20002" )
if defined PC_ADB_PORT if not "%PC_ADB_PORT%"=="5037" (
    set "ANDROID_ADB_SERVER_PORT=%PC_ADB_PORT%"
    echo   提示：adb 默认端口 5037 被系统保留，本次改用 %PC_ADB_PORT% 以保证 USB 端口转发可用。
)
echo.

echo [3/4] 检查 jar...
if not exist "target\phone-console-pc.jar" (
    echo   未找到 jar，正在打包...
    where mvn >nul 2>&1
    if errorlevel 1 (
        echo   [失败] 未找到 mvn 命令，请安装 Maven 与 JDK 21+ 后重试（或运行 工具箱.cmd [8]）。
        pause
        exit /b 1
    )
    where javac >nul 2>&1
    if errorlevel 1 (
        echo   [提示] 未在 PATH 中检测到 javac，若打包失败请确认已安装 JDK 21+（而非仅 JRE）。
    )
    call mvn -q -DskipTests package
    if errorlevel 1 (
        echo   打包失败，请检查 Maven / JDK 21+ 环境。
        pause
        exit /b 1
    )
)
echo   jar 就绪
echo.

echo [4/4] 启动服务，就绪后将自动打开网页控制台（http://127.0.0.1:%PC_HTTP_PORT%/）...
echo.

rem 后台等待 HTTP 端口就绪后打开浏览器，不阻塞前台日志；若服务进程提前退出则停止等待
start "" /b powershell -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -Command "$port=[int]$env:PC_HTTP_PORT; $q=[char]39; $flt=('Name='+$q+'java.exe'+$q+' OR Name='+$q+'javaw.exe'+$q); for ($i=0; $i -lt 80; $i++) { $c = New-Object Net.Sockets.TcpClient; try { $c.Connect('127.0.0.1', $port); Start-Process ('http://127.0.0.1:' + $port + '/'); break } catch { if ($i -ge 8) { $alive = Get-CimInstance Win32_Process -Filter $flt -ErrorAction SilentlyContinue | Where-Object { $_.CommandLine -like '*phone-console-pc.jar*' }; if (-not $alive) { break } }; Start-Sleep -Milliseconds 500 } finally { $c.Dispose() } }"

rem 优先用本地下载的 Java 21+ JRE，其次 JAVA_HOME（>=21），最后 PATH 里的 Java 21+
set "JAVA_CMD=java"
for /f "delims=" %%j in ('powershell -NoProfile -ExecutionPolicy Bypass -Command "$q=[char]34; function Ok([string]$e){ if(-not $e -or -not (Test-Path -LiteralPath $e)){return $false}; try { $psi=New-Object System.Diagnostics.ProcessStartInfo; $psi.FileName=$e; $psi.Arguments='-version'; $psi.UseShellExecute=$false; $psi.RedirectStandardError=$true; $psi.RedirectStandardOutput=$true; $psi.CreateNoWindow=$true; $pr=[System.Diagnostics.Process]::Start($psi); $err=$pr.StandardError.ReadToEnd(); $out=$pr.StandardOutput.ReadToEnd(); $pr.WaitForExit(); $txt=$err+$out; if($txt -match ('version '+$q+'(\d+)(?:\.(\d+))?')){ $m=[int]$Matches[1]; if($m -eq 1 -and $Matches[2]){$m=[int]$Matches[2]}; return $m -ge 21 } } catch {}; return $false }; $cands=@(); if($env:DEPS){$cands+=(Join-Path $env:DEPS 'jre\bin\java.exe')}; if($env:JAVA_HOME){$cands+=(Join-Path $env:JAVA_HOME 'bin\java.exe')}; foreach($c in @(Get-Command java -All -ErrorAction SilentlyContinue)){if($c.Source){$cands+=$c.Source}}; $seen=@{}; foreach($x in $cands){ if(-not $x -or $seen[$x]){continue}; $seen[$x]=$true; if(Ok $x){ Write-Output $x; exit 0 } }"') do (
    set "JAVA_CMD=%%j"
)

rem P0：限制堆与元空间上限，避免默认堆随物理内存膨胀；多端并发 OOM 时可把 -Xmx256m 调到 384m
"%JAVA_CMD%" -Xms64m -Xmx256m -XX:+UseSerialGC -XX:MaxMetaspaceSize=128m -jar target\phone-console-pc.jar
set "EXITCODE=%errorlevel%"

echo.
echo 服务已退出（退出码 %EXITCODE%）。再次双击本脚本即可重启。
pause
