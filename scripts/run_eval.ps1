<#
.SYNOPSIS
    UI 조작 없이 ADB 브로드캐스트로 MyStar Agent 평가 큐를 실행하고 결과 JSON을 수집한다.

.EXAMPLE
    .\scripts\run_eval.ps1 -Tasks "8" -Repeat 1
    .\scripts\run_eval.ps1 -Tasks "1,3,8" -Repeat 3 -Cooldown 5
    .\scripts\run_eval.ps1 -Tasks "all" -Repeat 3
    .\scripts\run_eval.ps1 -Goal "네이버에서 뉴스 열어줘"
    .\scripts\run_eval.ps1 -Goals @("네이버에서 뉴스 열어줘", "내일 서울 날씨 알려줘") -Repeat 2
    .\scripts\run_eval.ps1 -Status
    .\scripts\run_eval.ps1 -Stop
#>
param(
    [string]$Tasks = "",
    [string]$Goal = "",
    [string[]]$Goals = @(),
    [int]$Repeat = 1,
    [int]$Cooldown = 3,
    [ValidateSet("compressed", "raw")]
    [string]$TreeMode = "compressed",
    [ValidateSet("ephemeral", "accumulate")]
    [string]$HistoryMode = "ephemeral",
    [int]$TimeoutSec = 600,
    [switch]$KeepRemote,
    [switch]$Stop,
    [switch]$Status,
    [string]$AttemptName = ""
)

$ErrorActionPreference = "Stop"

chcp 65001 | Out-Null
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$package = "com.mystar.agent"
$receiver = "$package/.EvalCommandReceiver"
$repoRoot = Split-Path -Parent $PSScriptRoot

function Resolve-AdbPath {
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }

    $localProps = Join-Path $repoRoot "local.properties"
    if (Test-Path $localProps) {
        $sdkLine = Get-Content $localProps | Where-Object { $_ -match '^sdk\.dir=' } | Select-Object -First 1
        if ($sdkLine) {
            $sdkDir = ($sdkLine -replace '^sdk\.dir=', '').Trim()
            $sdkDir = $sdkDir -replace '\\\\', '\' -replace '\\:', ':'
            $candidate = Join-Path $sdkDir "platform-tools\adb.exe"
            if (Test-Path $candidate) { return $candidate }
        }
    }

    if ($env:LOCALAPPDATA) {
        $fallback = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
        if (Test-Path $fallback) { return $fallback }
    }

    throw "adb.exe를 찾을 수 없습니다. PATH 또는 local.properties의 sdk.dir을 확인하세요."
}

function Parse-BroadcastData([string]$rawOutput) {
    $m = [regex]::Match($rawOutput, 'data="([^"]*)"')
    if (-not $m.Success) { return $null }
    return $m.Groups[1].Value
}

function Resolve-AttemptDir([string]$resultRoot, [string]$attemptName) {
    if ($attemptName) {
        return (Join-Path $resultRoot $attemptName)
    }
    $maxNum = 0
    if (Test-Path $resultRoot) {
        Get-ChildItem -Path $resultRoot -Directory | ForEach-Object {
            if ($_.Name -match '^attempt_(\d+)$') {
                $n = [int]$Matches[1]
                if ($n -gt $maxNum) { $maxNum = $n }
            }
        }
    }
    return (Join-Path $resultRoot ("attempt_{0:D2}" -f ($maxNum + 1)))
}

$adb = Resolve-AdbPath

# 기기 연결 확인
$devLines = (& $adb devices) | Select-Object -Skip 1 | Where-Object { $_ -match '\tdevice$' }
if (-not $devLines -or $devLines.Count -eq 0) {
    throw "연결된 Android 기기가 없습니다. 'adb devices'를 확인하세요."
}

if ($Stop) {
    $out = (& $adb shell am broadcast -a "$package.EVAL_STOP" -n $receiver 2>&1) -join "`n"
    Write-Host $out
    exit 0
}

if ($Status) {
    $out = (& $adb shell am broadcast -a "$package.EVAL_STATUS" -n $receiver 2>&1) -join "`n"
    $data = Parse-BroadcastData $out
    if ($data) { Write-Host "상태: $data" } else { Write-Host $out }
    exit 0
}

if (-not $Tasks -and -not $Goal -and $Goals.Count -eq 0) {
    throw "-Tasks, -Goal, -Goals 중 하나를 지정하세요. 예: .\scripts\run_eval.ps1 -Tasks `"8`" -Repeat 1"
}

# 사전 상태 점검
$statusOut = (& $adb shell am broadcast -a "$package.EVAL_STATUS" -n $receiver 2>&1) -join "`n"
$statusData = Parse-BroadcastData $statusOut
if (-not $statusData) {
    throw "EvalCommandReceiver 응답이 없습니다. 디버그 빌드(EvalCommandReceiver 포함)가 기기에 설치되어 있는지 확인하세요.`n$statusOut"
}
Write-Host "사전 상태: $statusData"
if ($statusData -match 'connected=false') {
    throw "접근성 서비스(AgentAccessibilityService)가 연결되지 않았습니다. 기기 설정에서 접근성을 켜주세요."
}
if ($statusData -match 'running=true') {
    throw "평가 큐가 이미 실행 중입니다. 중단하려면 .\scripts\run_eval.ps1 -Stop 을 실행하세요."
}

# 화면 유지 (충전/USB 연결 중 꺼짐 방지)
& $adb shell svc power stayon usb 2>$null | Out-Null

# 브로드캐스트 인자 구성
$broadcastArgs = @(
    "shell", "am", "broadcast",
    "-a", "$package.EVAL_START",
    "-n", $receiver,
    "--ei", "repeat", "$Repeat",
    "--ei", "cooldown", "$Cooldown",
    "--es", "tree_mode", $TreeMode,
    "--es", "history_mode", $HistoryMode
)

if ($Goals.Count -gt 0 -or $Goal) {
    $allGoals = @()
    if ($Goal) { $allGoals += $Goal }
    if ($Goals.Count -gt 0) { $allGoals += $Goals }
    $joined = ($allGoals -join "`n")
    $b64 = [Convert]::ToBase64String([System.Text.Encoding]::UTF8.GetBytes($joined))
    $broadcastArgs += @("--es", "goals_b64", $b64)
} else {
    $broadcastArgs += @("--es", "tasks", $Tasks)
}

Write-Host "평가 큐 시작 요청 전송 중..."
$startOut = (& $adb @broadcastArgs 2>&1) -join "`n"
$startData = Parse-BroadcastData $startOut
if (-not $startData) {
    throw "EVAL_START 브로드캐스트 응답 파싱 실패:`n$startOut"
}
if ($startData -match '^error=(.+)$') {
    throw "평가 큐 시작 거부됨: $($Matches[1])"
}

$qm = [regex]::Match($startData, 'queue_id=([^;]+)')
$tm = [regex]::Match($startData, 'total=(\d+)')
if (-not $qm.Success) {
    throw "queue_id를 받지 못했습니다: $startData"
}
$queueId = $qm.Groups[1].Value
$totalRuns = if ($tm.Success) { [int]$tm.Groups[1].Value } else { 0 }
Write-Host "시작됨: queue_id=$queueId (총 ${totalRuns}런, 타임아웃 ${TimeoutSec}초)"

# 완료 대기 (logcat EvalQueue 감시)
$deadline = (Get-Date).AddSeconds($TimeoutSec)
$seenRuns = @{}
$doneLine = $null

while ((Get-Date) -lt $deadline) {
    Start-Sleep -Seconds 2
    $logs = & $adb logcat -d -s EvalQueue:I 2>$null
    foreach ($line in $logs) {
        if ($line -match "EVAL_RUN_DONE queue_id=$([regex]::Escape($queueId))\s+(.*)$") {
            $detail = $Matches[1].Trim()
            if (-not $seenRuns.ContainsKey($detail)) {
                $seenRuns[$detail] = $true
                Write-Host "  [런 완료] $detail"
            }
        }
        if ($line -match "EVAL_QUEUE_DONE queue_id=$([regex]::Escape($queueId))\s+(.*)$") {
            $doneLine = $Matches[1].Trim()
        }
    }
    if ($doneLine) { break }
}

if (-not $doneLine) {
    Write-Warning "타임아웃(${TimeoutSec}초) 초과 — 큐 중단을 요청합니다."
    & $adb shell am broadcast -a "$package.EVAL_STOP" -n $receiver 2>$null | Out-Null
    exit 2
}

Write-Host "큐 종료: $doneLine"

# 이번 queue_id에 해당하는 결과 JSON만 수집
$remoteDir = "files/eval"
$resultRoot = Join-Path $repoRoot "docs\evaluation\result"
$localDir = Resolve-AttemptDir $resultRoot $AttemptName
New-Item -ItemType Directory -Force -Path $localDir | Out-Null

$listOutput = & $adb exec-out run-as $package ls $remoteDir 2>&1
if ($LASTEXITCODE -ne 0) {
    throw "기기 $remoteDir 목록 조회 실패: $listOutput"
}

$remoteFiles = ($listOutput -split "`r?`n") |
    ForEach-Object { $_.Trim() } |
    Where-Object { $_ -and $_ -match '\.json$' }

$pulled = @()
foreach ($f in $remoteFiles) {
    $remotePath = "$remoteDir/$f"
    # 파일 안에 해당 queue_id가 들어있는지 확인
    $matched = & $adb shell run-as $package grep -F -l "`"$queueId`"" $remotePath 2>$null
    if (-not $matched) { continue }

    $tmpPath = Join-Path $localDir $f
    cmd /c "`"$adb`" exec-out run-as $package cat `"$remotePath`" > `"$tmpPath`""
    if ((Test-Path $tmpPath) -and ((Get-Item $tmpPath).Length -gt 0)) {
        $j = Get-Content -Raw -Encoding UTF8 $tmpPath | ConvertFrom-Json
        if ($null -ne $j.task_index -and $null -ne $j.attempt) {
            $scenarioDir = Join-Path $localDir "scenario_$($j.task_index)"
            New-Item -ItemType Directory -Force -Path $scenarioDir | Out-Null
            $destPath = Join-Path $scenarioDir "$($j.task_index)-$($j.attempt).json"
            Move-Item -Force -Path $tmpPath -Destination $destPath
        } else {
            $destPath = $tmpPath
        }
        if (-not $KeepRemote) {
            & $adb shell run-as $package rm $remotePath | Out-Null
        }
        $pulled += $destPath
    } else {
        Write-Warning "pull 실패: $f"
        Remove-Item -ErrorAction SilentlyContinue $tmpPath
    }
}

Write-Host ""
Write-Host "수집 완료: $($pulled.Count)개 파일 -> $localDir"

if ($pulled.Count -gt 0) {
    Write-Host ""
    Write-Host "=== 실행 요약 ($queueId) ==="
    $rows = foreach ($p in ($pulled | Sort-Object)) {
        $j = Get-Content -Raw -Encoding UTF8 $p | ConvertFrom-Json
        [PSCustomObject]@{
            TaskIdx  = $j.task_index
            Attempt  = $j.attempt
            Task     = $j.task
            ElapsedS = $j.elapsed_s
            Rounds   = $j.rounds
            Tokens   = $j.tokens_total
            CostUsd  = $j.cost_usd
            End      = $j.end_reason
            FinalPkg = $j.final_package
        }
    }
    $rows | Sort-Object TaskIdx, Attempt | Format-Table -AutoSize
}
