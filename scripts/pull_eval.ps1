# 평가(eval) 결과 json을 기기 내부 저장소에서 PC로 자동 pull
# 사용법: PowerShell에서 ./scripts/pull_eval.ps1
#         ./scripts/pull_eval.ps1 -AttemptName "attempt_01"

param(
    [string]$AttemptName = ""
)

$ErrorActionPreference = "Stop"

# adb exec-out UTF-8 출력을 PowerShell이 깨지 않게 한다
chcp 65001 | Out-Null
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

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

$package = "com.mystar.agent"
$remoteDir = "files/eval"
$resultRoot = Join-Path $PSScriptRoot "..\docs\evaluation\result"

Write-Host "기기에서 $remoteDir 목록 조회 중..."
$listOutput = adb exec-out run-as $package ls -1 $remoteDir 2>&1
if ($LASTEXITCODE -ne 0) {
    Write-Error "run-as로 $remoteDir 목록을 가져오지 못했습니다: $listOutput"
    exit 1
}

$files = $listOutput -split "`r?`n" |
    ForEach-Object { $_.Trim() } |
    Where-Object { $_ -and $_ -match '\.json$' }

if (-not $files -or $files.Count -eq 0) {
    Write-Host "가져올 json 파일이 없습니다."
    exit 0
}

$localDir = Resolve-AttemptDir $resultRoot $AttemptName
New-Item -ItemType Directory -Force -Path $localDir | Out-Null

Write-Host "총 $($files.Count)개 파일 발견. pull 시작..."

$okCount = 0
$failCount = 0

foreach ($f in $files) {
    $f = $f.Trim()
    $remotePath = "$remoteDir/$f"
    $tmpPath = Join-Path $localDir $f

    # adb exec-out을 cmd 리다이렉션으로 받아 바이너리 손상을 방지한다
    cmd /c "adb exec-out run-as $package cat `"$remotePath`" > `"$tmpPath`""

    if ((Test-Path $tmpPath) -and ((Get-Item $tmpPath).Length -gt 0)) {
        $j = Get-Content -Raw -Encoding UTF8 $tmpPath | ConvertFrom-Json
        if ($null -ne $j.task_index -and $null -ne $j.attempt) {
            $scenarioDir = Join-Path $localDir "scenario_$($j.task_index)"
            New-Item -ItemType Directory -Force -Path $scenarioDir | Out-Null
            $destPath = Join-Path $scenarioDir "$($j.task_index)-$($j.attempt).json"
            Move-Item -Force -Path $tmpPath -Destination $destPath
        }
        adb shell run-as $package rm $remotePath | Out-Null
        $okCount++
    } else {
        Write-Warning "pull 실패: $f"
        Remove-Item -ErrorAction SilentlyContinue $tmpPath
        $failCount++
    }
}

Write-Host "완료: 성공 $okCount, 실패 $failCount"
Write-Host "저장 위치: $localDir"
