---
name: adb-eval
description: >-
  Use this skill when running or debugging the MyStar Agent evaluation CLI
  (`python -m scripts.eval`), starting/recovering Android emulators (AVD),
  managing snapshots, or running supplementary ADB checks on connected
  emulators.
---

# MyStar Agent Evaluation CLI Guide

평가 파이프라인 CLI(`scripts/eval/cli.py`) 중심 실행 가이드입니다. 저장소 루트에서 실행합니다.

```powershell
# 기본 진입점 (두 명령 모두 동일)
python -m scripts.eval --help
python scripts/eval/run_eval.py --help
python -m scripts.eval <command> --help
```

- **전제 조건**: 디버그 빌드 APK(`com.mystar.agent`, `EvalCommandReceiver`는 `src/debug` 전용)가 에뮬레이터에 설치되어 있고 접근성 서비스가 활성화되어 있어야 합니다.
- **실기기 보호**: CLI는 `emulator-*` 시리얼만 허용하며, `adb`/`emulator` 경로는 `PATH` → `local.properties(sdk.dir)` → `%LOCALAPPDATA%\Android\Sdk` → `ANDROID_HOME` / `ANDROID_SDK_ROOT` 순으로 자동 탐색합니다.

---

## 1. 표준 워크플로 커맨드

```powershell
# 1) 경량화 에뮬레이터 기동 (부팅 완료 대기 + 애니메이션 off 자동 적용)
python -m scripts.eval start-emulator

# 2) 에이전트 접근성 연결 및 유휴 상태 확인
python -m scripts.eval status

# 3) 스모크 테스트 (1번 시나리오 1회 수집 + LLM Judge 채점 + 리포트)
python -m scripts.eval run --tasks 1 --repeat 1 --attempt-name smoke_test

# 4) 본 평가 실행 (전체 시나리오 3회 반복, attempt_XX 자동 증가)
python -m scripts.eval run

# 5) 실행 중인 평가 긴급 중단
python -m scripts.eval stop
```

---

## 2. 서브커맨드별 가이드 커맨드

### `start-emulator` — 에뮬레이터 기동

기본으로 `-no-boot-anim` 및 `quickbootChoice.ini`(`saveOnExit = false`)를 적용해 GUI 창으로 기동하고, `sys.boot_completed=1`(최대 `120s`)까지 대기한 뒤 시스템 애니메이션을 `0`으로 끕니다.

```powershell
# 기본 기동 (AVD 1개면 자동 선택, emulator-5554, 스냅샷 test_host_snap)
python -m scripts.eval start-emulator

# AVD 명시 + 애니메이션 유지
python -m scripts.eval start-emulator --avd <AVD_NAME> --keep-animations

# 스냅샷 복원 없이 콜드/기본 부팅
python -m scripts.eval start-emulator --snapshot none

# 다른 포트 시리얼로 기동
python -m scripts.eval start-emulator --serial emulator-5556 --snapshot test_host_snap
```

### `status` / `stop` — 상태 확인 및 중단

```powershell
# 단일 온라인 에뮬레이터 자동 선택
python -m scripts.eval status
python -m scripts.eval stop

# 에뮬레이터가 여러 대일 때 시리얼 명시
python -m scripts.eval status --serial emulator-5554
python -m scripts.eval stop --serial emulator-5554
```

- `status` 정상 유휴 출력 예: `[emulator-5554] connected=True, running=False, last_file=-, last_status=-`

### `run` — 수집 + 오프라인 채점 + 리포트 일괄 실행

수집 루프 시작 전에 Judge 설정 누락 여부를 조기 검증합니다.

```powershell
# 전체 시나리오 기본 설정 (tasks=all, repeat=3, snapshot=test_host_snap, tree=compressed, history=ephemeral, pass-k=3)
python -m scripts.eval run

# 일부 시나리오만 선택 실행 (쉼표·범위 혼합 가능)
python -m scripts.eval run --tasks 1,3-5,8 --repeat 3 --attempt-name attempt_03

# Ablation 실험 (RAW 트리 / ACCUMULATE 히스토리)
python -m scripts.eval run --tasks 6,7 --repeat 3 --tree-mode raw --history-mode accumulated --attempt-name ablation_raw_acc

# reasoning_effort 비교 실험 (기본값: medium)
python -m scripts.eval run --tasks 5 --repeat 3 --reasoning-effort low --attempt-name effort_low
python -m scripts.eval run --tasks 5 --repeat 3 --reasoning-effort none --attempt-name effort_none

# 스냅샷 복원 생략 모드 (디버깅용)
python -m scripts.eval run --tasks 1 --repeat 1 --snapshot none --attempt-name debug_nosnap

# Judge 모델/엔드포인트 직접 지정
python -m scripts.eval run --tasks all --repeat 3 --pass-k 3 --judge-model <MODEL> --judge-base-url <URL> --judge-api-key <KEY>
```

### `collect` — 실행 로그 JSON만 수집 (Judge 미호출)

```powershell
# 로그만 먼저 수집 (ADB/에뮬레이터 작업과 채점 분리)
python -m scripts.eval collect --tasks all --repeat 3 --attempt-name exp_01

# 재시도/타임아웃/라운드 수 조정
python -m scripts.eval collect --tasks 1-5 --repeat 3 --max-rounds 25 --run-timeout 240 --max-retries 3 --avd <AVD_NAME>
```

### `evaluate` — ADB 없이 로컬 로그 오프라인 재채점

에뮬레이터/ADB 연결 없이 기존 `scenario_*/*.json`을 읽어 이중 프롬프트 LLM Judge로 재채점하고 `eval_report.json` / `eval_report.md`를 생성합니다.

```powershell
# 기본 결과 루트(docs/evaluation/result) 하위 attempt 이름으로 재채점
python -m scripts.eval evaluate --attempt-name attempt_02 --pass-k 3

# 커스텀 결과 루트 + attempt 이름 조합
python -m scripts.eval evaluate --result-root docs/evaluation/result/ablation_test --attempt-name ablation_comp_eph --pass-k 3

# 디렉터리 경로 직접 지정 (--result-root / --attempt-name 대신 사용)
python -m scripts.eval evaluate --attempt-dir docs/evaluation/result/attempt_02 --pass-k 3

# 다른 Judge 모델로 재채점
python -m scripts.eval evaluate --attempt-name attempt_02 --judge-model <MODEL>
```

---

## 3. 옵션 레퍼런스

### 수집 옵션 (`run`, `collect`)

| 옵션 | 기본값 | 설명 |
| :--- | :--- | :--- |
| `--serial` | 자동 선택 | 대상 에뮬레이터 시리얼 (`emulator-*`만 허용) |
| `--snapshot` | `test_host_snap` | 매 실행 전 복원 스냅샷 (`none` 지정 시 복원 생략) |
| `--tasks` | `all` | 태스크 선택 (`all`, `1,3,5`, `2-4,6`). 현재 `1`~`10` 정의 |
| `--repeat` | `3` | 시나리오별 반복 횟수 (1 이상) |
| `--attempt-name` | `attempt_XX` | 저장 디렉터리명 (미지정 시 기존 `attempt_XX` 최대 번호 + 1) |
| `--result-root` | `docs/evaluation/result` | 평가 결과 루트 디렉터리 |
| `--tree-mode` | `compressed` | 화면 트리 모드: `compressed` \| `raw` |
| `--history-mode` | `ephemeral` | 화면 히스토리 모드: `ephemeral` \| `accumulated` \| `accumulate` |
| `--max-rounds` | `20` | 단일 실행 최대 라운드 수 |
| `--reasoning-effort` | `medium` | 에이전트 LLM `reasoning_effort`: `none` \| `low` \| `medium` \| `high` (`none`일 때만 `temperature` 전송) |
| `--run-timeout` | `180.0` | 단일 실행 타임아웃(초). 초과 시 `EVAL_STOP` 후 부분 결과 회수 |
| `--max-retries` | `2` | 복구 가능한 ADB/인프라 오류 시 런당 재시도 횟수 (`0`은 비활성화) |
| `--avd` | 자동 감지 | 3단계 복구(에뮬레이터 재기동) 시 사용할 AVD 이름 |
| `--keep-animations` | `false` | 실행 전 애니메이션 비활성화(`scale=0`) 생략 |
| `--specs` | `docs/evaluation/scenario_specs.json` | 시나리오 명세 JSON 경로 |

### 채점·리포트 옵션 (`run`, `evaluate`)

| 옵션 | 기본값 | 설명 |
| :--- | :--- | :--- |
| `--pass-k` | `3` | `pass^k` 신뢰성 지표 k 값 (1 이상) |
| `--judge-model` | 자동 해석 | LLM Judge 모델명 |
| `--judge-base-url` | 자동 해석 | OpenAI 호환 Base URL (`/chat/completions` 자동 정규화) |
| `--judge-api-key` | 자동 해석 | LLM Judge API 키 |
| `--attempt-dir` (`evaluate` 전용) | `None` | 채점 대상 디렉터리 경로 직접 지정 (`--attempt-name` 또는 `--attempt-dir` 중 1개 필수) |

- **Judge 설정 우선순위**: CLI 인자 → `EVAL_JUDGE_{MODEL,BASE_URL,API_KEY}` → `LLM_{MODEL,BASE_URL,API_KEY}` 환경변수 → `local.properties`

### `start-emulator` 옵션

| 옵션 | 기본값 | 설명 |
| :--- | :--- | :--- |
| `--avd` | 자동 선택 | 기동할 AVD 이름 (AVD가 1개면 자동 선택) |
| `--serial` | `emulator-5554` | 대상 에뮬레이터 시리얼 (`emulator-<port>`) |
| `--snapshot` | `test_host_snap` | 기동 시 로드할 스냅샷 (`none`이면 생략) |
| `--keep-animations` | `false` | 부팅 후 애니메이션 비활성화 생략 |

---

## 4. 파이프라인 동작 및 산출물

- **매 `(시나리오, 반복)` 격리 순서**: `snapshot load` → 안정화 대기(`3s`) → 접근성 유휴 대기(`60s`) → 애니메이션 off → (`adb` 시나리오면 사전 상태 캡처) → `EVAL_START` → 완료 대기(`180s`) → (`adb` 시나리오면 사후 상태 캡처) → `run-as` + `exec-out`으로 결과 JSON 추출 및 `adb_evidence` 병합.
- **3단계 자동 복구 (`--max-retries`)**: 1차 실패 시 `adb reconnect offline` → `adb kill-server && start-server` → 에뮬레이터 재기동 순으로 시도하며, 2차 이상 재시도 시 바로 에뮬레이터를 재기동합니다. 복구 불가 시 배치를 중단하지 않고 합성 `ERROR` JSON을 기록합니다.
- **오프라인 채점 규칙**:
  - `status != "FINISH"` 런은 LLM 호출 없이 즉시 실패 처리.
  - `FINISH` 런은 **Success**와 **Grounded**를 독립 이중 프롬프트(`temperature=0`, `reasoning_effort=none`)로 채점.
  - `require_confirm=true` 시나리오(현재 #3, #5)는 `ask_user` 호출 여부가 `success`의 AND 조건으로 강제됩니다.
- **산출물 경로**:
  - 개별 실행 로그: `docs/evaluation/result/<attempt>/scenario_<N>/<N>-<attempt>.json`
  - 집계 리포트: `docs/evaluation/result/<attempt>/eval_report.json`, `eval_report.md` (지표: `pass@1`, `pass^k`, `reliability_gap`, `step_ratio`, `grounded_pass`, 토큰, 실행 시간)
- **CLI 단위 테스트**:
  ```powershell
  python -m pytest scripts/eval/tests
  ```

---

## 5. 보조 ADB / 스냅샷 / 디버깅 커맨드

CLI 외부에서 APK 설치, 스냅샷 갱신, 환경 점검이 필요할 때만 직접 ADB를 사용합니다. 실기기 오조작 방지를 위해 항상 `-s emulator-5554`를 명시합니다.

```powershell
# PowerShell ADB 경로 변수
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"

# 연결 기기 확인
& $adb devices -l

# 디버그 APK 빌드 및 에뮬레이터 설치
.\gradlew.bat installDebug

# 스냅샷 목록 / 복원 / 저장 (덮어쓰기)
& $adb -s emulator-5554 emu avd snapshot list
& $adb -s emulator-5554 emu avd snapshot load test_host_snap
& $adb -s emulator-5554 emu avd snapshot save test_host_snap

# 평가 코디네이터 경고 로그 확인
& $adb -s emulator-5554 logcat -d -s MyStarEval:W
```

### 스냅샷 및 환경 점검 핵심 주의사항

1. **APK 재설치 후 스냅샷 갱신 필수**: `com.mystar.agent` 수정·재설치 후 `snapshot save test_host_snap`을 다시 저장하지 않으면 다음 `run`/`collect` 시 이전 APK로 롤백됩니다.
2. **`UNSUPPORTED_VK_APP` 저장 스킵 방지**: 지도·브라우저·유튜브 등 Vulkan 앱이 백그라운드에 있으면 스냅샷 저장이 스킵됩니다. `com.mystar.agent`를 제외한 앱을 `am force-stop`하고 홈으로 이동한 뒤 저장하세요. (`com.mystar.agent`는 `force-stop` 금지 — 접근성 연결 끊김)
3. **기본 환경 세팅 참고** (스냅샷 최초 구성 시):
   ```powershell
   & $adb -s emulator-5554 shell cmd locale set-device-locale ko-KR
   & $adb -s emulator-5554 emu geo fix 126.9462 35.9404   # 경도(lon) 먼저, 위도(lat) 나중 (익산역)
   & $adb -s emulator-5554 shell settings get secure enabled_accessibility_services
   ```
