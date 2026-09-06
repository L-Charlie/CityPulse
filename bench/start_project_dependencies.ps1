[CmdletBinding()]
param(
    [string]$NginxExecutable = 'C:\workspace4vscode\hm\nginx-1.18.0\nginx.exe',
    [switch]$SkipNginx
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$ProjectRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path

function Test-TcpPort {
    param([int]$Port)
    try {
        $client = [Net.Sockets.TcpClient]::new()
        if (-not $client.ConnectAsync('127.0.0.1', $Port).Wait(1000)) { return $false }
        $client.Dispose()
        return $true
    } catch { return $false }
}

function Wait-Port {
    param([int]$Port, [string]$Name, [int]$TimeoutSeconds = 90)
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        if (Test-TcpPort $Port) { return }
        Start-Sleep -Seconds 2
    }
    throw "$Name did not open port $Port within $TimeoutSeconds seconds."
}

function Wait-Docker {
    docker info 2>$null | Out-Null
    if ($LASTEXITCODE -eq 0) { return }
    $desktop = Join-Path $env:ProgramFiles 'Docker\Docker\Docker Desktop.exe'
    if (-not (Test-Path -LiteralPath $desktop)) { throw "Docker Desktop not found: $desktop" }
    Start-Process -FilePath $desktop -WindowStyle Hidden | Out-Null
    $deadline = (Get-Date).AddMinutes(3)
    do {
        Start-Sleep -Seconds 3
        docker info 2>$null | Out-Null
        if ($LASTEXITCODE -eq 0) { return }
    } while ((Get-Date) -lt $deadline)
    throw 'Docker Desktop did not become ready within 3 minutes.'
}

function Get-RedisPassword {
    $lines = Get-Content -LiteralPath (Join-Path $ProjectRoot 'src\main\resources\application.yaml')
    $redisStart = [Array]::IndexOf($lines, '  redis:')
    if ($redisStart -lt 0) { throw 'Cannot find spring.redis in application.yaml.' }
    for ($index = $redisStart + 1; $index -lt $lines.Count; $index++) {
        if ($lines[$index] -match '^\s{2}\S' -and $lines[$index] -notmatch '^\s{4}') { break }
        $match = [regex]::Match($lines[$index], '^\s{4}password:\s*\$\{REDIS_PASSWORD:([^}]+)\}')
        if ($match.Success) { return $match.Groups[1].Value }
    }
    throw 'Cannot read the Redis password default from application.yaml.'
}

function Test-ProjectRedis {
    param([string]$Password)
    $result = & wsl.exe redis-cli -h 127.0.0.1 -p 6379 -a $Password --no-auth-warning PING 2>$null
    return $LASTEXITCODE -eq 0 -and $result -match 'PONG'
}

function Start-ProjectRedis {
    $password = Get-RedisPassword
    if (Test-ProjectRedis $password) { return }
    $processText = ((& wsl.exe sh -c 'pgrep -a redis-server || true') -join "`n").Replace("`0", '')
    foreach ($match in [regex]::Matches($processText, '(?m)^(\d+)\s+.*redis-server.*:6379\s*$')) {
        & wsl.exe -u root kill $match.Groups[1].Value
        if ($LASTEXITCODE -ne 0) { throw "Cannot stop mismatched WSL Redis PID $($match.Groups[1].Value)." }
    }
    & wsl.exe redis-server --bind 0.0.0.0 --port 6379 --daemonize yes
    if ($LASTEXITCODE -ne 0) { throw 'Failed to start WSL Redis.' }
    Start-Sleep -Seconds 1
    & wsl.exe redis-cli CONFIG SET requirepass $password 2>$null | Out-Null
    if ($LASTEXITCODE -ne 0 -or -not (Test-ProjectRedis $password)) {
        throw 'WSL Redis started, but project password authentication failed.'
    }
}

function Start-ContainerByName {
    param([string]$Name)
    $exists = docker inspect $Name 2>$null
    if ($LASTEXITCODE -ne 0) { throw "Required Docker container does not exist: $Name" }
    $running = docker inspect $Name --format '{{.State.Running}}'
    if ($running -ne 'true') {
        docker start $Name | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "Failed to start Docker container: $Name" }
    }
}

Start-ProjectRedis

$mysql = Get-Service -Name 'MySQL80' -ErrorAction SilentlyContinue
if ($null -eq $mysql) { throw 'Windows service MySQL80 was not found.' }
if ($mysql.Status -ne 'Running') { Start-Service -Name 'MySQL80' }
Wait-Port 3306 'MySQL80'

Wait-Docker
Start-ContainerByName 'rmqnameserver'
Wait-Port 9876 'RocketMQ NameServer'
Start-ContainerByName 'rmqbroker'
Wait-Port 10911 'RocketMQ Broker'

if (-not $SkipNginx -and -not (Test-TcpPort 80)) {
    if (-not (Test-Path -LiteralPath $NginxExecutable)) { throw "Nginx executable not found: $NginxExecutable" }
    Start-Process -FilePath $NginxExecutable -WorkingDirectory (Split-Path -Parent $NginxExecutable) -WindowStyle Hidden | Out-Null
    Wait-Port 80 'Nginx'
}

Write-Host 'Dependencies ready: WSL Redis, MySQL80, RocketMQ NameServer/Broker, Nginx.'
