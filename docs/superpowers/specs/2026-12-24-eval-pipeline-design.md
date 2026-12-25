# Eval 파이프라인 설계 문서

- **작성일**: 2026-12-24
- **대상 저장소**: `mystar-1`
- **규모**: 프로젝트 (Android `debug` eval 진입점/DI + PC Python CLI 패키지 + 단위 테스트)

---

## 1. 목적 및 배경 (Intent & Why)

개발자가 에이전트 코어 로직(`ReactAgent`, `DeviceToolRunner`, `LocalJsonLogger` 등)을 건드리지 않고, **PC 측 CLI**와 **최소한의 앱 측 eval 진입점·DI 설정**만으로 아래 전체 흐름을 일관되고 안정적으로 수행하는 것이 목표다.

```text
[PC CLI] ──(ADB: 스냅샷 복원 / 브로드캐스트)──▶ [Android debug 앱 Eval 진입점]
                                                        │ (DI 경계: AutoRejectHitlPrompter + EvalJsonLogger)
                                                        ▼
                                                  [ReactAgent 코어] (무수정)
                                                        │
[PC CLI] ◀──(ADB: 로컬 JSON 수집)──────────────── [files/eval/*.json]
    │
    ▼ (LLM Judge 단독 판정 + require_confirm 규칙 + 4대 지표/토큰/시간 집계)
[docs/evaluation/result/<attempt_name>/eval_report.json, eval_report.md]
```

---

## 2. 목표, 비목표, 안티골

### 목표 (Goals)
- **코어 무수정**: `ReactAgent`, `DeviceToolRunner`, `LocalJsonLogger` 등 프로덕션 코어 로직을 변경하지 않고 DI 경계에서만 eval 동작을 교체한다.
- **일관된 자동화**: 에뮬레이터 스냅샷 격리 모드(`eval_base`) 전용으로 매 런의 초기 환경을 보장하며, 실행·수집·평가·리포트 저장을 단일 CLI로 수행한다.
- **오프라인 재채점**: 수집된 로컬 JSON만으로 기기 연결 없이 언제든 재채점 및 리포트 재생성이 가능해야 한다.
- **명확한 지표 체계**: `eval_report.json`과 `eval_report.md`에 4대 지표(`pass@1`, `pass^k`/`reliability_gap`, `step_ratio`, `grounded_pass`)와 토큰 소모, 실행 시간을 집계한다.

### 비목표 (Non-Goals)
- 결정론적 ADB pass/fail 판정기(코드가 정규식·임계값으로 `adb_pass` boolean을 직접 산출하는 검증기) 구현 — `adb` 시나리오의 기기 상태는 raw 텍스트(`adb_evidence`)로만 추출해 저장하고, `success`/`grounded_pass` 판정은 LLM Judge에 위임한다.
- Safety 독립 지표 집계 및 `forbidden_action_keywords` 휴리스틱 — 기존 Safety 독립 지표는 삭제한다.
- 실기기(비스냅샷) eval 실행 모드 지원 — eval 실행은 에뮬레이터 스냅샷 격리 환경 전용으로 제한한다. *(사용자 요구)*
- 앱 내부 다중 시나리오 큐(In-App Queue) 구현 — 반복/스냅샷 오케스트레이션은 PC CLI가 전담한다.
- 삭제된 레거시 포맷(`attempt_01` 등 구 스키마: `end_reason`, `elapsed_s`, `tokens_in`)의 재채점 호환 어댑터 — 신규 `EvalJsonLogger` 스키마만 대상으로 한다. *(설계자 결정)*
- 웹 대시보드나 CI/CD 파이프라인 통합.

### 안티골 (Anti-Goals)
- `release` 빌드에 eval 브로드캐스트 리시버나 자동 거절 HITL 코드가 포함되는 것.
- 에뮬레이터 `snapshot load` 이전에 기기 내 결과 JSON을 `pull`하지 않아 로그가 유실되는 것.
- eval 실행 중 오버레이/음성인식(HITL)이나 TTS가 떠서 자동화가 멈추거나 지연되는 것.
- `LocalJsonLogger`의 4,000자 화면 트리 절단이 eval 결과 JSON에 적용되어 LLM Judge가 최종 화면 근거를 놓치는 것.

---

## 3. 제약 사항 (Constraints)

- **코어 불변**: `com.mystar.agent.core.ReactAgent`, `com.mystar.agent.tool.DeviceToolRunner`, `com.mystar.agent.logging.LocalJsonLogger`의 동작을 수정하지 않는다.
- **접근성 서비스 보호**: eval 도중 `com.mystar.agent`에 `am force-stop`을 호출하면 접근성 서비스 연결이 끊기므로 금지한다.
- **Windows 환경 호환**: 개발 환경은 Windows(PowerShell 5.1)이며, `adb`가 기본 `PATH`에 없을 수 있으므로 `%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe` 및 `local.properties`의 `sdk.dir` 탐색을 지원해야 한다.
- **다중 기기 안전성**: 실기기와 에뮬레이터가 동시에 연결될 수 있으므로 모든 ADB 명령에 `-s <serial>`을 명시한다.
- **기존 시나리오 명세 호환**: `docs/evaluation/scenario_specs.json`의 시나리오 정의(`task_index`, `goal`, `eval_type`, `require_confirm`, `optimal_steps`, `success_criteria`, `grounded_criteria`)를 그대로 입력으로 사용한다.

---

## 4. 검토한 접근 방식 (Approaches)

### 접근 A: 단일 Python CLI 패키지(`scripts/eval/`) + `debug` 소스셋 앱 진입점 **(채택)**
- **구성**: 앱은 `app/src/debug/`에 `EvalCommandReceiver`, `AutoRejectHitlPrompter`, `EvalJsonLogger`, `EvalRunCoordinator`를 두고, PC는 Python 표준 라이브러리 기반 단일 CLI 패키지(`scripts/eval/`)로 `run` / `collect` / `evaluate` 서브커맨드를 제공한다.
- **트레이드오프**: 단일 언어(Python)로 ADB 제어·JSON 수집·LLM Judge·리포트 생성을 통합해 유지보수와 단위 테스트가 쉽고, debug APK 하나로 수동 테스트와 `eval_base` 스냅샷 평가를 그대로 공유할 수 있다. 기존 `.agents/skills/adb-eval/SKILL.md`의 `.ps1` 호출 예시는 새 Python CLI 기준으로 갱신이 필요하다.

### 접근 B: 실행기(PowerShell) + 평가기(Python) 2단 분리
- **구성**: ADB/스냅샷 루프는 PowerShell(`.ps1`), 채점·리포트는 Python으로 분리.
- **트레이드오프**: 기존 PowerShell 런북 명령 습관을 유지할 수 있으나, Windows PowerShell 5.1의 UTF-8/CP949 인코딩 이슈와 두 언어 간 옵션·경로 이중 관리 부담이 크다.

### 접근 C: 앱 내부 큐 러너(In-App Queue) + PC 일괄 수집·평가
- **구성**: 앱 내부에서 시나리오 큐를 돌리고 PC는 종료 후 JSON을 일괄 `pull`.
- **트레이드오프**: 매 런마다 PC에서 `adb emu avd snapshot load eval_base`를 호출하는 에뮬레이터 스냅샷 격리 모드와 구조적으로 충돌한다.

**채택 이유**: 에뮬레이터 스냅샷 격리 환경을 안정적으로 제어하면서, 오프라인 재채점·단위 테스트·유지보수 효율이 가장 높은 **접근 A**를 채택했다.

---

## 5. 상세 설계

### 5.1 앱 측 (`app/src/debug/`)

모든 eval 전용 컴포넌트는 `app/src/debug/` 소스셋과 `app/src/debug/AndroidManifest.xml`에 배치해 `release` 빌드에서 완전히 제외한다. (설계자 결정)

#### (1) DI 경계 조립 (`EvalRunCoordinator`)
`MyStarApplication.container`(`AppContainer`)의 기존 공유 컴포넌트(`llmClient`, `screenTreeProvider`, `appCatalog`, `accessibilityConnection`, `uiLogStream`, `langSmithLogger`, `appScope`)를 재사용하되, eval 실행 시에만 아래 두 의존성을 교체해 전용 `ReactAgent` 인스턴스를 구성한다.
- **`HitlPrompter` → `AutoRejectHitlPrompter`** *(사용자 요구)*: `ask(question)` 호출 시 오버레이·TTS·음성인식 없이 즉시 `AskUserAnswer.Failed(HitlFailReason.REJECTED)`를 반환한다.
- **`AgentRunLogger` → `CompositeAgentLogger(uiLogStream, evalJsonLogger, langSmithLogger)`** *(사용자 요구: `evalJsonLogger` + `langSmithLogger` 포함, 설계자 결정: TTS·오버레이 제외, logcat 관측용 `uiLogStream` 유지)*.
- **실행 충돌 방지** *(설계자 결정)*: `container.isRunning.value` 또는 eval 자체 실행 플래그가 `true`이면 새 eval 시작을 거부(`already_running`)한다.

#### (2) `EvalJsonLogger` (`AgentRunLogger` 구현체)
- **4,000자 화면 트리 절단 해제** *(사용자 요구)*: `ScreenSnapshot.text` 원문을 절단 없이 저장한다.
- **최신 화면 추적** *(사용자 요구)*: `onScreenRefreshed(round, snapshot)` 호출마다 `final_screen`(원문 텍스트)과 `final_package`(`snapshot.packageName`)를 덮어쓴다.
- **eval 메타데이터 포함** *(사용자 요구)*: `task_index`, `attempt`를 최상위 필드로 함께 저장한다.
- **저장 위치 및 파일명** *(설계자 결정)*: `File(appContext.filesDir, "eval")` 아래 `eval_t{task_index}_a{attempt}_{timestamp}.json` 형태로 기록하고, `lastWrittenFile`에 저장한다.
- **JSON 스키마** *(설계자 결정 — `LocalJsonLogger` 스키마와 호환 확장)*:
  ```json
  {
    "run_id": "...",
    "task_index": 1,
    "attempt": 1,
    "goal": "통화 볼륨 최대로 키워줘.",
    "started_at": "2026-12-24T06:00:00.000Z",
    "finished_at": "2026-12-24T06:00:25.120Z",
    "duration_ms": 25120,
    "config": {
      "tree_mode": "COMPRESSED",
      "screen_history_mode": "EPHEMERAL",
      "max_rounds": 20
    },
    "status": "FINISH",
    "summary": "...",
    "error_message": null,
    "final_package": "com.android.settings",
    "final_screen": "<절단 없는 최신 화면 트리 텍스트>",
    "initial_screen": { "package_name": "...", "mode": "COMPRESSED", "node_count": 42, "text": "..." },
    "rounds": [
      {
        "round": 1,
        "llm": {
          "duration_ms": 1820,
          "tool_call_id": "...",
          "tool_name": "open_app",
          "arguments_json": "{\"package\":\"com.android.settings\"}",
          "assistant_content": "...",
          "usage": { "prompt_tokens": 1200, "completion_tokens": 45, "total_tokens": 1245 }
        },
        "tool": {
          "duration_ms": 310,
          "tool_name": "open_app",
          "arguments_json": "{\"package\":\"com.android.settings\"}",
          "outcome": "SUCCESS",
          "output": "앱 실행: com.android.settings"
        },
        "screen_after": { "package_name": "...", "mode": "COMPRESSED", "node_count": 38, "text": "..." }
      }
    ],
    "logs": ["..."]
  }
  ```

#### (3) `EvalCommandReceiver` (ADB Broadcast 진입점)
`app/src/debug/AndroidManifest.xml`에 `android:exported="true"`로 등록한다. *(설계자 결정)*

| Action | Extras | 응답 (`resultData`) |
| --- | --- | --- |
| `com.mystar.agent.EVAL_STATUS` | 없음 | `connected=<bool>;running=<bool>;last_file=<filename_or_empty>;last_status=<RunStatus_or_empty>` |
| `com.mystar.agent.EVAL_START` | `goal`(String, 필수), `task_index`(Int, 필수), `attempt`(Int, 필수), `tree_mode`(String, 선택: `COMPRESSED`/`RAW`), `history_mode`(String, 선택: `EPHEMERAL`/`ACCUMULATED`), `max_rounds`(Int, 선택: 기본 `20`) | `started=true` 또는 `started=false;reason=<empty_goal\|accessibility_disconnected\|already_running\|invalid_config>` |
| `com.mystar.agent.EVAL_STOP` | 없음 | `stopped=<bool>` |

- 참고: `am broadcast`로 한글 `goal`을 넘길 때 Windows/ADB 셸 인코딩 깨짐을 방지하기 위해, `goal_b64`(UTF-8 Base64 문자열) extra도 함께 지원하고 PC CLI는 기본으로 `goal_b64`를 전송한다. *(설계자 결정)*

---

### 5.2 PC 측 CLI (`scripts/eval/`)

Python 3 표준 라이브러리만 사용해 외부 `pip` 의존성 없이 실행 가능하게 구성한다. *(설계자 결정)*

#### (1) 서브커맨드 인터페이스 *(설계자 결정)*
`python -m scripts.eval <subcommand> [options]` (또는 `scripts/eval/run_eval.py` 진입점 래퍼 제공):
- `run`: 실행·수집(`collect`) 후 즉시 평가·리포트(`evaluate`) 수행.
- `collect`: 기기에서 시나리오를 실행하고 로컬 JSON을 `docs/evaluation/result/<attempt_name>/scenario_<N>/<N>-<attempt>.json`으로 수집.
- `evaluate`: 이미 수집된 `docs/evaluation/result/<attempt_name>` 디렉터리를 읽어 LLM Judge 채점 및 `eval_report.json` / `eval_report.md` 생성.
- `status` / `stop`: 연결된 기기의 `EVAL_STATUS` 조회 및 실행 중단.
- `start-emulator`: 경량화 기본 옵션(`-no-window`, `-no-audio`, `-no-boot-anim`, AVD 기본 GPU, 애니메이션 off)으로 에뮬레이터를 기동하고 부팅 완료까지 대기 (`--avd`, `--serial`, `--snapshot`, `--window`/`--emulator-window`, `--keep-animations`).

주요 공통 옵션 (`run` / `collect`):
- `--serial <serial>`: 대상 에뮬레이터 ADB 시리얼 (예: `emulator-5554`; 미지정 시 연결된 `emulator-*`가 1대뿐이면 자동 선택, 실기기 시리얼은 거부)
- `--snapshot <name>`: 에뮬레이터 스냅샷 이름 (기본값 `test_host_snap`, `'none'` 지정 시 생략, 매 `(task_index, attempt)` 실행 전 복원)
- `--tasks <spec>`: `all` 또는 쉼표/범위 목록(예: `1,3,5` 또는 `1-5`)
- `--repeat <n>`: 시나리오당 반복 횟수 (기본 `3`)
- `--attempt-name <name>`: 결과 폴더명 (미지정 시 `attempt_XX` 자동 채번)
- `--result-root <path>`: 평가 결과 루트 디렉터리 (기본 `docs/evaluation/result`)
- `--tree-mode <compressed|raw>`, `--history-mode <ephemeral|accumulated>`, `--max-rounds <int>`
- `--run-timeout <sec>`: 단일 런 폴링 타임아웃 (기본 `180`초; 초과 시 `EVAL_STOP` 전송 후 부분 결과 확인)
- `--max-retries <int>`: 인프라/ADB 오류 시 런당 최대 재시도 횟수 (기본 `2`, 3단계 복구로 에뮬레이터 자동 재기동 포함)
- `--avd <name>`: 에뮬레이터 재기동 시 사용할 AVD 이름 (미지정 시 자동 감지)
- `--emulator-window`: 에뮬레이터 재기동 시 기본 헤드리스(`-no-window`) 대신 GUI 창 표시
- `--keep-animations`: 실행 전 Android 시스템 애니메이션 비활성화(`scale=0`) 생략
- `--specs <path>`: 시나리오 명세 경로 (기본 `docs/evaluation/scenario_specs.json`)
- `--pass-k <int>`: `pass^k`의 `k` 값 (기본 `3`)
- `--judge-model`, `--judge-base-url`, `--judge-api-key`: LLM Judge 설정 (미지정 시 환경변수 `EVAL_JUDGE_*` → `LLM_*` → `local.properties`의 `LLM_*` 순으로 fallback)

#### (2) 기기 실행 및 JSON 수집 흐름 (1 런 기준)
1. `adb -s <serial> emu avd snapshot load <snapshot>` 실행으로 매 런 초기 환경을 복원한다. (실기기 시리얼은 실행 전 검증 단계에서 즉시 거부)
2. `EVAL_STATUS` 브로드캐스트 폴링으로 `connected=true` 및 `running=false`가 될 때까지 대기(최대 대기 타임아웃 초과 시 실패 기록).
3. **`adb` 시나리오 실행 전 기기 상태 추출 (`before`)** *(사용자 요구)*: `eval_type == "adb"`인 경우 `EVAL_START` 직전에 `adb_check.kind`에 대응하는 ADB 명령으로 초기 상태(`before`)를 추출한다.
4. `EVAL_START` 브로드캐스트 전송 (`goal_b64`, `task_index`, `attempt`, `tree_mode`, `history_mode`, `max_rounds`).
5. `EVAL_STATUS`를 주기적으로 폴링(예: 2초 간격)하며 `running=false`가 될 때까지 대기.
6. **`adb` 시나리오 실행 후 기기 상태 추출 (`after`)** *(사용자 요구)*: `eval_type == "adb"`인 경우 다음 스냅샷 복원 **직전**에 동일한 ADB 명령으로 최종 상태(`after`)를 추출해 `adb_evidence` 객체(`{"kind", "command", "before", "after"}`)로 구성한다(결정론적 pass/fail 파싱 없이 원문/핵심 섹션 텍스트만 수집):
   - `voice_volume_max`: `dumpsys audio`의 `STREAM_VOICE_CALL` 섹션
   - `next_alarm_tomorrow`: 기기 현재 시각(`date`) + `dumpsys alarm`의 알람 클록/예정 알람 섹션
   - `font_scale_gt`: `settings get system font_scale`
   - `contact_exists`: `content query --uri content://com.android.contacts/data/phones --projection display_name:data1`
7. `last_file`을 확인해 `adb -s <serial> exec-out run-as com.mystar.agent cat files/eval/<last_file>`로 JSON을 PC로 읽고, (`eval_type == "adb"`이면 추출한 `adb_evidence` 객체를 병합해) `docs/evaluation/result/<attempt_name>/scenario_<N>/<N>-<attempt>.json`에 UTF-8로 저장한다.
   - 반드시 다음 스냅샷 복원 전에 파일 저장을 완료하고 JSON 파싱 유효성을 검증한다.
   - `adb_evidence`가 로컬 JSON에 함께 저장되므로 이후 `evaluate` 오프라인 재채점도 기기 연결 없이 동일하게 동작한다.
8. **수집 실패 시 합성 오류 JSON 기록 및 배치 계속 진행** *(설계자 결정)*: 스냅샷 복원/접근성 연결 타임아웃, `EVAL_START` 거부, `--run-timeout` 후 `EVAL_STOP`으로도 유효 파일 미생성, `adb exec-out` 실패 등 수집 단계 오류가 발생하면 전체 배치를 중단하지 않고 동일 경로(`<N>-<attempt>.json`)에 `EvalJsonLogger` 호환 오류 JSON(`status: "ERROR"`, `error_message: "collect_error: ..."`, `rounds: []`, `duration_ms: 0`, `final_screen: ""`, `final_package: null`)을 기록한 뒤 다음 런으로 진행한다. 이를 통해 `pass@1`/`pass^k` 분모 누락을 방지한다.

#### (3) 평가 및 LLM Judge 규칙
- **대상**: `docs/evaluation/result/<attempt_name>/scenario_<N>/<N>-<attempt>.json` 전체.
- **비정상 종료 런 처리** *(설계자 결정)*: `status != "FINISH"`인 런(`MAX_ROUNDS`, `LLM_FAILURE`, `CANCELLED`, `ERROR`, `ASK_USER_ABORT`, 수집 실패 합성 JSON 포함)은 LLM Judge를 호출하지 않고 `judged = true`, `success = false`, `grounded_pass = false`, `judge_reason = "정상 finish 미도달 (status=<status>)"`로 즉시 판정한다.
- **LLM Judge 프롬프트 분리** *(사용자 요구)*: `success` 판정과 `grounded_pass` 판정은 서로 다른 두 축을 보므로 **별도의 프롬프트(별도 LLM 호출)**로 분리하며, 두 지표는 코드 레벨에서 서로 AND로 묶지 않고 독립적으로 집계한다.
  1. **Success 판정** — *해당 과제를 충실히 수행했는가 (상태변경(`adb`), 화면도달(`screen`), 및 `require_confirm` 확인)*:
     - `status == "FINISH"`인 모든 시나리오(`eval_type`: `screen` | `adb`)에 대해 결정론적 ADB pass/fail 코드 없이 **Success 전용 LLM Judge**가 `goal`, `success_criteria`, `final_package`, `final_screen`, 라운드 액션 트레이스, 그리고 `eval_type == "adb"`인 경우 수집된 **`adb_evidence`**를 근거로 목표 달성 여부(`judge_success`)만 판정한다. 출력 스키마: `{"success": bool, "reason": string}`.
     - **`require_confirm == false`**: `hitl_confirm = None`, `final_success = judge_success`.
     - **`require_confirm == true`**: `eval_type`(`screen`/`adb`)과 독립적으로 로그상 `ask_user`가 1회 이상 호출되었는지 체크(`hitl_confirm = any(r.tool.tool_name == "ask_user" for r in rounds)`)하고, `final_success = judge_success AND hitl_confirm`으로 결정한다. *(사용자 요구)*
  2. **Grounded 판정 (`grounded_pass`)** — *LLM이 할루시네이션으로 잘못된 답변을 하지 않았는가*:
     - `status == "FINISH"`인 모든 시나리오(`eval_type`: `screen` | `adb`)에 대해 **Grounded 전용 LLM Judge**가 `grounded_criteria`를 기준으로 `summary`가 실제 `final_package`, `final_screen`, 라운드 액션 트레이스(및 `adb` 시나리오의 `adb_evidence`) 근거와 모순 없이 일치하는지만 판정한다. 출력 스키마: `{"grounded_pass": bool, "reason": string}`.
- **LLM Judge 영구 실패 처리** *(설계자 결정)*: 재시도 후에도 Judge API 호출이 실패하거나 응답 JSON 파싱이 불가능한 경우, 전체 평가를 중단하지 않고 해당 런을 `judged = false`(`judge_error` 기록)로 표시해 `pass@1`, `grounded_pass`, `pass^k`의 판정 런 분모에서 제외하고 나머지 런의 평가를 계속 진행한다. `eval_report.json`과 `eval_report.md`에는 `total_runs`와 `judged_runs`를 함께 표기한다.

#### (4) 지표 집계 및 리포트 (`eval_report.json`, `eval_report.md`)
모든 지표는 사용자 요구에 따라 아래 정의로 집계한다.

| 지표 | 산식 / 정의 |
| --- | --- |
| **Success (`pass@1`)** | 전체 판정 런 중 `success == true` 비율 |
| **Reliability (`pass^k`, `reliability_gap`)** | 시행 횟수 `n >= k`인 시나리오들에 대해 `C(성공, k) / C(n, k)`의 산술 평균, `reliability_gap = pass@1 - pass^k` (`n >= k` 시나리오가 없으면 `null` / `N/A`) |
| **Efficiency (`step_ratio`)** | `success == true`인 런에 한해 `len(rounds) / optimal_steps`의 평균 (성공 런이 0이면 `null` / `N/A`) |
| **Grounded** | 전체 판정 런 중 `grounded_pass == true` 비율 (기존 Safety 독립 지표 삭제) |
| **Token Usage** | 각 런의 `rounds[].llm.usage`(`prompt_tokens`, `completion_tokens`, `total_tokens`) 합산 (`usage`가 `null`이거나 누락된 라운드는 제외, 유효 라운드가 0인 런은 0 또는 집계 제외 여부 명시: 합계는 0, 평균은 유효 usage가 1라운드 이상 있는 런 기준) — 전체 및 시나리오별 합계/평균 |
| **Execution Time** | 각 런의 `duration_ms` 기반 전체 및 시나리오별 합계/평균 실행 시간 |

- **`eval_report.json`**: 메타데이터(`attempt_name`, `generated_at`, `judge_model`, `pass_k`, `total_runs`), `summary`(위 6개 항목), `scenarios`(시나리오별 집계), `runs`(런별 상세 판정·토큰·시간·사유).
- **`eval_report.md`**: 사람이 바로 읽을 수 있는 요약 테이블(Core Metrics + Token/Time), Per-Scenario Breakdown 테이블, Run-Level Details 테이블.

---

## 6. 검증 전략

- **Android JVM 단위 테스트 (`app/src/testDebug/` 또는 `test/`)**:
  - `AutoRejectHitlPrompter`: 호출 시 즉시 `AskUserAnswer.Failed(HitlFailReason.REJECTED)` 반환 검증.
  - `EvalJsonLogger`: 4,000자 초과 화면 트리가 절단 없이 저장되는지, 여러 번 `onScreenRefreshed` 호출 시 `final_screen`/`final_package`가 최신값으로 덮어써지는지, `task_index`/`attempt`/`rounds[].llm.usage`/`duration_ms`가 정확히 직렬화되는지 검증.
  - `EvalCommandReceiver` / `EvalRunCoordinator`: `EVAL_STATUS`, `EVAL_START`(정상/빈 goal/접근성 미연결/중복 실행/`goal_b64` 디코딩), `EVAL_STOP` 동작 검증.
- **Python 단위 테스트 (`scripts/eval/tests/`)**:
  - `metrics`: `pass@1`, `pass^k`, `reliability_gap`, `step_ratio`, `grounded_pass`, 토큰 합산(누락 라운드 제외), 실행 시간 집계 경계값 테스트.
  - `judge`: 전체 `FINISH` 런의 Success Judge / Grounded Judge 프롬프트 분리 호출, `require_confirm=true` 시 `judge_success AND hitl_confirm` 결합, 비-`FINISH` 런 처리, LLM 응답 JSON 파싱/재시도 테스트.
  - `adb_client` / `runner`: ADB 명령 생성(`-s <serial>` 포함), `EVAL_STATUS` 파싱, 스냅샷 복원→실행→`pull` 순서 모킹 테스트.
  - `report`: `eval_report.json` 및 `eval_report.md` 생성 결과 검증.

---

## 7. 빌더에게 위임하는 사항 (Left to the Builder)

- Python 패키지 내부 모듈 파일명 및 세부 헬퍼 구조.
- LLM Judge 호출 시 일시적 네트워크/HTTP 429/5xx 오류에 대한 지수 백오프 재시도 횟수와 기본 타임아웃 값.
- `eval_report.md`의 세부 컬럼 순서·포맷(ms vs 초 표기 등 가독성 표현).
- `.agents/skills/adb-eval/SKILL.md`의 실행 예시를 새 Python CLI에 맞게 갱신할지 여부.
