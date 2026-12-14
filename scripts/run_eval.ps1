<#
.SYNOPSIS
    UI 조작 없이 ADB 브로드캐스트로 MyStar Agent 평가 큐를 실행하고 결과 JSON을 수집한다.

.EXAMPLE
    .\scripts\run_eval.ps1 -Tasks "8" -Repeat 1
    .\scripts\run_eval.ps1 -Serial "emulator-5554" -Snapshot "eval_base" -Tasks "all" -Repeat 1
    .\scripts\run_eval.ps1 -Serial "emulator-5554" -Snapshot "eval_base" -Tasks "1,3,8" -Repeat 3
    .\scripts\run_eval.ps1 -Goal "네이버에서 뉴스 열어줘"
    .\scripts\run_eval.ps1 -Serial "emulator-5554" -Status
    .\scripts\run_eval.ps1 -Serial "emulator-5554" -Stop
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
    [string]$AttemptName = "",
    [string]$Serial = "",
    [string]$Snapshot = ""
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

function Resolve-TargetSerial([string]$adbPath, [string]$requestedSerial) {
    $devLines = (& $adbPath devices) | Select-Object -Skip 1 | Where-Object { $_ -match '\tdevice$' }
    $serials = @($devLines | ForEach-Object { ($_ -split "`t")[0].Trim() } | Where-Object { $_ })
    if ($serials.Count -eq 0) {
        throw "연결된 Android 기기가 없습니다. 'adb devices'를 확인하세요."
    }
    if ($requestedSerial) {
        if ($serials -notcontains $requestedSerial) {
            throw "지정한 기기($requestedSerial)를 찾을 수 없습니다. 연결된 기기: $($serials -join ', ')"
        }
        return $requestedSerial
    }
    if ($serials.Count -gt 1) {
        throw "기기가 $($serials.Count)대 연결되어 있습니다 ($($serials -join ', ')). -Serial 옵션으로 대상 기기를 지정하세요."
    }
    return $serials[0]
}

function Wait-EvalReady([string]$adbPath, [string]$targetSerial, [int]$maxWaitSec = 30) {
    $deadline = (Get-Date).AddSeconds($maxWaitSec)
    $lastOut = ""
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        while ((Get-Date) -lt $deadline) {
            $statusOut = (& $adbPath -s $targetSerial shell am broadcast -a "$package.EVAL_STATUS" -n $receiver 2>&1 | ForEach-Object { "$_" }) -join "`n"
            $statusData = Parse-BroadcastData $statusOut
            if ($statusData -and ($statusData -match 'connected=true') -and ($statusData -match 'running=false')) {
                return $statusData
            }
            $lastOut = if ($statusData) { $statusData } else { $statusOut }
            Start-Sleep -Seconds 1
        }
    } finally {
        $ErrorActionPreference = $prevEap
    }
    throw "기기 준비 대기 초과(${maxWaitSec}초). 마지막 상태: $lastOut"
}

function Collect-AdbPostState {
    param(
        [string]$AdbPath,
        [string]$TargetSerial,
        [int]$TaskIndex
    )

    $adbTaskIds = @(1, 6, 7, 8)
    if ($adbTaskIds -notcontains $TaskIndex) {
        return $null
    }

    $state = [ordered]@{
        task_index  = $TaskIndex
        captured_at = (Get-Date).ToString("yyyy-MM-ddTHH:mm:sszzz")
    }

    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        switch ($TaskIndex) {
            1 {
                $volOut = (& $AdbPath -s $TargetSerial shell cmd media_session volume --stream 0 --get 2>&1 | ForEach-Object { "$_" }) -join "`n"
                $state["voice_volume_raw"] = $volOut.Trim()
                $audioOut = (& $AdbPath -s $TargetSerial shell dumpsys audio 2>&1 | Select-String -Pattern "STREAM_VOICE_CALL" -Context 0,8 | Select-Object -First 1 | Out-String)
                $state["dumpsys_audio_voice_call"] = $audioOut.Trim()
            }
            6 {
                $devDate = (& $AdbPath -s $TargetSerial shell date "+%Y-%m-%dT%H:%M:%S%z" 2>&1 | ForEach-Object { "$_" }) -join "`n"
                $state["device_time"] = $devDate.Trim()
                $alarmLines = @(& $AdbPath -s $TargetSerial shell dumpsys alarm 2>&1 | ForEach-Object { "$_" })
                $nextAlarmSlice = @()
                $idx = -1
                for ($i = 0; $i -lt $alarmLines.Count; $i++) {
                    if ($alarmLines[$i] -match "Next alarm clock information") {
                        $idx = $i
                        break
                    }
                }
                if ($idx -ge 0) {
                    $endIdx = [Math]::Min($alarmLines.Count - 1, $idx + 15)
                    $nextAlarmSlice = $alarmLines[$idx..$endIdx]
                }
                $deskclockLines = @($alarmLines | Where-Object { $_ -match "deskclock|AlarmClock|alarm_clock" } | Select-Object -First 20)
                $state["next_alarm_raw"] = ($nextAlarmSlice -join "`n").Trim()
                $state["deskclock_alarms_raw"] = ($deskclockLines -join "`n").Trim()
            }
            7 {
                $fontScale = (& $AdbPath -s $TargetSerial shell settings get system font_scale 2>&1 | ForEach-Object { "$_" }) -join "`n"
                $state["font_scale_raw"] = $fontScale.Trim()
            }
            8 {
                $contactsOut = (& $AdbPath -s $TargetSerial shell content query --uri content://com.android.contacts/data/phones --projection display_name:data1 2>&1 | ForEach-Object { "$_" }) -join "`n"
                $state["contacts_phones_raw"] = $contactsOut.Trim()
            }
        }
    } catch {
        $state["error"] = $_.Exception.Message
    } finally {
        $ErrorActionPreference = $prevEap
    }

    return $state
}

function Invoke-EvalQueueAndPull {
    param(
        [string]$AdbPath,
        [string]$TargetSerial,
        [string[]]$BroadcastExtraArgs,
        [int]$WaitTimeoutSec,
        [string]$LocalDir,
        [int]$OverrideAttempt = 0,
        [switch]$KeepRemoteFiles
    )

    & $AdbPath -s $TargetSerial shell svc power stayon usb 2>$null | Out-Null

    $broadcastArgs = @(
        "-s", $TargetSerial,
        "shell", "am", "broadcast",
        "-a", "$package.EVAL_START",
        "-n", $receiver
    ) + $BroadcastExtraArgs

    Write-Host "평가 큐 시작 요청 전송 중..."
    $startOut = (& $AdbPath @broadcastArgs 2>&1) -join "`n"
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
    Write-Host "시작됨: queue_id=$queueId (총 ${totalRuns}런, 타임아웃 ${WaitTimeoutSec}초)"

    $deadline = (Get-Date).AddSeconds($WaitTimeoutSec)
    $seenRuns = @{}
    $doneLine = $null

    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Seconds 2
        $logs = & $AdbPath -s $TargetSerial logcat -d -s EvalQueue:I 2>$null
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
        Write-Warning "타임아웃(${WaitTimeoutSec}초) 초과 — 큐 중단을 요청합니다."
        & $AdbPath -s $TargetSerial shell am broadcast -a "$package.EVAL_STOP" -n $receiver 2>$null | Out-Null
        return @()
    }

    Write-Host "큐 종료: $doneLine"

    $remoteDir = "files/eval"
    $listOutput = & $AdbPath -s $TargetSerial exec-out run-as $package ls -1 $remoteDir 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw "기기 $remoteDir 목록 조회 실패: $listOutput"
    }

    $remoteFiles = @(($listOutput -split "`r?`n") |
        ForEach-Object { $_.Trim() } |
        Where-Object { $_ -and $_ -match '\.json$' })

    $pulled = @()
    foreach ($f in $remoteFiles) {
        $remotePath = "$remoteDir/$f"
        $matched = & $AdbPath -s $TargetSerial shell run-as $package grep -F -l "`"$queueId`"" $remotePath 2>$null
        if (-not $matched) { continue }

        $tmpPath = Join-Path $LocalDir $f
        cmd /c "`"$AdbPath`" -s $TargetSerial exec-out run-as $package cat `"$remotePath`" > `"$tmpPath`""
        if ((Test-Path $tmpPath) -and ((Get-Item $tmpPath).Length -gt 0)) {
            $j = Get-Content -Raw -Encoding UTF8 $tmpPath | ConvertFrom-Json
            $attemptNo = if ($OverrideAttempt -gt 0) { $OverrideAttempt } else { $j.attempt }
            if ($null -ne $j.task_index -and $null -ne $attemptNo) {
                $scenarioDir = Join-Path $LocalDir "scenario_$($j.task_index)"
                New-Item -ItemType Directory -Force -Path $scenarioDir | Out-Null
                $destPath = Join-Path $scenarioDir "$($j.task_index)-$attemptNo.json"
                Move-Item -Force -Path $tmpPath -Destination $destPath
            } else {
                $destPath = $tmpPath
            }
            if ($totalRuns -le 1 -and $null -ne $j.task_index) {
                $adbState = Collect-AdbPostState -AdbPath $AdbPath -TargetSerial $TargetSerial -TaskIndex ([int]$j.task_index)
                if ($null -ne $adbState) {
                    $j | Add-Member -NotePropertyName "adb_state" -NotePropertyValue $adbState -Force
                    $updatedJson = $j | ConvertTo-Json -Depth 20
                    [System.IO.File]::WriteAllText($destPath, $updatedJson, (New-Object System.Text.UTF8Encoding $false))
                    Write-Host "  [ADB 후상태 수집 완료] task=$($j.task_index)"
                }
            }
            if (-not $KeepRemoteFiles) {
                & $AdbPath -s $TargetSerial shell run-as $package rm $remotePath | Out-Null
            }
            $pulled += $destPath
        } else {
            Write-Warning "pull 실패: $f"
            Remove-Item -ErrorAction SilentlyContinue $tmpPath
        }
    }

    if ($pulled.Count -eq 0) {
        Write-Warning "수집된 JSON이 없습니다 (queue_id=$queueId, 원격 json=$($remoteFiles.Count)개)."
    }

    return $pulled
}

$adb = Resolve-AdbPath
$targetSerial = Resolve-TargetSerial $adb $Serial
Write-Host "대상 기기: $targetSerial"

if ($Stop) {
    $out = (& $adb -s $targetSerial shell am broadcast -a "$package.EVAL_STOP" -n $receiver 2>&1) -join "`n"
    Write-Host $out
    exit 0
}

if ($Status) {
    $out = (& $adb -s $targetSerial shell am broadcast -a "$package.EVAL_STATUS" -n $receiver 2>&1) -join "`n"
    $data = Parse-BroadcastData $out
    if ($data) { Write-Host "상태: $data" } else { Write-Host $out }
    exit 0
}

if (-not $Tasks -and -not $Goal -and $Goals.Count -eq 0) {
    throw "-Tasks, -Goal, -Goals 중 하나를 지정하세요. 예: .\scripts\run_eval.ps1 -Tasks `"8`" -Repeat 1"
}

$resultRoot = Join-Path $repoRoot "docs\evaluation\result"
$localDir = Resolve-AttemptDir $resultRoot $AttemptName
New-Item -ItemType Directory -Force -Path $localDir | Out-Null

$allPulled = @()

if ($Snapshot) {
    # 스냅샷 모드: 매 (태스크, 반복) 실행 전 스냅샷 복원 -> 1건 실행 -> 결과 pull
    $runUnits = @()
    if ($Goals.Count -gt 0 -or $Goal) {
        $allGoals = @()
        if ($Goal) { $allGoals += $Goal }
        if ($Goals.Count -gt 0) { $allGoals += $Goals }
        for ($i = 0; $i -lt $allGoals.Count; $i++) {
            for ($att = 1; $att -le $Repeat; $att++) {
                $runUnits += [PSCustomObject]@{ Kind = "goal"; Value = $allGoals[$i]; Label = "g$($i+1) a$att"; Attempt = $att }
            }
        }
    } else {
        $taskIds = @()
        if ($Tasks.Trim().ToLower() -eq "all") {
            $dbPath = Join-Path $repoRoot "docs\evaluation\scenario_database.md"
            if (-not (Test-Path $dbPath)) {
                throw "scenario_database.md를 찾을 수 없습니다: $dbPath"
            }
            $lines = Get-Content -Encoding UTF8 $dbPath | Where-Object { $_.Trim().Length -gt 0 }
            $taskIds = 1..$lines.Count
        } else {
            $taskIds = $Tasks -split "," | ForEach-Object { $_.Trim() } | Where-Object { $_ }
        }
        foreach ($tid in $taskIds) {
            for ($att = 1; $att -le $Repeat; $att++) {
                $runUnits += [PSCustomObject]@{ Kind = "task"; Value = "$tid"; Label = "t$tid a$att"; Attempt = $att }
            }
        }
    }

    Write-Host "스냅샷 모드 활성화: '$Snapshot' (총 $($runUnits.Count)런, 매 런 전 복원)"
    $idx = 0
    foreach ($unit in $runUnits) {
        $idx++
        Write-Host ""
        Write-Host "[$idx/$($runUnits.Count)] $($unit.Label) — 스냅샷 '$Snapshot' 복원 중..."
        $readyState = $null
        for ($restoreTry = 1; $restoreTry -le 2; $restoreTry++) {
            $prevEap = $ErrorActionPreference
            $ErrorActionPreference = "Continue"
            try {
                $snapOut = (& $adb -s $targetSerial emu avd snapshot load $Snapshot 2>&1 | ForEach-Object { "$_" }) -join "`n"
            } finally {
                $ErrorActionPreference = $prevEap
            }
            if ($LASTEXITCODE -ne 0 -or $snapOut -match '^KO:') {
                throw "스냅샷 복원 실패 ($Snapshot): $snapOut"
            }
            Start-Sleep -Seconds 3
            try {
                $readyState = Wait-EvalReady $adb $targetSerial 30
                break
            } catch {
                if ($restoreTry -ge 2) { throw }
                Write-Host "기기 준비 실패($($_.Exception.Message)) — 스냅샷 재복원 시도..."
            }
        }
        Write-Host "복원 완료 ($readyState)"

        $extraArgs = @(
            "--ei", "repeat", "1",
            "--ei", "cooldown", "0",
            "--ez", "skip_reset", "true",
            "--es", "tree_mode", $TreeMode,
            "--es", "history_mode", $HistoryMode
        )
        if ($unit.Kind -eq "goal") {
            $b64 = [Convert]::ToBase64String([System.Text.Encoding]::UTF8.GetBytes($unit.Value))
            $extraArgs += @("--es", "goals_b64", $b64)
        } else {
            $extraArgs += @("--es", "tasks", $unit.Value)
        }

        $pulled = Invoke-EvalQueueAndPull `
            -AdbPath $adb `
            -TargetSerial $targetSerial `
            -BroadcastExtraArgs $extraArgs `
            -WaitTimeoutSec $TimeoutSec `
            -LocalDir $localDir `
            -OverrideAttempt $unit.Attempt `
            -KeepRemoteFiles:$KeepRemote
        $allPulled += $pulled
    }
} else {
    # 기존 단일 큐 모드
    $statusOut = (& $adb -s $targetSerial shell am broadcast -a "$package.EVAL_STATUS" -n $receiver 2>&1) -join "`n"
    $statusData = Parse-BroadcastData $statusOut
    if (-not $statusData) {
        throw "EvalCommandReceiver 응답이 없습니다. 디버그 빌드(EvalCommandReceiver 포함)가 기기에 설치되어 있는지 확인하세요.`n$statusOut"
    }
    Write-Host "사전 상태: $statusData"
    if ($statusData -match 'connected=false') {
        throw "접근성 서비스(AgentAccessibilityService)가 연결되지 않았습니다. 기기 설정에서 접근성을 켜주세요."
    }
    if ($statusData -match 'running=true') {
        throw "평가 큐가 이미 실행 중입니다. 중단하려면 .\scripts\run_eval.ps1 -Serial $targetSerial -Stop 을 실행하세요."
    }

    $extraArgs = @(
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
        $extraArgs += @("--es", "goals_b64", $b64)
    } else {
        $extraArgs += @("--es", "tasks", $Tasks)
    }

    $allPulled = Invoke-EvalQueueAndPull `
        -AdbPath $adb `
        -TargetSerial $targetSerial `
        -BroadcastExtraArgs $extraArgs `
        -WaitTimeoutSec $TimeoutSec `
        -LocalDir $localDir `
        -KeepRemoteFiles:$KeepRemote
}

Write-Host ""
Write-Host "수집 완료: $($allPulled.Count)개 파일 -> $localDir"

if ($allPulled.Count -gt 0) {
    Write-Host ""
    Write-Host "=== 실행 요약 ==="
    $rows = foreach ($p in ($allPulled | Sort-Object)) {
        $j = Get-Content -Raw -Encoding UTF8 $p | ConvertFrom-Json
        [PSCustomObject]@{
            File     = (Split-Path -Leaf $p)
            TaskIdx  = $j.task_index
            Task     = $j.task
            ElapsedS = $j.elapsed_s
            Rounds   = $j.rounds
            Tokens   = $j.tokens_total
            CostUsd  = $j.cost_usd
            End      = $j.end_reason
            FinalPkg = $j.final_package
        }
    }
    $rows | Sort-Object TaskIdx, File | Format-Table -AutoSize
}
