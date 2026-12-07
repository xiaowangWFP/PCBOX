param(
    [switch]$OpenBrowser,
    [int]$WaitPid = 0
)

$ErrorActionPreference = "Stop"
$srvDir = Split-Path -Parent $MyInvocation.MyCommand.Definition
$rootDir = Split-Path -Parent $srvDir
Set-Location -LiteralPath $srvDir

function Show-LaunchError([string]$message) {
    try {
        $errLog = Join-Path $srvDir "server.err.log"
        $stamp = Get-Date -Format "yyyy-MM-dd HH:mm:ss"
        Add-Content -LiteralPath $errLog -Value ("[$stamp] [run-silent] " + $message) -Encoding UTF8
    } catch { }
    try {
        $ws = New-Object -ComObject WScript.Shell
        [void]$ws.Popup($message, 10, "手机控制台 PC 服务端启动失败", 16)
    } catch { }
}

# 读取当前配置中的端口（默认 ws=8500, http=8501）
$wsPort = 8500
$httpPort = 8501
$cfgPath = Join-Path $srvDir "config.json"
if (Test-Path -LiteralPath $cfgPath) {
    try {
        $cfg = Get-Content -Raw -Encoding UTF8 -LiteralPath $cfgPath | ConvertFrom-Json
        if ($cfg.network.wsPort) { $wsPort = [int]$cfg.network.wsPort }
        if ($cfg.network.httpPort) { $httpPort = [int]$cfg.network.httpPort }
    } catch { }
}

function Test-PortListening([int]$port) {
    try {
        $listeners = [System.Net.NetworkInformation.IPGlobalProperties]::GetIPGlobalProperties().GetActiveTcpListeners()
        foreach ($ep in $listeners) {
            if ($ep.Port -eq $port) { return $true }
        }
    } catch { }
    return $false
}

function Test-Java21([string]$exePath) {
    if (-not $exePath -or -not (Test-Path -LiteralPath $exePath)) { return $false }
    $probeExe = $exePath
    if ([System.IO.Path]::GetFileName($exePath).ToLowerInvariant() -eq "javaw.exe") {
        $siblingJava = Join-Path (Split-Path -Parent $exePath) "java.exe"
        if (Test-Path -LiteralPath $siblingJava) {
            $probeExe = $siblingJava
        } else {
            return $false
        }
    }
    $prev = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $out = & $probeExe -version 2>&1 | Out-String
        if ($out -match 'version "(\d+)(?:\.(\d+))?') {
            $major = [int]$Matches[1]
            if ($major -eq 1 -and $Matches[2]) { $major = [int]$Matches[2] }
            return $major -ge 21
        }
    } catch {
        return $false
    } finally {
        $ErrorActionPreference = $prev
    }
    return $false
}

if ($WaitPid -gt 0) {
    $cleanExit = $false
    for ($w = 0; $w -lt 80; $w++) {
        $proc = Get-Process -Id $WaitPid -ErrorAction SilentlyContinue
        $busy = (Test-PortListening $httpPort) -or (Test-PortListening $wsPort)
        if (-not $proc -and -not $busy) {
            $cleanExit = $true
            break
        }
        Start-Sleep -Milliseconds 150
    }
    if (-not $cleanExit) {
        $stillProc = Get-Process -Id $WaitPid -ErrorAction SilentlyContinue
        if ($stillProc) {
            Show-LaunchError "旧服务端进程 (PID $WaitPid) 未能在 12 秒内退出，静默重启已中止。"
            exit 3
        }
    }
}

# 若服务端已在当前桌面运行，直接打开管理网页，不再重复拉起导致端口冲突弹窗
if (Test-PortListening $httpPort) {
    Start-Process ("http://127.0.0.1:" + $httpPort + "/")
    exit 0
}

# 把项目内置依赖加入 PATH，确保 adb / ffmpeg 可直接命中
$extraPaths = @(
    (Join-Path $rootDir "platform-tools"),
    (Join-Path $rootDir "deps\platform-tools"),
    (Join-Path $rootDir "deps\ffmpeg\bin"),
    (Join-Path $rootDir "deps\jre\bin")
) | Where-Object { Test-Path -LiteralPath $_ }
if ($extraPaths.Count -gt 0) {
    $env:PATH = ($extraPaths -join ";") + ";" + $env:PATH
}

# Windows 保留端口（Hyper-V / WSL / Docker）可能占用 adb 默认端口 5037，自动换用可用端口，避免 adb reverse 失效
function Get-UsableAdbPort {
    $adb = Join-Path $rootDir "platform-tools\adb.exe"
    if (-not (Test-Path -LiteralPath $adb)) {
        $cmd = Get-Command "adb" -ErrorAction SilentlyContinue
        if (-not $cmd) { return 0 }
        $adb = $cmd.Source
    }
    $prev = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        foreach ($p in 5037, 20000, 20001, 20002) {
            & $adb -P $p start-server 2>&1 | Out-Null
            if ($LASTEXITCODE -eq 0) { return $p }
        }
    } catch {
    } finally {
        $ErrorActionPreference = $prev
    }
    return 0
}

$adbPort = Get-UsableAdbPort
if ($adbPort -gt 0 -and $adbPort -ne 5037) {
    $env:ANDROID_ADB_SERVER_PORT = [string]$adbPort
}

# 若 jar 尚未打包则自动打包
$jarPath = Join-Path $srvDir "target\phone-console-pc.jar"
if (-not (Test-Path -LiteralPath $jarPath)) {
    $mvnCmd = Get-Command "mvn" -ErrorAction SilentlyContinue
    if (-not $mvnCmd) {
        Show-LaunchError "未找到 pc-server\target\phone-console-pc.jar，且未检测到 Maven (mvn)。请先运行根目录 工具箱.cmd -> [8] 构建 jar。"
        exit 1
    }
    $prev = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    $mvnOut = & $mvnCmd.Source -q -DskipTests package 2>&1 | Out-String
    $mvnExit = $LASTEXITCODE
    $ErrorActionPreference = $prev
    if ($mvnExit -ne 0 -or -not (Test-Path -LiteralPath $jarPath)) {
        $detail = if ($mvnOut.Trim()) { "`n" + $mvnOut.Trim() } else { "" }
        Show-LaunchError ("自动打包 jar 失败（退出码 $mvnExit），请确认已安装 JDK 21+ 与 Maven。" + $detail)
        exit 1
    }
}

# 解析无黑框运行的 javaw.exe（要求 Java 21+）
$candidates = New-Object System.Collections.Generic.List[string]
$localJavaw = Join-Path $rootDir "deps\jre\bin\javaw.exe"
if (Test-Path -LiteralPath $localJavaw) { $candidates.Add($localJavaw) }
if ($env:JAVA_HOME) {
    $homeJavaw = Join-Path $env:JAVA_HOME "bin\javaw.exe"
    if (Test-Path -LiteralPath $homeJavaw) { $candidates.Add($homeJavaw) }
}
foreach ($cmdName in @("javaw.exe", "java.exe")) {
    foreach ($cmd in @(Get-Command $cmdName -All -ErrorAction SilentlyContinue)) {
        if ($cmd -and $cmd.Source) { $candidates.Add($cmd.Source) }
    }
}

$javaw = $null
foreach ($cand in ($candidates | Select-Object -Unique)) {
    if (Test-Java21 $cand) {
        $javaw = $cand
        break
    }
}
if (-not $javaw) {
    Show-LaunchError "未检测到 Java 21+ 运行时。请先运行 pc-server\run.cmd 或 setup-env.ps1 自动安装 JRE 21。"
    exit 2
}

$quotedJar = '"' + $jarPath.Replace('"', '\"') + '"'
$argList = @(
    "-Xms64m",
    "-Xmx256m",
    "-XX:+UseSerialGC",
    "-XX:MaxMetaspaceSize=128m",
    "-DtrayNotify=true",
    "-jar",
    $quotedJar
)
Start-Process -FilePath $javaw -ArgumentList $argList -WorkingDirectory $srvDir -WindowStyle Hidden | Out-Null

if ($OpenBrowser) {
    for ($i = 0; $i -lt 40; $i++) {
        Start-Sleep -Milliseconds 300
        if (Test-PortListening $httpPort) {
            Start-Process ("http://127.0.0.1:" + $httpPort + "/")
            break
        }
    }
}
