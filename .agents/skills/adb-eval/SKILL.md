---
name: adb-eval
description: >-
  Use this skill when working with ADB, Android emulators (AVD), snapshots,
  device environment control, or running/debugging MyStar Agent evaluation
  scripts (run_eval.ps1, pull_eval.ps1) on connected Android devices.
---

# MyStar Agent ADB & Evaluation Runbook

## 1. ADB 경로 및 PowerShell 실행 규칙 (Windows)

- 기본 `PATH`에 `adb`가 등록되어 있지 않을 수 있으므로 아래 경로를 사용한다 (`local.properties`의 `sdk.dir` 기준):
  ```powershell
  $adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
  ```
- PowerShell 실행 정책 때문에 `.ps1` 스크립트는 `-ExecutionPolicy Bypass`로 실행한다:
  ```powershell
  powershell -ExecutionPolicy Bypass -File .\scripts\run_eval.ps1 ...
  ```

## 2. 연결 기기 확인 및 대상 지정

실기기(예: `SM_A600N`)와 에뮬레이터(`emulator-5554`)가 동시에 연결될 수 있으므로, 모든 ADB 명령에는 `-s <serial>`을 명시한다.

```powershell
& $adb devices -l
```

## 3. 에뮬레이터 환경 제어 (`emulator-5554`)

| 항목 | 명령어 | 비고 |
| :--- | :--- | :--- |
| 언어/지역 | `& $adb -s emulator-5554 shell cmd locale set-device-locale ko-KR` | Android 17 지원 |
| GPS 위치 고정 | `& $adb -s emulator-5554 emu geo fix 126.9462 35.9404` | **경도(lon) 먼저, 위도(lat) 나중** (익산역) |
| 밝기 확인/설정 | `& $adb -s emulator-5554 shell settings get system screen_brightness` | `eval_base` 기준 `14` |
| 글씨 크기 확인/설정 | `& $adb -s emulator-5554 shell settings get system font_scale` | `eval_base` 기준 `1.0` |
| 접근성 서비스 확인 | `& $adb -s emulator-5554 shell settings get secure enabled_accessibility_services` | `com.mystar.agent/com.mystar.agent.AgentAccessibilityService` |
| 에이전트 상태 확인 | `& $adb -s emulator-5554 shell am broadcast -a com.mystar.agent.EVAL_STATUS -n com.mystar.agent/.EvalCommandReceiver` | `connected=true;running=false` 확인 |

### 시나리오 대상 주요 패키지

- `com.mystar.agent` (에이전트 — `force-stop` 금지, 접근성 연결 끊김)
- `com.kakao.talk` (카카오톡)
- `com.kakao.taxi` (카카오 T)
- `com.nhn.android.nmap` (네이버 지도)
- `com.kscc.scxb.mbl` (고속버스 티머니)
- `com.korail.talk` (코레일톡)
- `com.nhn.android.search` (네이버)
- `com.google.android.youtube` (유튜브)

## 4. 스냅샷(`eval_base`) 관리

### 스냅샷 목록 / 복원 / 저장

```powershell
# 목록 확인
& $adb -s emulator-5554 emu avd snapshot list

# 복원
& $adb -s emulator-5554 emu avd snapshot load eval_base

# 저장 (덮어쓰기)
& $adb -s emulator-5554 emu avd snapshot save eval_base
```

### 주의사항

1. **결과 유실 방지**: `snapshot load`는 에뮬레이터 디스크를 스냅샷 시점으로 되돌리므로 기기 내부(`files/eval/*.json`)의 평가 결과도 삭제된다. 반드시 **결과 JSON을 PC로 `pull`한 뒤에** 스냅샷을 복원한다.
2. **`UNSUPPORTED_VK_APP` 저장 스킵 에러**: Vulkan을 사용하는 앱(지도, 브라우저, 유튜브 등)이 백그라운드에 살아 있으면 스냅샷 저장이 스킵된다. `com.mystar.agent`를 제외한 대상 앱을 `am force-stop`으로 종료하고 홈(`KEYCODE_HOME`)으로 이동한 뒤 다시 저장한다.
3. **APK 재설치 시 스냅샷 갱신**: `com.mystar.agent` 코드를 수정해 APK를 다시 설치했다면, `eval_base`를 다시 저장해야 다음 복원 시 이전 APK로 롤백되지 않는다.

## 5. 평가 실행 (`scripts/run_eval.ps1`)

### 에뮬레이터 + 스냅샷 모드 (권장)

매 `(시나리오, 반복)`마다 **`snapshot load` → 접근성 준비 대기 → 1건 실행 → 결과 JSON `pull`** 순서로 자동 실행한다.

```powershell
# 상태 확인
powershell -ExecutionPolicy Bypass -File .\scripts\run_eval.ps1 -Serial "emulator-5554" -Status

# 단일 시나리오 테스트
powershell -ExecutionPolicy Bypass -File .\scripts\run_eval.ps1 -Serial "emulator-5554" -Snapshot "eval_base" -Tasks "1" -Repeat 1

# 전체 시나리오 실행 (Ablation 옵션 지정 가능)
powershell -ExecutionPolicy Bypass -File .\scripts\run_eval.ps1 -Serial "emulator-5554" -Snapshot "eval_base" -Tasks "all" -Repeat 1 -TreeMode "compressed" -HistoryMode "ephemeral" -AttemptName "exp_01"

# 실행 중단
powershell -ExecutionPolicy Bypass -File .\scripts\run_eval.ps1 -Serial "emulator-5554" -Stop
```

### 실기기 / 단일 큐 모드 (`-Snapshot` 생략)

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\run_eval.ps1 -Serial "5200c48fbc5a550f" -Tasks "1,3,8" -Repeat 3 -Cooldown 5
```

- 결과 저장 위치: `docs/evaluation/result/<AttemptName 또는 attempt_XX>/scenario_<N>/<N>-<attempt>.json`
- 큐 진행 로그 확인: `& $adb -s emulator-5554 logcat -d -s EvalQueue:I`
