---
name: adb-eval
description: >-
  Use this skill when working with ADB, Android emulators (AVD), snapshots,
  device environment control, or running/debugging MyStar Agent evaluation
  pipeline (`python -m scripts.eval`) on connected Android emulators.
---

# MyStar Agent ADB & Evaluation Runbook

## 1. ADB 경로 및 PowerShell 실행 규칙 (Windows)

- 기본 `PATH`에 `adb`가 등록되어 있지 않을 수 있으므로 아래 경로를 사용한다 (`local.properties`의 `sdk.dir` 기준):
  ```powershell
  $adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
  ```
- Python 평가 CLI는 저장소 루트에서 아래 두 진입점 중 하나로 실행한다:
  ```powershell
  python -m scripts.eval --help
  python scripts/eval/run_eval.py --help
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
| 접근성 서비스 확인 | `& $adb -s emulator-5554 shell settings get secure enabled_accessibility_services` | `com.mystar.agent/com.mystar.agent.service.AgentAccessibilityService` |
| 에이전트 상태 확인 | `& $adb -s emulator-5554 shell am broadcast -a com.mystar.agent.EVAL_STATUS -n com.mystar.agent/.eval.EvalCommandReceiver` | `connected=true;running=false` 확인 |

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

## 5. 평가 실행 (`python -m scripts.eval`)

### 에뮬레이터 스냅샷 격리 모드 (권장)

매 `(시나리오, 반복)`마다 **`snapshot load` → 접근성 준비 대기 → (`adb` 시나리오인 경우 실행 전 상태 캡처) → `EVAL_START` 실행 → (`adb` 시나리오인 경우 실행 후 상태 캡처) → 결과 JSON `pull`** 순서로 자동 실행하고, `evaluate` 단계에서 LLM Judge 채점 및 리포트를 생성한다.

```powershell
# 상태 확인
python -m scripts.eval status --serial emulator-5554

# 단일 시나리오 실행 (수집 + 오프라인 LLM Judge 채점 + 리포트)
python -m scripts.eval run --serial emulator-5554 --snapshot eval_base --tasks 1 --repeat 1

# 전체 시나리오 실행 (Ablation 옵션 및 pass^k 지정)
python -m scripts.eval run --serial emulator-5554 --snapshot eval_base --tasks all --repeat 3 --tree-mode compressed --history-mode ephemeral --attempt-name exp_01 --pass-k 3

# 로그 수집만 먼저 수행
python -m scripts.eval collect --serial emulator-5554 --snapshot eval_base --tasks 1,3-5 --repeat 3 --history-mode accumulated --attempt-name exp_02

# ADB 없이 기존 로그 오프라인 재채점 (eval_report.json / eval_report.md 재생성)
python -m scripts.eval evaluate --attempt-name exp_02 --pass-k 3

# 실행 중단
python -m scripts.eval stop --serial emulator-5554
```

- Judge 설정 해석 우선순위: CLI(`--judge-model`, `--judge-base-url`, `--judge-api-key`) → `EVAL_JUDGE_*` → `LLM_*` 환경변수 → `local.properties`
- 결과 및 리포트 저장 위치:
  - 개별 실행 로그: `docs/evaluation/result/<attempt_name 또는 attempt_XX>/scenario_<N>/<N>-<attempt>.json`
  - 집계 리포트: `docs/evaluation/result/<attempt_name 또는 attempt_XX>/eval_report.json`, `eval_report.md`
- 큐/디버그 로그 확인: `& $adb -s emulator-5554 logcat -d -s EvalCommandReceiver:I EvalRunCoordinator:I`
