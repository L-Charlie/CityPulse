[CmdletBinding()]
param(
    [ValidateSet('Validate', 'Smoke', 'Full', 'Resume', 'Correctness', 'CorrectnessResume', 'Extend', 'FreshLimit', 'LimitOnly')]
    [string]$Suite = 'Validate',
    [int]$Port = 18081,
    [switch]$SkipBuild,
    [switch]$SkipDockerDesktopStart,
    [string]$ResumeResultRoot,
    [int]$DbUpperMaxRps = 20000,
    [int]$FullUpperMaxRps = 50000,
    [int]$RateLimitRepeats = 3,
    [int]$RateLimitCapacity = 0,
    [double]$RateLimitHighFactor = 6.0,
    [string]$FreshFullRates = '16800,18000,20000,22000,23500'
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$ProjectRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$RunStamp = Get-Date -Format 'yyyyMMdd-HHmmss'
if ($Suite -in @('Resume', 'CorrectnessResume')) {
    if ([string]::IsNullOrWhiteSpace($ResumeResultRoot)) {
        throw 'Resume requires -ResumeResultRoot pointing to an existing autonomous result directory.'
    }
    $ResultRoot = (Resolve-Path -LiteralPath $ResumeResultRoot).Path
    if ((Split-Path -Leaf $ResultRoot) -match '^(\d{8}-\d{6})-autonomous$') {
        $RunStamp = $Matches[1]
    }
} else {
    $ResultRoot = Join-Path $ProjectRoot "docs\benchmark-results\$RunStamp-autonomous"
}
$AppProcess = $null
$WslBaseUrl = $null

function Test-TcpPort {
    param([int]$TargetPort)
    try {
        $client = [Net.Sockets.TcpClient]::new()
        if (-not $client.ConnectAsync('127.0.0.1', $TargetPort).Wait(1000)) { return $false }
        $client.Dispose()
        return $true
    } catch { return $false }
}

function Invoke-Checked {
    param([string]$FilePath, [string[]]$Arguments)
    & $FilePath @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$FilePath failed with exit code $LASTEXITCODE" }
}

function Wait-Docker {
    docker info 2>$null | Out-Null
    if ($LASTEXITCODE -eq 0) { return }
    if ($SkipDockerDesktopStart) { throw 'Docker daemon is unavailable.' }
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

function Start-MatchingContainer {
    param([string]$Pattern)
    $matches = docker ps -a --format '{{.Names}}|{{.Image}}|{{.Status}}' |
        Where-Object { $_ -match $Pattern }
    foreach ($entry in $matches) {
        $parts = $entry -split '\|', 3
        if ($parts[2] -notmatch '^Up ') { Invoke-Checked 'docker' @('start', $parts[0]) }
        return $parts[0]
    }
    return $null
}

function Wait-ServicePort {
    param([int]$TargetPort, [string]$Name, [int]$TimeoutSeconds = 90)
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        if (Test-TcpPort $TargetPort) { return }
        Start-Sleep -Seconds 2
    }
    throw "$Name did not open port $TargetPort within $TimeoutSeconds seconds."
}

function Ensure-Dependencies {
    Wait-Docker
    if (-not (Test-TcpPort 6379)) { [void](Start-MatchingContainer 'redis') }
    if (-not (Test-TcpPort 3306)) { [void](Start-MatchingContainer 'mysql') }
    if (-not (Test-TcpPort 9876)) { [void](Start-MatchingContainer 'namesrv|nameserver') }
    Wait-ServicePort 9876 'RocketMQ NameServer'
    [void](Start-MatchingContainer 'rmqbroker|rocketmq.*broker|broker.*rocketmq')
    Wait-ServicePort 10911 'RocketMQ Broker'
    Wait-ServicePort 6379 'Redis'
    Wait-ServicePort 3306 'MySQL'
}

function Stop-OwnedApplication {
    if ($null -ne $script:AppProcess -and -not $script:AppProcess.HasExited) {
        Stop-Process -Id $script:AppProcess.Id
        $script:AppProcess.WaitForExit(10000) | Out-Null
    }
    $script:AppProcess = $null
}

function Clear-StaleBenchmarkPort {
    $listeners = @(Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue)
    if ($listeners.Count -eq 0) { return }
    $expectedJar = (Resolve-Path (Join-Path $ProjectRoot 'target\cityPulse-0.0.1-SNAPSHOT.jar')).Path
    foreach ($listener in $listeners) {
        $owner = Get-CimInstance Win32_Process -Filter "ProcessId=$($listener.OwningProcess)"
        $isOwnedBenchmark = $null -ne $owner -and
            $owner.Name -eq 'java.exe' -and
            $owner.CommandLine -like "*$expectedJar*" -and
            $owner.CommandLine -like '*--benchmark.admin-enabled=true*'
        if (-not $isOwnedBenchmark) {
            throw "Port $Port is occupied by PID $($listener.OwningProcess), which is not an autonomous benchmark process."
        }
        Stop-Process -Id $listener.OwningProcess
        Wait-Process -Id $listener.OwningProcess -Timeout 10 -ErrorAction SilentlyContinue
        Write-Host "Stopped stale benchmark process PID $($listener.OwningProcess)."
    }
    $releaseDeadline = (Get-Date).AddSeconds(15)
    do {
        if (-not (Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue)) {
            return
        }
        Start-Sleep -Milliseconds 500
    } while ((Get-Date) -lt $releaseDeadline)
    throw "Port $Port is still occupied 15 seconds after stopping the stale benchmark process."
}

function Resolve-WslBaseUrl {
    $routeText = ((& wsl.exe @('ip', 'route', 'show', 'default') 2>&1) -join "`n").Replace("`0", '')
    $resolverText = ((& wsl.exe @('cat', '/etc/resolv.conf') 2>&1) -join "`n").Replace("`0", '')
    $candidates = [Collections.Generic.List[string]]::new()
    $candidates.Add('localhost')
    foreach ($match in [regex]::Matches($routeText, 'default\s+via\s+(\d+(?:\.\d+){3})')) {
        if (-not $candidates.Contains($match.Groups[1].Value)) { $candidates.Add($match.Groups[1].Value) }
    }
    foreach ($match in [regex]::Matches($resolverText, 'nameserver\s+(\d+(?:\.\d+){3})')) {
        if (-not $candidates.Contains($match.Groups[1].Value)) { $candidates.Add($match.Groups[1].Value) }
    }
    foreach ($candidate in $candidates) {
        $baseUrl = "http://${candidate}:$Port"
        & wsl.exe @('curl', '-fsS', '--max-time', '2', "$baseUrl/stats/snapshot") 2>$null | Out-Null
        if ($LASTEXITCODE -eq 0) { return $baseUrl }
    }
    throw "WSL cannot reach the application on Windows port $Port. Candidates: $($candidates -join ', ')"
}

function Start-OwnedApplication {
    param(
        [string]$Label,
        [string[]]$ExtraArguments,
        [int]$ExpectedTokenCount = 0
    )
    Stop-OwnedApplication
    Clear-StaleBenchmarkPort
    $jar = Join-Path $ProjectRoot 'target\cityPulse-0.0.1-SNAPSHOT.jar'
    if (-not (Test-Path -LiteralPath $jar)) { throw "Application jar not found: $jar" }
    $logDir = Join-Path $ResultRoot "app-$Label"
    New-Item -ItemType Directory -Force -Path $logDir | Out-Null
    $arguments = @('-jar', $jar, "--server.port=$Port", '--benchmark.admin-enabled=true') + $ExtraArguments
    $startParams = @{
        FilePath = 'java'; ArgumentList = $arguments; PassThru = $true
        WindowStyle = 'Hidden'
        RedirectStandardOutput = (Join-Path $logDir 'stdout.log')
        RedirectStandardError = (Join-Path $logDir 'stderr.log')
    }
    $script:AppProcess = Start-Process @startParams
    $deadline = (Get-Date).AddMinutes(5)
    do {
        if ($script:AppProcess.HasExited) {
            $stderrTail = Get-Content -LiteralPath (Join-Path $logDir 'stderr.log') -Tail 40 -ErrorAction SilentlyContinue
            $stdoutTail = Get-Content -LiteralPath (Join-Path $logDir 'stdout.log') -Tail 40 -ErrorAction SilentlyContinue
            throw "Application exited during startup.`nSTDERR: $stderrTail`nSTDOUT: $stdoutTail"
        }
        try {
            $snapshot = Invoke-RestMethod -Uri "http://localhost:$Port/stats/snapshot" -TimeoutSec 2
            if ($snapshot.success) {
                if ($ExpectedTokenCount -gt 0) {
                    $readiness = Invoke-RestMethod -Uri "http://localhost:$Port/stats/seckill-runs/readiness" -TimeoutSec 2
                    if (-not $readiness.data.ready -or $readiness.data.tokenCount -lt $ExpectedTokenCount) {
                        Start-Sleep -Seconds 2
                        continue
                    }
                }
                $snapshot | ConvertTo-Json -Depth 8 |
                    Set-Content -LiteralPath (Join-Path $logDir 'startup-snapshot.json') -Encoding UTF8
                $script:WslBaseUrl = Resolve-WslBaseUrl
                Write-Host "WSL benchmark endpoint: $script:WslBaseUrl"
                return
            }
        } catch { Start-Sleep -Seconds 2 }
    } while ((Get-Date) -lt $deadline)
    throw "Application did not become ready on port $Port within 5 minutes."
}

function Invoke-Wsl {
    param([string]$Command)
    Invoke-Checked 'wsl.exe' @('bash', '-lc', "cd /mnt/c/workspace4idea/hm-dianping && $Command")
}

function Invoke-ShopAdaptive {
    param([string]$Label, [int]$StartRps, [int]$MaxRps,
          [string]$Duration = '60s', [int]$Repeats = 3)
    $output = "docs/benchmark-results/$RunStamp-autonomous/shop-$Label"
    $command = "python3 bench/adaptive_capacity.py --label $Label --workload hotset " +
        "--start-rps $StartRps --max-rps $MaxRps --repeats $Repeats " +
        "--duration $Duration --warmup-duration 15s --base-url $WslBaseUrl " +
        "--output-dir $output"
    Invoke-Wsl $command
}

function Invoke-ShopFixed {
    param(
        [string]$Label, [string]$Workload, [int]$Rate,
        [string]$Duration = '30s', [int]$Repeats = 3,
        [string]$CachePrep = 'hot'
    )
    $output = "docs/benchmark-results/$RunStamp-autonomous/$Label"
    $command = "LABEL=$Label WORKLOAD=$Workload RATES=$Rate REPEATS=$Repeats " +
        "DURATION=$Duration WARMUP_DURATION=10s WARMUP_RATE=target CACHE_PREP=$CachePrep " +
        "OUTPUT_DIR=$output BASE_URL=$WslBaseUrl bash bench/run_capacity_matrix.sh"
    Invoke-Wsl $command
}

function Invoke-FreshFullBoundary {
    param([int[]]$Rates, [int]$Repeats = 3)
    if ($Rates.Count -lt 2) { throw 'Fresh full-cache boundary requires at least two rates.' }
    if ($Repeats -lt 3) { throw 'Fresh full-cache boundary requires at least three repeats.' }

    $output = "docs/benchmark-results/$RunStamp-autonomous/shop-full-fresh-boundary"
    foreach ($rate in ($Rates | Sort-Object -Unique)) {
        for ($repeat = 1; $repeat -le $Repeats; $repeat++) {
            Start-OwnedApplication "full-fresh-$rate-$repeat" @(
                '--benchmark.seckill.seed-enabled=false', '--rate-limit.enabled=false',
                '--cache.layers.bloom=true', '--cache.layers.caffeine=true',
                '--cache.layers.redis=true', '--benchmark.redis.share-native-connection=true'
            )
            $command = "LABEL=full-fresh-boundary WORKLOAD=hotset RATES=$rate REPEATS=$Repeats " +
                "RUN_SEQUENCE=${rate}:$repeat SCRIPT=bench/k6_shop_ramp_steady.js " +
                "RAMP_SECONDS=20 PRE_ALLOCATED_VUS=2000 MAX_VUS=10000 " +
                "DURATION=60s WARMUP_DURATION=30s WARMUP_RATE=1000 " +
                "CACHE_PREP=hot OUTPUT_DIR=$output BASE_URL=$WslBaseUrl bash bench/run_capacity_matrix.sh"
            Invoke-Wsl $command
            Stop-OwnedApplication
            Start-Sleep -Seconds 5
        }
    }

    $capacityPath = Join-Path $ResultRoot 'shop-full-fresh-boundary\capacity-summary.csv'
    $rows = @(Import-Csv -LiteralPath $capacityPath | Sort-Object { [int]$_.target_rps })
    $lastPassing = $null
    $firstFailing = $null
    $passedAfterFailure = $false
    foreach ($row in $rows) {
        $passed = $row.slo_pass -eq 'True'
        if ($null -eq $firstFailing -and $passed) {
            $lastPassing = [int]$row.target_rps
        } elseif ($null -eq $firstFailing) {
            $firstFailing = [int]$row.target_rps
        } elseif ($passed) {
            $passedAfterFailure = $true
        }
    }
    $decision = [ordered]@{
        label = 'full-fresh-boundary'
        workload = 'hotset'
        method = 'fresh-java-process-per-repeat-ramped-steady-window'
        lastPassingTargetRps = if ($passedAfterFailure) { $null } else { $lastPassing }
        firstFailingTargetRps = if ($passedAfterFailure) { $null } else { $firstFailing }
        bounded = (-not $passedAfterFailure -and $null -ne $lastPassing -and $null -ne $firstFailing)
        nonMonotonic = $passedAfterFailure
        tested = $rows
    }
    $decision | ConvertTo-Json -Depth 8 |
        Set-Content -LiteralPath (Join-Path $ResultRoot 'shop-full-fresh-boundary\fresh-decision.json') -Encoding UTF8
}

function Invoke-SeckillFinite {
    param([int]$Stock, [int]$Iterations)
    $output = "docs/benchmark-results/$RunStamp-autonomous/seckill-finite"
    $vus = [Math]::Min(100, $Iterations)
    $command = "MODE=finite STOCK=$Stock ITERATIONS=$Iterations VUS=$vus " +
        "TOKEN_FILE=tokens.txt RUN_ID=finite-$RunStamp OUTPUT_DIR=$output " +
        "BASE_URL=$WslBaseUrl bash bench/run_seckill_case.sh"
    Invoke-Wsl $command
}

function Invoke-SeckillAdaptive {
    param([int]$StartRps, [int]$MaxRps, [int]$DurationSeconds, [int]$Repeats)
    $output = "docs/benchmark-results/$RunStamp-autonomous/seckill-capacity"
    $command = "python3 bench/adaptive_seckill.py --start-rps $StartRps " +
        "--max-rps $MaxRps --duration-seconds $DurationSeconds --repeats $Repeats " +
        "--base-url $WslBaseUrl --token-file tokens.txt --output-dir $output"
    Invoke-Wsl $command
}

function Invoke-SeckillCorrectnessMatrix {
    $output = "docs/benchmark-results/$RunStamp-autonomous/seckill-correctness-matrix"
    $command = "python3 bench/run_seckill_correctness_matrix.py " +
        "--base-url $WslBaseUrl --token-file tokens.txt --output-dir $output " +
        "--run-prefix correctness-$RunStamp"
    Invoke-Wsl $command
}

function Invoke-OverloadCase {
    param(
        [int]$Capacity,
        [int]$Repeat,
        [int]$TotalRepeats,
        [bool]$LimiterEnabled,
        [double]$HighFactor
    )
    $base = "docs/benchmark-results/$RunStamp-autonomous/rate-limit"
    $variant = if ($LimiterEnabled) { 'rate-limit' } else { 'no-limit' }
    $output = if ($TotalRepeats -eq 1) {
        "$base/$variant"
    } else {
        "$base/run-$Repeat/$variant"
    }
    $limit = [Math]::Max(1, [Math]::Floor($Capacity * 0.9))
    $arguments = @(
        '--benchmark.seckill.seed-enabled=false', '--cache.layers.bloom=true',
        '--cache.layers.caffeine=true', '--cache.layers.redis=true',
        '--benchmark.redis.share-native-connection=true',
        "--rate-limit.enabled=$($LimiterEnabled.ToString().ToLowerInvariant())"
    )
    if ($LimiterEnabled) {
        $arguments += "--rate-limit.permits-per-second=$limit"
    }
    Start-OwnedApplication "full-$variant-$Repeat" $arguments
    Invoke-Wsl "PRE_ALLOCATED_VUS=2000 MAX_VUS=10000 HIGH_OVERLOAD_FACTOR=$HighFactor BASELINE_CAPACITY=$Capacity LABEL=$variant OUTPUT_DIR=$output BASE_URL=$WslBaseUrl bash bench/run_overload_case.sh"
}

function Invoke-OverloadPair {
    param([int]$Capacity, [int]$Repeats = 1, [double]$HighFactor = 6.0)
    if ($Repeats -le 0) { throw 'Overload repeats must be greater than zero.' }
    for ($repeat = 1; $repeat -le $Repeats; $repeat++) {
        $variants = if ($repeat % 2 -eq 1) { @($false, $true) } else { @($true, $false) }
        foreach ($enabled in $variants) {
            Invoke-OverloadCase -Capacity $Capacity -Repeat $repeat `
                -TotalRepeats $Repeats -LimiterEnabled $enabled -HighFactor $HighFactor
        }
    }
}

New-Item -ItemType Directory -Force -Path $ResultRoot | Out-Null

if ($Suite -eq 'Validate') {
    Invoke-Checked 'mvn' @('test')
    Invoke-Wsl 'bash -n bench/run_capacity_matrix.sh'
    Invoke-Wsl 'bash -n bench/run_seckill_case.sh'
    Invoke-Wsl 'bash -n bench/run_overload_case.sh'
    Invoke-Wsl 'tools/k6/k6 inspect -e VOUCHER_ID=1 -e TOKEN_FILE=/mnt/c/workspace4idea/hm-dianping/tokens.txt bench/k6_seckill.js >/dev/null'
    Write-Host 'Validation completed; no services or application processes were started.'
    exit 0
}

try {
    & (Join-Path $PSScriptRoot 'start_project_dependencies.ps1')
    Ensure-Dependencies
    if (-not $SkipBuild) {
        Invoke-Checked 'mvn' @('test')
        Invoke-Checked 'mvn' @('package', '-DskipTests')
    }

    if ($Suite -eq 'Smoke') {
        Start-OwnedApplication -Label 'smoke-full' -ExpectedTokenCount 200 -ExtraArguments @(
            '--benchmark.seckill.seed-enabled=true', '--benchmark.seckill.user-target=200',
            '--cache.layers.bloom=true', '--cache.layers.caffeine=true',
            '--cache.layers.redis=true', '--rate-limit.enabled=false'
        )
        Invoke-SeckillFinite -Stock 50 -Iterations 80
        Invoke-ShopAdaptive -Label 'smoke-full' -StartRps 50 -MaxRps 50 -Duration '5s' -Repeats 1
    } elseif ($Suite -in @('Correctness', 'CorrectnessResume')) {
        Start-OwnedApplication -Label 'seckill-correctness' -ExpectedTokenCount 100000 -ExtraArguments @(
            '--benchmark.seckill.seed-enabled=true', '--benchmark.seckill.user-target=100000',
            '--cache.layers.bloom=true', '--cache.layers.caffeine=true',
            '--cache.layers.redis=true', '--rate-limit.enabled=false'
        )
        Invoke-SeckillCorrectnessMatrix
    } elseif ($Suite -eq 'LimitOnly') {
        if ($RateLimitCapacity -le 0) {
            throw 'LimitOnly requires a positive -RateLimitCapacity from a validated capacity boundary.'
        }
        Invoke-OverloadPair -Capacity $RateLimitCapacity -Repeats $RateLimitRepeats `
            -HighFactor $RateLimitHighFactor
    } elseif ($Suite -eq 'FreshLimit') {
        $freshRates = @($FreshFullRates -split ',' | ForEach-Object {
            $parsed = 0
            if (-not [int]::TryParse($_.Trim(), [ref]$parsed) -or $parsed -le 0) {
                throw "Invalid FreshFullRates item: $_"
            }
            $parsed
        })
        Invoke-FreshFullBoundary -Rates $freshRates -Repeats 3
        $freshDecisionPath = Join-Path $ResultRoot 'shop-full-fresh-boundary\fresh-decision.json'
        $freshDecision = Get-Content -LiteralPath $freshDecisionPath -Raw | ConvertFrom-Json
        if ($null -eq $freshDecision.lastPassingTargetRps) {
            throw 'Fresh full-cache boundary has no monotonic passing target; rate-limit A/B cannot be anchored.'
        }
        Invoke-OverloadPair -Capacity ([int]$freshDecision.lastPassingTargetRps) `
            -Repeats $RateLimitRepeats -HighFactor $RateLimitHighFactor
    } elseif ($Suite -eq 'Extend') {
        if ($DbUpperMaxRps -lt 6500) { throw 'DbUpperMaxRps must be at least 6500.' }
        if ($FullUpperMaxRps -lt 12000) { throw 'FullUpperMaxRps must be at least 12000.' }

        Start-OwnedApplication 'db-upper' @(
            '--benchmark.seckill.seed-enabled=false', '--rate-limit.enabled=false',
            '--cache.layers.bloom=false', '--cache.layers.caffeine=false',
            '--cache.layers.redis=false', '--benchmark.redis.share-native-connection=true'
        )
        Invoke-ShopAdaptive -Label 'db-upper' -StartRps 6500 -MaxRps $DbUpperMaxRps

        Start-OwnedApplication 'full-upper' @(
            '--benchmark.seckill.seed-enabled=false', '--rate-limit.enabled=false',
            '--cache.layers.bloom=true', '--cache.layers.caffeine=true',
            '--cache.layers.redis=true', '--benchmark.redis.share-native-connection=true'
        )
        Invoke-ShopAdaptive -Label 'full-upper' -StartRps 12000 -MaxRps $FullUpperMaxRps

        $upperDecisionPath = Join-Path $ResultRoot 'shop-full-upper\adaptive-decision.json'
        $upperDecision = Get-Content -LiteralPath $upperDecisionPath -Raw | ConvertFrom-Json
        if ($null -eq $upperDecision.lastPassingTargetRps) {
            throw 'Full-cache upper scan has no passing target; rate-limit A/B cannot be anchored.'
        }
        Invoke-OverloadPair -Capacity ([int]$upperDecision.lastPassingTargetRps) `
            -Repeats $RateLimitRepeats -HighFactor $RateLimitHighFactor
    } else {
        if ($Suite -eq 'Full') {
        $shopModes = @(
            @{ Label='db'; Start=1500; Max=5000; Args=@('--cache.layers.bloom=false','--cache.layers.caffeine=false','--cache.layers.redis=false','--benchmark.redis.share-native-connection=true') },
            @{ Label='redis-shared'; Start=700; Max=3500; Args=@('--cache.layers.bloom=false','--cache.layers.caffeine=false','--cache.layers.redis=true','--benchmark.redis.share-native-connection=true') },
            @{ Label='redis-pool'; Start=1200; Max=5000; Args=@('--cache.layers.bloom=false','--cache.layers.caffeine=false','--cache.layers.redis=true','--benchmark.redis.share-native-connection=false') },
            @{ Label='full'; Start=2500; Max=9000; Args=@('--cache.layers.bloom=true','--cache.layers.caffeine=true','--cache.layers.redis=true','--benchmark.redis.share-native-connection=true') }
        )
        foreach ($mode in $shopModes) {
            $arguments = @('--benchmark.seckill.seed-enabled=false','--rate-limit.enabled=false') + $mode.Args
            Start-OwnedApplication $mode.Label $arguments
            Invoke-ShopAdaptive -Label $mode.Label -StartRps $mode.Start -MaxRps $mode.Max
            Invoke-ShopFixed -Label "common-$($mode.Label)" -Workload hotset -Rate 1000
            if ($mode.Label -eq 'full') {
                Invoke-ShopFixed -Label 'protection-penetration' -Workload nonexist50 -Rate 1000
                Invoke-ShopFixed -Label 'protection-hotspot-cold' -Workload hotspot -Rate 500 -Duration '15s' -CachePrep cold
                Invoke-ShopFixed -Label 'protection-logical-expiry' -Workload hotspot -Rate 500 -Duration '15s' -CachePrep logical-expired
            }
        }
        }

        $decisionPath = Join-Path $ResultRoot 'shop-full\adaptive-decision.json'
        if (-not (Test-Path -LiteralPath $decisionPath)) {
            throw "Full-cache decision is missing; cannot continue remaining experiments: $decisionPath"
        }
        $decision = Get-Content -LiteralPath $decisionPath -Raw | ConvertFrom-Json
        if ($null -eq $decision.lastPassingTargetRps) {
            throw 'Full-cache capacity has no passing target; rate-limit A/B cannot be anchored.'
        }
        Invoke-OverloadPair -Capacity ([int]$decision.lastPassingTargetRps)

        Start-OwnedApplication -Label 'seckill' -ExpectedTokenCount 100000 -ExtraArguments @(
            '--benchmark.seckill.seed-enabled=true', '--benchmark.seckill.user-target=100000',
            '--cache.layers.bloom=true', '--cache.layers.caffeine=true',
            '--cache.layers.redis=true', '--rate-limit.enabled=false'
        )
        Invoke-SeckillFinite -Stock 1000 -Iterations 1500
        Invoke-SeckillAdaptive -StartRps 100 -MaxRps 5000 -DurationSeconds 10 -Repeats 3
    }
    Write-Host "Benchmark completed: $ResultRoot"
} finally {
    Stop-OwnedApplication
    Clear-StaleBenchmarkPort
}
