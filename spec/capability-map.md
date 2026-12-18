# Capability Map: MyStar Agent V1 Redesign

- **Source Intent**: `docs/intent/mystar-v1-redesign.md`
- **Architecture Style**: 단일 `:app` Gradle 모듈 내 패키지 단위 모듈 분리 + 단방향 계층 의존성(DAG) + 명시적 생성자 주입(`AppContainer`)

| Module id | Package (`com.mystar.agent.*`) | Responsibility | Depends on |
|---|---|---|---|
| `device-control` | `.device` (+ thin shell `AgentAccessibilityService`) | 접근성 기반 UI 트리 직렬화(압축/Raw)·UI 안정화 대기·제스처/텍스트 입력·앱 실행·설치 앱 목록 조회·기술 디버그 Logcat | — |
| `llm-client` | `.llm` | OpenAI 호환 Chat Completions HTTP 통신·응답/토큰 파싱·프롬프트/메시지 조립·도구 스키마 모델·요청/응답 Logcat | — |
| `agent-core` | `.core` | ReAct 루프·도구 레지스트리 및 실행·HITL(`ask_user`) 계약/음성 파서·실행 이벤트 옵저버 인터페이스(`AgentRunObserver`) | `device-control`, `llm-client` |
| `tracing` | `.tracing` | LangSmith Run API 원격 트레이싱·민감정보 마스킹·로컬 평가 JSON 저장(`files/eval/*.json`, `snapshots/*.json`)·실행 이벤트 Logcat/옵저버 구현체 | `agent-core` |
| `voice-overlay` | `.interaction` (+ thin shell `MicForegroundService`) | TTS 낭독·STT 음성 인식·마이크 포그라운드 서비스·HITL 승인 오버레이·디버그 오버레이(노드 박스/덤프/강제종료) | `device-control`, `agent-core` |
| `eval-harness` | `.eval` (+ `src/debug` `EvalCommandReceiver`) | 골든셋 로더·자동 평가 큐·어블레이션 모드(`TreeMode`, `ScreenHistoryMode`)·`EvalQueue` Logcat 계약·ADB 브로드캐스트 수신기 | `device-control`, `agent-core` |
| `app-shell` | `.app` (+ thin shell `MainActivity`) | 명시적 생성자 주입 조립(`AppContainer`)·프로세스 상태 및 앱 내 최근 로그 버퍼·`MainActivity` Compose UI·안드로이드 진입점 연결 | `device-control`, `llm-client`, `agent-core`, `tracing`, `voice-overlay`, `eval-harness` |

## Build Order

`device-control`, `llm-client` → `agent-core` → `tracing`, `voice-overlay`, `eval-harness` → `app-shell`

## Compatibility Invariants

1. **Android 진입점 클래스명 유지** (기존 AVD 스냅샷 `eval_base` 및 `scripts/run_eval.ps1` 무수정 호환):
   - `com.mystar.agent.AgentAccessibilityService`
   - `com.mystar.agent.MainActivity`
   - `com.mystar.agent.MicForegroundService`
   - `com.mystar.agent.EvalCommandReceiver` (`src/debug`)
2. **외부 계약 유지**:
   - `local.properties` 키 및 `BuildConfig` 필드명
   - ADB 브로드캐스트 `EVAL_START` / `EVAL_STOP` / `EVAL_STATUS` 및 `EvalQueue` Logcat 포맷
   - `files/eval/*.json` 스키마 (`scripts/pull_eval.ps1`, `scripts/eval/` 호환)
