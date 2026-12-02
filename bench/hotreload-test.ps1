# 热重载验证：推流进行中通过 /api/config 修改分辨率与编码参数，
# 校验服务端是否自动重启编码器并按新参数（1080p / veryfast / -threads 2）出流。
# 用法：powershell -File hotreload-test.ps1
param(
    [string]$Jar = '',
    [string]$ConfigPath = '',
    [int]$WsPort = 18500,
    [int]$HttpPort = 18501,
    [string]$OutDir = ''
)

$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent $PSScriptRoot
if (-not $Jar) { $Jar = Join-Path $repoRoot 'bench\artifacts\p0.jar' }
if (-not $ConfigPath) { $ConfigPath = Join-Path $repoRoot 'bench\artifacts\p0-config.json' }
if (-not $OutDir) { $OutDir = Join-Path $repoRoot 'bench\raw' }
$workDir = Join-Path $repoRoot 'pc-server'

function Resolve-Java21 {
    $cands = New-Object System.Collections.Generic.List[string]
    $local = Join-Path $repoRoot 'deps\jre\bin\java.exe'
    if (Test-Path -LiteralPath $local) { $cands.Add($local) }
    if ($env:JAVA_HOME) {
        $jh = Join-Path $env:JAVA_HOME 'bin\java.exe'
        if (Test-Path -LiteralPath $jh) { $cands.Add($jh) }
    }
    foreach ($cmd in @(Get-Command java -All -ErrorAction SilentlyContinue)) {
        if ($cmd -and $cmd.Source) { $cands.Add($cmd.Source) }
    }
    foreach ($exe in ($cands | Select-Object -Unique)) {
        if ($exe -like '*\javapath\*') { continue }
        $prev = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
        try {
            $out = & $exe -version 2>&1 | Out-String
            if ($out -match 'version "(\d+)(?:\.(\d+))?') {
                $maj = [int]$Matches[1]
                if ($maj -eq 1 -and $Matches[2]) { $maj = [int]$Matches[2] }
                if ($maj -ge 21) { return $exe }
            }
        } catch { } finally { $ErrorActionPreference = $prev }
    }
    throw '未找到 Java 21+ 可执行文件（请检查 deps\jre、JAVA_HOME 或 PATH）'
}

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$probePath = Join-Path $PSScriptRoot 'probe.mjs'
$probeOut = Join-Path $OutDir 'hotreload-probe.json'
$backup = "$ConfigPath.bak"
Copy-Item -LiteralPath $ConfigPath -Destination $backup -Force
if (Test-Path -LiteralPath $probeOut) { Remove-Item -LiteralPath $probeOut -Force }

$tag = 'hotreload-' + (Get-Date -Format 'HHmmss')
$javaExe = Resolve-Java21
$server = $null
$probe = $null

try {
    $argList = @(
        "-Dbench.tag=$tag",
        ('-Dconfig="' + $ConfigPath.Replace('"', '\"') + '"'),
        '-jar',
        ('"' + $Jar.Replace('"', '\"') + '"')
    )
    $server = Start-Process -FilePath $javaExe -ArgumentList $argList `
        -WorkingDirectory $workDir -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $OutDir 'hotreload-server.out') `
        -RedirectStandardError (Join-Path $OutDir 'hotreload-server.err')

    $deadline = (Get-Date).AddSeconds(50)
    $ready = $false
    while ((Get-Date) -lt $deadline) {
        if ($server.HasExited) {
            throw "服务端启动失败，退出码 $($server.ExitCode)，详见 $(Join-Path $OutDir 'hotreload-server.err')"
        }
        $wsReady = Get-NetTCPConnection -LocalPort $WsPort -State Listen -ErrorAction SilentlyContinue
        $httpReady = Get-NetTCPConnection -LocalPort $HttpPort -State Listen -ErrorAction SilentlyContinue
        if ($wsReady -and $httpReady) {
            $ready = $true
            break
        }
        Start-Sleep -Milliseconds 300
    }
    if (-not $ready) {
        throw "服务端 50 秒内未就绪（WsPort=$WsPort, HttpPort=$HttpPort）"
    }

    $probeArgs = @(
        ('"' + $probePath.Replace('"', '\"') + '"'),
        "ws://127.0.0.1:$WsPort",
        '0',
        '34',
        ('"' + $probeOut.Replace('"', '\"') + '"')
    )
    $probe = Start-Process -FilePath 'node' -ArgumentList $probeArgs -PassThru -WindowStyle Hidden
    Start-Sleep -Seconds 10

    $before = (Get-CimInstance Win32_Process -Filter "Name='ffmpeg.exe'" |
            Where-Object { $_.ParentProcessId -eq $server.Id } |
            Select-Object -First 1).CommandLine

    $config = Get-Content -LiteralPath $ConfigPath -Raw -Encoding UTF8 | ConvertFrom-Json
    $config.screen.maxWidth = 1920
    $config.screen.maxHeight = 1080
    $config.screen.scaleFlags = 'bicubic'
    $config.screen.x264Preset = 'veryfast'
    $config.screen.maxBitrateKbps = 6000
    $config.screen.x264Threads = 2
    $body = $config | ConvertTo-Json -Depth 20
    $bodyBytes = [System.Text.Encoding]::UTF8.GetBytes($body)
    $response = Invoke-RestMethod -Uri "http://127.0.0.1:$HttpPort/api/config" -Method Post -Body $bodyBytes -ContentType 'application/json; charset=utf-8'
    Start-Sleep -Seconds 8

    $after = (Get-CimInstance Win32_Process -Filter "Name='ffmpeg.exe'" |
            Where-Object { $_.ParentProcessId -eq $server.Id } |
            Select-Object -First 1).CommandLine

    $probe.WaitForExit(30000) | Out-Null
    $probeData = Get-Content -LiteralPath $probeOut -Raw -Encoding UTF8 | ConvertFrom-Json

    [pscustomobject]@{
        saveOk        = $response.ok
        warnings      = ($response.warnings -join '; ')
        beforeCommand = $before
        afterCommand  = $after
        stats         = $probeData.stats
        states        = $probeData.states
    } | ConvertTo-Json -Depth 8 | Tee-Object -Variable output | Set-Content -LiteralPath (Join-Path $OutDir 'hotreload-result.json') -Encoding UTF8
    $output
}
finally {
    if ($probe -and -not $probe.HasExited) { Stop-Process -Id $probe.Id -Force -ErrorAction SilentlyContinue }
    if ($server) {
        foreach ($p in @(Get-CimInstance Win32_Process -Filter "Name='ffmpeg.exe'" -ErrorAction SilentlyContinue |
                Where-Object { $_.ParentProcessId -eq $server.Id })) {
            Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue
        }
        if (-not $server.HasExited) { Stop-Process -Id $server.Id -Force -ErrorAction SilentlyContinue }
    }
    if (Test-Path -LiteralPath $backup) {
        Move-Item -LiteralPath $backup -Destination $ConfigPath -Force
    }
}
