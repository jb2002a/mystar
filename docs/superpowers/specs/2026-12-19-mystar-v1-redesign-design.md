# MyStar Agent V1 아키텍처 재설계

- **날짜**: 2026-12-19
- **범위 크기**: 프로젝트 (2단계 중 1단계 — Android 앱 전체 아키텍처 재작성)
- **상태**: 초안 (사용자 승인 대기)

---

## 1. 목적 및 배경

MyStar Agent는 **포트폴리오 프로젝트**로 구축된 Android 접근성(Accessibility) 기반 ReAct 폰 에이전트입니다. 자연어 목표(음성 또는 텍스트)가 주어지면 LLM이 Android Accessibility 트리를 통해 화면을 관찰하고 UI 액션을 실행해 목표를 달성하며, 장기적으로는 시나리오 평가를 수행하고 작업 성공률을 반복적으로 개선하는 것을 목표로 합니다.

현재 코드베이스(Kotlin 약 25개 파일, 약 4,900줄)는 바이브 코딩으로 작성되었습니다. 전역 싱글톤(`AgentAccessibilityService.instance`, `ReactAgent.shared`, `ToolRegistry`, `ServiceStatus`, `LangSmithClient.shared`)이 UI, 접근성, ReAct 오케스트레이션, 트레이싱, 평가를 한데 얽어 놓고 있습니다. 이전 리팩터링 시도는 스펙을 작성자가 직접 소유한 것이 아니라 LLM이 임의로 만들어 낸 탓에 롤백(`ce4ece3`)되었습니다.

이번 재설계는 **핵심 에이전트 동작 개념**(단일 ReAct 루프, 접근성 트리 관찰, 7개 도구, HITL 확인, 음성 입출력, 트레이싱)은 유지하되, 모든 모듈 경계·의존성·데이터 흐름이 투명하고 단순하며 작성자가 온전히 이해·소유할 수 있도록 **작성자 본인의 8개 패키지 멘탈 모델**을 중심으로 Android 앱을 **처음부터 다시 구축**합니다.

### 2단계 분리
평가 파이프라인(러너, JSON 스키마, 채점 방식)은 아직 결정되지 않았으므로, 재설계를 두 개의 독립 프로젝트로 명확히 분리합니다.
- **1단계 (본 설계)**: **Android 앱** 전체 재설계 및 클린 재작성. 레거시 평가 코드를 제거하고, `eval/` 패키지는 2단계를 위한 깔끔한 훅(`core`의 `AgentRunLogger` 인터페이스 및 `AppContainer` 배선)만 남긴 채 비워 둡니다.
- **2단계 (추후 별도 브레인스토밍)**: 평가 파이프라인(`eval/` 패키지, ADB 러너, 결과 JSON 스키마, 채점 스크립트) 재설계.

---

## 2. 목표, 비목표, 안티골

### 목표 (Goals)
- 단일 `:app` Gradle 모듈 안에서 Android 앱을 **명시적인 8개 패키지**로 깔끔하게 재구현합니다.
- 모든 핵심 기능을 유지합니다:
  - 동시성 가드와 중지/취소 제어를 갖춘 단일 ReAct 루프(`reason → act → stabilize → observe`).
  - 7개 도구: `open_app`, `tap_node`, `input_text`, `back`, `scroll`, `ask_user`, `finish`.
  - 접근성 트리 추출(압축 및 원본 모드), 노드 ID 매핑, UI 안정화 대기, 디버그 노드 박스 오버레이(`TreeBoxOverlay`).
  - `ephemeral`(단일 턴 화면 주입) 및 `accumulate`(히스토리 누적) 전략을 지원하는 메시지/히스토리 관리.
  - 음성 입력(STT), TTS(`finish` 요약 및 `ask_user` 질문), `MicForegroundService`, HITL 승인 오버레이(`HitlOverlayHost`, 거절 우선 음성 파싱이 적용된 `HitlSpeechRecognizer`).
  - 관측 가능성(observability): LangSmith 원격 트레이싱, 로컬 JSON 실행 로깅, UI/Logcat 로그 스트리밍.
- 흩어진 전역 싱글톤을 제거하고 단일 `AppContainer`에서의 명시적 생성자 배선으로 대체합니다.
- LLM 계층을 **GPT / OpenAI Chat Completions API 전용**으로 단순화합니다.
- 미사용/폐기 코드(`GeminiNativeClient`, `WebSearchClient`, 레거시 `Eval*` 클래스, 미추적 `spec/SPEC-agent-core.md`)를 깔끔하게 제거합니다.

### 비목표 (Non-Goals — 1단계)
- 핵심 에이전트 알고리즘 변경(VLM/스크린샷 입력, Planner/Executor 분리, 병렬 도구 호출, 프롬프트/성공률 튜닝 제외).
- 2단계 평가 파이프라인(`eval/` 러너, ADB 브로드캐스트 리시버, Python 채점 스크립트) 설계 또는 구현.
- 멀티 모듈 Gradle 아키텍처 또는 DI 프레임워크(Hilt/Koin) 도입.

### 안티골 (Anti-Goals)
- **소유되지 않았거나 불투명한 아키텍처**: 모든 모듈 경계와 인터페이스는 테스트 가능성, 의존성 역전(dependency inversion), 2단계 확장성 등 작성자가 승인한 명확한 이유가 있어야 하며, 불필요한 보일러플레이트나 LLM이 강요한 스펙은 배제합니다.
- **제자리 어댑터 누적**: 새 패키지가 연결된 뒤에는 레거시 바이브 코딩 파일이나 호환성 심(shim)을 남겨 두지 않습니다.

---

## 3. 제약 사항

- **플랫폼 및 스택**: Kotlin 2.0.21 (JVM 17), Android `compileSdk = 35`, `minSdk = 24`, `targetSdk = 35`, Jetpack Compose Material 3, OkHttp, `kotlinx-serialization-json`, `kotlinx-coroutines-android`.
- **Gradle 구조**: 단일 `:app` 모듈.
- **시크릿 및 설정**: `local.properties`에서 `BuildConfig`로 읽어들임(`LLM_API_KEY`, `LLM_BASE_URL`, `LLM_MODEL`, `LLM_REASONING_EFFORT`, `LANGSMITH_API_KEY`, `LANGSMITH_PROJECT`, `LANGSMITH_ENDPOINT`). 미사용 `LLM_PROVIDER` 및 `WEB_SEARCH_API_KEY` 필드는 `app/build.gradle.kts`에서 제거할 수 있습니다.
- **Android 매니페스트**: `MainActivity`, `MicForegroundService`, `AgentAccessibilityService`를 `ui/` 및 `service/` 패키지로 이동함에 따라 `app/src/main/AndroidManifest.xml`을 업데이트하고, `AppContainer`를 보유하는 커스텀 `Application` 클래스(`MyStarApplication`)를 등록하며, `app/src/debug/AndroidManifest.xml`의 `EvalCommandReceiver` 항목을 제거해야 합니다. 참고: `AgentAccessibilityService`의 패키지 경로가 바뀌므로 기기/AVD의 Android 접근성 설정에서 서비스를 한 번 다시 활성화해야 합니다.

---

## 4. 검토한 접근 방식

| 접근 방식 | 요약 | 트레이드오프 |
|---|---|---|
| **1. 상향식(Bottom-Up) 클린 재작성 (채택)** | 말단 의존성부터 새 패키지를 순서대로 깔끔하게 구축(`service` → `tree` → `tool` → `llm` → `core` → `logging` → `ui` + `AppContainer`)하고, 각 패키지를 Gradle 빌드와 순수 로직 단위 테스트로 검증한 뒤 `ui`/`AppContainer` 연결 시 레거시 파일을 제거합니다. | **장점**: 작성자가 응집력 있는 패키지를 하나씩 검토하고 온전히 소유할 수 있음. 레거시 오염이 전혀 없고 최종 코드가 가장 깔끔함. **단점**: 전체 E2E 에뮬레이터 실행은 마지막 배선 단계에서 이루어짐. |
| **2. 수직 슬라이스(Vertical Slice) E2E 우선** | 레거시 코드를 먼저 삭제하고 8개 패키지 전체에 최소 뼈대를 세워 단일 도구 E2E 흐름을 만든 다음, 나머지 도구·압축·HITL·음성·로깅을 점진적으로 채워 넣습니다. | **장점**: 에뮬레이터에서 빠른 E2E 피드백 확보. **단점**: 각 패키지를 여러 번 다시 열게 되어 패키지 단위 명확성이 떨어짐. |
| **3. 제자리 점진적 리팩터링** | 레거시 앱을 계속 실행 가능한 상태로 유지하면서 임시 어댑터를 통해 기존 파일에서 조각을 조금씩 추출합니다. | **장점**: 모든 커밋에서 앱이 실행됨. **단점**: 처음부터 깔끔하게 재작성한다는 목표와 직접 충돌하며, 임시 심이 노이즈와 인지 부하를 키움. |

**결정**: 매 단계에서 코드 명확성과 개인 소유도를 극대화하기 위해 사용자가 **접근 방식 1 (상향식 클린 재작성)**을 선택했습니다.

---

## 5. 아키텍처 및 모듈 설계

### 5.1 패키지 맵 (사용자 결정)

```text
com.mystar.agent
├── MyStarApplication.kt  (AppContainer를 보유하는 Application 하위 클래스)
├── AppContainer.kt       (단일 명시적 생성자 배선 조합 루트)
├── service/              AgentAccessibilityService (view/act를 위한 얇은 OS 브리지)
├── tree/                 UI 트리 순회, 압축, 노드 맵, 스냅샷, UI 안정화 대기
├── tool/                 7개 도구 스키마 및 실행(ask_user, finish 포함), AppCatalog
├── llm/                  ChatMessage 모델, 시스템 프롬프트, 히스토리 전략, OpenAI Chat Completions HTTP 클라이언트(직렬화·파싱)
├── core/                 ReAct 메인 루프, 실행 설정/결과, 중지 제어, AgentRunLogger 인터페이스
├── logging/              AgentRunLogger 구현체(LangSmith, 로컬 JSON, UI/Logcat 스트림)
├── ui/                   MainActivity, STT, TTS, MicForegroundService, HitlOverlayHost, HitlSpeechRecognizer, TreeBoxOverlay
└── eval/                 2단계를 위해 비워 둔 예약 패키지
```

### 5.2 의존성 규칙 및 6개 경계 인터페이스 (사용자 결정)

순수 Kotlin 로직(`core`, `llm` 메시지/히스토리/파싱, `tool` 디스패치/`ask_user`)을 모킹 프레임워크 없이 JVM에서 빠르고 쉽게 단위 테스트하고, 2단계 `eval/`에서 구현체를 깔끔하게 교체할 수 있도록 **6개의 패키지 경계**만 얇은 인터페이스로 모델링합니다.

| 경계 | 인터페이스 | 프로덕션 구현체 | 목적 |
|---|---|---|---|
| `core` ↔ `logging` | `AgentRunLogger` (`core/` 소속) | `CompositeAgentLogger`, `LangSmithLogger`, `LocalJsonLogger`, `UiLogStream` (`logging/` 소속) | `core`를 트레이싱 구현 세부사항으로부터 격리하고, 중복 DTO 변환 없이 `core`/하위 DTO를 그대로 전달하면서 테스트 및 2단계 eval 로거 교체 가능 (`core`는 `logging` 미참조, `logging → core`) |
| `core` ↔ `llm` | `LlmClient` (`llm/` 소속) | `OpenAiClient` (`llm/` 소속) | 네트워크/API 호출 없이 `core/` JVM 테스트에서 Fake LLM 응답 주입 가능 |
| `core` ↔ `tree` | `ScreenTreeProvider` (`tree/` 소속) | `AccessibilityScreenTreeProvider` (`tree/` 소속) | Android OS 없이 `core/` JVM 테스트에서 Fake 화면 스냅샷 주입 가능 |
| `core` ↔ `tool` | `ToolRunner` (`tool/` 소속) | `DeviceToolRunner` (`tool/` 소속) | Android OS 없이 `core/` JVM 테스트에서 Fake 도구 실행 주입 가능 |
| `core` ↔ `tool` | `AppCatalog` (`tool/` 소속) | `AndroidAppCatalog` (`tool/` 소속) | `Context` 없이 `core/` JVM 테스트에서 Fake 설치 앱 목록 주입 가능 |
| `tool` ↔ `ui` | `HitlPrompter` (`tool/` 소속) | `OverlayHitlPrompter` (`ui/` 소속) | `tool/` 수정 없이 `ask_user` 단위 테스트 및 2단계 자동 승인 교체 가능 (`ui → tool`) |

`tree/`와 `tool/`의 프로덕션 구현체 내부에서는 Android `AccessibilityNodeInfo`와 제스처 API를 직접 다루므로, 별도의 `ToolView`/`ToolAct` 래퍼 인터페이스 없이 `AgentAccessibilityService`를 **직접** 주입합니다.

```text
AppContainer (배선)
 ├──▶ service   (말단: 얇은 Android AccessibilityService 수명주기 및 저수준 OS API)
 ├──▶ tree      ──▶ service (ScreenTreeProvider 인터페이스 노출)
 ├──▶ tool      ──▶ service, tree (ToolRunner, AppCatalog, HitlPrompter 인터페이스 노출)
 ├──▶ llm       ──▶ tool (LlmClient 인터페이스, ChatMessage/히스토리 및 LlmToolCall / LlmToolResponse 노출)
 ├──▶ core      ──▶ llm (LlmClient), tree (ScreenTreeProvider), tool (ToolRunner, AppCatalog) — AgentRunLogger 인터페이스 노출; ui, logging 미참조
 ├──▶ logging   ──▶ core (AgentRunLogger 구현체들)
 └──▶ ui        ──▶ core (실행/중지 트리거), logging (UI 로그 스트림 구독), service (연결 상태), tool (HitlPrompter 구현), tree (TreeBoxOverlay 바운딩 박스)
```

#### 오류 처리 기준 및 경계 인터페이스 계약 (사용자 결정)

- **오류 처리 기준**:
  - 루프를 더 이상 진행할 수 없는 인프라/계약 오류(접근성 서비스 끊김, LLM 네트워크·API·파싱 오류 및 tool call 누락) → **예외(`Exception`) throw**, `core`에서 일괄 처리.
  - 루프 안에서 흔히 발생하고 처리 후 계속 진행해야 하는 분기(도구 실행 실패, 루트 노드가 비어 있는 화면) → **반환값**으로 표현.

1. **`tree/` — `ScreenTreeProvider`**
   ```kotlin
   enum class TreeMode { COMPRESSED, RAW }

   data class ScreenSnapshot(
       val text: String,
       val nodes: Map<Int, NodeTarget>,
       val packageName: String?,
       val mode: TreeMode,
   )

   interface ScreenTreeProvider {
       // 접근성 서비스 끊김 시 예외 throw / 루트 노드가 비어 있으면 빈 ScreenSnapshot 반환
       fun capture(mode: TreeMode): ScreenSnapshot
       suspend fun waitForStable()
   }
   ```

2. **`tool/` — `ToolRunner`, `AppCatalog` & `HitlPrompter`**
   ```kotlin
   sealed interface ToolResult {
       val output: String
       data class Success(override val output: String) : ToolResult
       data class Failed(override val output: String) : ToolResult
       data class Stop(override val output: String, val reason: StopReason) : ToolResult
   }

   sealed interface StopReason {
       data class Finished(val summary: String) : StopReason
       data class Aborted(val reason: String) : StopReason
   }

   interface ToolRunner {
       // core가 최신 ScreenSnapshot을 보유하고 name, argumentsJson과 함께 인자로 전달 (ToolRunner는 stateless 유지)
       suspend fun execute(name: String, argumentsJson: String, snapshot: ScreenSnapshot): ToolResult
   }

   fun interface AppCatalog {
       // 라운드 1 LLM 컨텍스트 1회 주입용 설치 앱 목록 (프로덕션 구현체: AndroidAppCatalog)
       fun buildCatalog(): String
   }

   enum class HitlFailReason { REJECTED, TIMEOUT, CANCELLED }

   sealed interface AskUserAnswer {
       data class Success(val reason: String = "approved") : AskUserAnswer
       data class Failed(val reason: HitlFailReason) : AskUserAnswer
   }

   interface HitlPrompter {
       // 타임아웃은 구현체(OverlayHitlPrompter) 생성자 설정값으로 내부 관리
       suspend fun ask(question: String): AskUserAnswer
   }
   ```

3. **`llm/` — `LlmClient`**
   ```kotlin
   data class TokenUsage(
       val promptTokens: Int,
       val completionTokens: Int,
       val totalTokens: Int,
   )

   data class LlmToolCall(
       val id: String,
       val name: String,
       val argumentsJson: String,
   )

   data class LlmToolResponse(
       val toolCall: LlmToolCall, // 일반 텍스트만 응답 시 LlmException throw → non-null 보장
       val assistantContent: String?,
       val usage: TokenUsage?,
   )

   interface LlmClient {
       // 7개 ToolDefinition은 OpenAiClient가 tool/에서 참조
       // 네트워크·API·파싱 오류 및 tool call 누락 시 LlmException throw
       suspend fun send(messages: List<ChatMessage>): LlmToolResponse
   }
   ```

4. **`core/` — `AgentRunLogger`** *(구현체는 `logging/`)*
   ```kotlin
   enum class RunStatus { FINISH, MAX_ROUNDS, LLM_FAILURE, ASK_USER_ABORT, CANCELLED, ERROR }

   interface AgentRunLogger {
       fun onRunStarted(goal: String, config: AgentRunConfig) {}
       fun onRoundStarted(round: Int) {}
       fun onLlmStarted(round: Int) {}
       fun onLlmFinished(round: Int, response: LlmToolResponse, durationMs: Long) {}
       fun onToolStarted(round: Int, call: LlmToolCall) {}
       fun onToolFinished(round: Int, call: LlmToolCall, result: ToolResult, durationMs: Long) {}
       fun onScreenRefreshed(round: Int, snapshot: ScreenSnapshot) {}
       fun onRunFinished(status: RunStatus, summary: String?, errorMessage: String?) {}
       fun onLog(message: String) {}
   }
   ```

### 5.3 의존성 배선 및 서비스 수명주기 (사용자 결정)

- **DI 라이브러리 미사용**: 전체 객체 그래프를 한 파일에서 바로 읽을 수 있도록 `AppContainer`가 모든 컴포넌트를 생성자 인자로 명시적으로 조립합니다.
- **AccessibilityService 연결**: Android OS가 `AgentAccessibilityService`를 직접 인스턴스화하므로, 서비스는 `onServiceConnected()`에서 `AppContainer`에 스스로 등록하고 `onDestroy()` / `onUnbind()`에서 해제합니다.
  - `AppContainer`는 접근성 연결 상태를 `StateFlow<Boolean>`(또는 동등한 관측 가능 상태)으로 노출하여 기존 전역 `ServiceStatus` 싱글톤을 대체합니다.
  - `tree/`와 `tool/`은 `AppContainer`로부터 서비스 제공자 또는 연결된 `AgentAccessibilityService` 참조를 전달받으며, 서비스가 끊긴 경우 명확한 오류 메시지와 함께 안전하게 실패합니다.

### 5.4 패키지별 상세 명세

#### 1. `service/` — 얇은 접근성 서비스
- **책임**: Android `AccessibilityService` 수명주기와 얇은 저수준 OS 접근만 담당합니다(기존 1,068줄 모놀리스를 집중된 서비스로 축소).
- **`tree/` 및 `tool/`에 직접 제공**:
  - 현재 루트 노드(`rootInActiveWindow`), 활성 패키지명, 디스플레이 메트릭, 윈도우 목록(오버레이/트리에 필요한 경우).
  - 저수준 액션: `dispatchGesture`(탭/스와이프), `performGlobalAction`(뒤로/홈), `startActivity`(앱 실행), 노드 포커스/텍스트 입력 헬퍼.
  - `tree/`의 화면 트리 추출 및 UI 안정화 지문 폴링에 필요한 현재 루트(`rootInActiveWindow`)와 디스플레이 메트릭 조회. *(참고: UI 안정화는 `onAccessibilityEvent` 타임스탬프가 아닌 트리 지문 폴링으로 판정한다.)*
  - `TreeBoxOverlay`와 `HitlOverlayHost`(`TYPE_ACCESSIBILITY_OVERLAY`)를 위한 오버레이 `WindowManager` 컨텍스트.
- **포함하지 않는 것**: 트리 압축 휴리스틱, 노드 ID 레지스트리, 도구 디스패치, ReAct 로직.

#### 2. `tree/` — UI 트리 및 UI 안정화
- **책임**: 현재 화면을 관찰하고 표현하는 모든 작업(트리 추출 + UI 안정화 대기).
- **핵심 동작**:
  - `service`에서 얻은 `AccessibilityNodeInfo`를 순회하고, 스냅샷별 안정적인 정수 노드 ID(`bounds`/노드 정보를 담은 `Map<Int, NodeTarget>`)를 부여하며 노드를 안전하게 `recycle`합니다.
  - 두 가지 표현을 렌더링합니다: `TreeMode.COMPRESSED`(LLM 토큰 효율을 위해 상호작용/정보 노드 중심으로 가지치기한 트리)와 `TreeMode.RAW`(전체 원본 트리). 두 모드 모두 ID가 부여된 노드를 `nodes: Map<Int, NodeTarget>`에 담습니다.
  - 렌더링된 트리 텍스트, 활성 패키지명, 디버그 오버레이(`ui/TreeBoxOverlay`) 및 `tap_node` / `input_text` / `scroll`용 노드 조회 테이블(`nodes`)을 담은 `ScreenSnapshot`을 반환합니다. 접근성 서비스가 끊겼으면 예외를 던지고, 루트 노드가 비어 있으면 빈 `ScreenSnapshot`을 반환합니다.
  - **UI 안정화 (`waitForStable()`)**: UI를 변경한 액션 이후, `core`가 다음 화면을 캡처하기 전에 `ScreenTreeBuilder.buildSettleSnapshot()`으로 가시성·화면 내·유의미 노드·`ProgressBar` 기반 지문(`SettleSnapshot`)을 생성하고 `AccessibilityScreenTreeProvider.waitForStable()`이 `UiStabilizer`를 통해 이를 폴링합니다(`pollIntervalMs = 200ms`, `matchCount = 4`, `hardTimeoutMs = 15,000ms`). 루트가 `null`이거나 `meaningfulCount == 0` 또는 `hasProgress == true`일 때는 `streak`을 리셋하고 계속 대기하며, 동일 지문이 `matchCount`회 연속 일치하면 `QUIET`, `hardTimeoutMs`에 도달하면 `HARD_TIMEOUT`을 반환합니다.

#### 3. `tool/` — 도구 정의 및 실행
- **책임**: LLM이 호출 가능한 7개 도구(스키마 + 실행)와 설치된 앱 카탈로그 조회(`AppCatalog` 인터페이스 + `AndroidAppCatalog` 구현체).
- **7개 도구 (기존 이름, 파라미터, 결과 의미 유지)**:
  1. `open_app(app_name, reason)` — `AppCatalog`(PackageManager 런처 쿼리)로 앱을 찾아 실행합니다.
  2. `tap_node(node_id, reason)` — `core`로부터 전달받은 최신 `ScreenSnapshot`에서 `node_id`를 조회해 클릭/탭합니다.
  3. `input_text(node_id, text, reason)` — 노드에 포커스를 주고 텍스트를 입력합니다(`ACTION_SET_TEXT` / 폴백).
  4. `back(reason)` — `GLOBAL_ACTION_BACK`을 수행합니다.
  5. `scroll(direction, node_id?, reason)` — 대상 노드 또는 화면을 스크롤합니다(`up`/`down`/`left`/`right`).
  6. `ask_user(question, reason)` — `HitlPrompter.ask(question)` 인터페이스(프로덕션에서는 `ui/`의 `OverlayHitlPrompter`가 내부 타임아웃 설정(기본 15초)과 함께 `HitlOverlayHost`, `TtsHelper`, `HitlSpeechRecognizer`를 사용해 구현)에 위임합니다. `"안 보내"`가 `"보내"`로 오인되지 않도록 **거절 우선 키워드 우선순위(rejection-first keyword priority)**로 음성을 파싱합니다. `AskUserAnswer.Success` / `Failed(REJECTED | TIMEOUT | CANCELLED)`를 받아 `CANCELLED`일 때는 `ToolResult.Stop(output, StopReason.Aborted(...))`로, 그 외에는 `ToolResult.Success(...)` / `Failed`로 변환합니다(대기 중 UI가 변할 수 있으므로 성공 시에도 `core`가 안정화 후 재캡처합니다).
  7. `finish(summary, reason)` — 완료 요약(비어 있으면 `"작업을 마쳤습니다."` 기본값)을 담아 `ToolResult.Stop(output, StopReason.Finished(summary))`로 반환해 `core`에 루프 정상 종료를 알립니다.

#### 4. `llm/` — 프롬프트·대화 히스토리 및 OpenAI HTTP 클라이언트
- **책임**: LLM에 전달되는 프롬프트/컨텍스트 관리와 OpenAI Chat Completions API HTTP 통신을 단일 패키지로 통합합니다(GPT 전용; `GeminiNativeClient` 제거).
- **데이터 모델 & 파일 구성**:
  - `LlmModels.kt`: `LlmClient` 인터페이스, 특정 제공자에 종속되지 않는 `ChatMessage` sealed 계층(`System`, `User`, `Assistant(content, toolCallId, toolName, argumentsJson)`, `ToolResult(toolCallId, name, content)`), `ScreenHistoryMode`, `LlmConfig`, `LlmToolCall`, `LlmToolResponse`, `TokenUsage`, `LlmException`.
  - `SystemPrompt.kt`: 시스템 프롬프트 구성(기존 한국어/폰 에이전트 ReAct 지침 및 HITL 안전 규칙 유지).
  - `ConversationHistory.kt`: 영구 대화 히스토리(`[System, Goal(User), Assistant/ToolResult...]`) 관리, 1라운드 설치 앱 카탈로그 1회성 주입(영구 히스토리에 누적하지 않음), 두 가지 `ScreenHistoryMode` 전략 지원:
    - `EPHEMERAL` (기본값): 영구 `ToolResult` 메시지에 저장하지 않고 각 LLM 요청의 끝에 `latestScreen`을 임시 컨텍스트로 주입.
    - `ACCUMULATE`: 영구 히스토리의 각 `ToolResult` 메시지에 `latestScreen`을 직접 포함.
  - `OpenAiCodec.kt`: `tool/`에서 참조한 7개 `ToolDefinition`과 입력 `List<ChatMessage>`(및 선택적 `reasoning_effort`)을 OpenAI Chat Completions JSON 요청으로 직렬화하고, 응답을 `LlmToolResponse(toolCall, assistantContent, usage)`로 파싱하는 순수 Kotlin 코덱(파싱 오류 또는 tool call 없는 일반 텍스트 응답 시 `LlmException` throw).
  - `OpenAiClient.kt`: `LlmClient` 구현체. `send()` 내부 설정 검증(`LLM_API_KEY`, `LLM_BASE_URL`, `LLM_MODEL`), OkHttp HTTP 요청 실행(코루틴 취소 시 요청 취소 가능), 설정/HTTP/네트워크 오류 시 `LlmException` throw.

#### 5. `core/` — ReAct 오케스트레이션 및 `AgentRunLogger` 계약
- **책임**: 메인 ReAct 루프(`reason → act → stabilize → observe`), 실행 수명주기, 동시성 가드, 취소/중지 제어, `AgentRunLogger` 인터페이스 정의.
  - 도구 결과 처리는 `ToolResult.Success` / `Failed` / `Stop` 타입을 유지하되, 메인 루프에서는 `Success`와 `Failed`를 단일 분기로 합쳐 `capture()` → `onScreenRefreshed()` → `appendTurn()`을 공통 수행합니다(`waitForStable()`은 `ask_user`를 포함한 `Success`에서만 실행).
- **앱 카탈로그 연동**: `core`는 `AppCatalog` 인터페이스를 직접 주입받아 루프 1라운드에서만 `buildCatalog()`를 호출해 `ConversationHistory`에 1회성으로 전달합니다(`AppContainer`에서 `AndroidAppCatalog` 연결, JVM 테스트에서 Fake `AppCatalog` 주입). `ToolRunner`는 도구 실행(`execute`)만 담당합니다.
- **관측 가능성 연동**:
  - `core.AgentRunLogger` 인터페이스를 통해 실행 수명주기 이벤트를 발행합니다(`core`는 `logging/`을 참조하지 않음).
  - 옵서버 예외(`CancellationException` 제외)는 포획·격리하여 로깅 실패가 에이전트 실행을 절대 중단시키지 않도록 합니다.
- **실행 제어 및 설정**:
  - `AgentRunConfig(treeMode = TreeMode.COMPRESSED, screenHistoryMode = ScreenHistoryMode.EPHEMERAL, maxRounds = 20)`로 실행별 동작을 제어합니다. *(어시스턴트 판단: 1단계에서 `MainActivity`는 기본값 `COMPRESSED` + `EPHEMERAL`을 사용하며, 비기본 모드 `RAW`와 `ACCUMULATE`는 JVM 단위 테스트로 검증하고 추가 UI/BuildConfig 스위치 없이 2단계 `eval/`에서 오버라이드할 수 있도록 노출만 합니다.)*
  - 동시 실행 방지(`AtomicBoolean` 가드).
  - `requestStop()`은 실행 중인 코루틴을 깔끔하게 취소하며, `NonCancellable` `finally` 블록을 통해 `onRunFinished(status, summary, errorMessage)`가 최종 상태(`FINISH`, `MAX_ROUNDS`, `LLM_FAILURE`, `ASK_USER_ABORT`, `CANCELLED`, `ERROR`) 및 `finish` 요약과 함께 항상 호출되도록 보장합니다.
  - 사전 조건 검사(`empty_goal`, `accessibility_disconnected`)는 로깅된 실행을 시작하기 전에 빠르게 실패 처리합니다.

#### 6. `logging/` — 관측 가능성 구현체
- **책임**: `core.AgentRunLogger` 인터페이스의 모든 로깅/트레이싱 구현체를 소유합니다(`logging → core`).
- **구현체**:
  - `CompositeAgentLogger`: 등록된 모든 로거에 이벤트를 팬아웃(fan-out).
  - `LangSmithLogger`: 실행/LLM/도구 스팬을 LangSmith API로 전송(`BuildConfig` 기반 활성화 체크 및 페이로드 절단 포함).
  - `LocalJsonLogger`: 실행별 JSON 트레이스 파일을 앱 전용 저장소(`filesDir/runs/`)에 기록. *(정식 평가 JSON 스키마는 2단계에서 확정.)*
  - `UiLogStream`: `MainActivity`가 렌더링할 관측 가능 로그 버퍼(`StateFlow<List<String>>`) 및 Android `Logcat` 출력 유지.

#### 7. `ui/` — 액티비티, 음성 입출력, 오버레이
- **책임**: 사용자에게 보이는 모든 Android UI, 오버레이, 음성 하드웨어 컴포넌트.
- **구성 요소**:
  - `MainActivity` (Jetpack Compose): 접근성 연결 상태, 오버레이 토글, 마이크 권한, 목표 입력(음성 STT + 텍스트 입력), 시작/중지 제어, `UiLogStream` 실시간 로그 뷰어.
  - `TtsHelper`: `finish` 요약(`AgentRunLogger.onRunFinished(RunStatus.FINISH, summary, ...)` 수신 시) 및 `ask_user` 질문을 음성으로 재생(HITL 마이크 시작 전에 TTS 완료까지 대기).
  - `MicForegroundService`: Android 14+에서 백그라운드/오버레이 음성 인식에 필요한 포그라운드 마이크 서비스.
  - `HitlOverlayHost` & `HitlSpeechRecognizer`: 다른 앱 위에 승인 오버레이를 표시하고 음성 수락/거절 또는 버튼 탭을 입력받아 `AskUserAnswer` 반환.
  - `TreeBoxOverlay`: 디버그 오버레이 토글이 켜졌을 때 `AgentRunLogger.onScreenRefreshed`로 전달받은 `ScreenSnapshot` 바운딩 박스를 `service`의 오버레이 `WindowManager` 컨텍스트 위에 그리고, HITL 오버레이가 표시되는 동안에는 일시적으로 숨김.

#### 8. `eval/` — 2단계 예약 패키지
- 1단계에서는 비워 둡니다(패키지 플레이스홀더만 두거나 2단계까지 생략).
- 레거시 `EvalQueueRunner.kt`, `EvalRunStore.kt`, `EvalSet.kt`, `EvalExperimentConfig.kt`, `EvalCommandReceiver.kt` 및 `app/src/debug/AndroidManifest.xml`은 1단계에서 제거합니다.

---

## 6. 검증 전략 (어시스턴트 제안)

- **빌드 및 정적 검증**:
  - `.\gradlew.bat :app:assembleDebug` 및 `.\gradlew.bat :app:lintDebug` 통과.
  - 패키지 의존성 규칙 검증(예: `core/`가 `ui/`와 `logging/`을 import하지 않고, `tool/`이 `ui/`를 import하지 않아 순환 의존성이 없음을 확인, 레거시 전역 싱글톤 제거 확인).
- **JVM 단위 테스트 (순수 Kotlin + Fake 경계 구현체, 모킹 라이브러리 불필요)**:
  - `app/build.gradle.kts` (`testImplementation`)에 JUnit 4 + `kotlinx-coroutines-test` 추가.
  - 6개 경계 인터페이스에 대한 순수 Kotlin Fake를 활용해 핵심 단위 테스트 작성:
    - `tree/`: `UiStabilizer` 지문 연속 일치, 중간 변경 리셋, 빈 화면/`null` 대기, `ProgressBar` 대기, 하드 타임아웃, 취소 전파 및 `ScreenTreeBuilder.buildSettleSnapshot` 단위 테스트(`UiStabilizerTest`).
    - `llm/`: `EPHEMERAL` 대 `ACCUMULATE` 히스토리 구성 및 1라운드 앱 카탈로그 주입(`ConversationHistoryTest`), OpenAI JSON 요청 직렬화·응답 파싱·오류 처리(`OpenAiCodecTest`).
    - `tool/`: `ask_user` 거절 우선 음성 파서, Fake `HitlPrompter`를 통한 타임아웃/취소 처리, 도구 스키마/인자 검증.
    - `core/`: Fake `LlmClient` / `ScreenTreeProvider` / `ToolRunner` / `AppCatalog`를 통한 ReAct 루프 흐름(1라운드 `AppCatalog.buildCatalog()` 1회성 주입 포함), `COMPRESSED`/`RAW` + `EPHEMERAL`/`ACCUMULATE` 설정 전파, 최대 라운드, 중지 취소, 사전 조건 검사, `AgentRunLogger` 예외 격리.
- **실기기 / 에뮬레이터 스모크 테스트**:
  - AVD에 디버그 APK 설치, `AgentAccessibilityService` 활성화 후 `MainActivity`에서 수동 목표 실행(일반 작업, HITL `ask_user` 흐름, 중지 취소, LangSmith/로컬 JSON 로그 검증).

---

## 7. 구현자에게 위임된 결정 사항

- 8개 각 패키지 내부의 세부 파일 분할 및 헬퍼 클래스 이름.
- `tree/` 노드 가지치기 휴리스틱의 내부 구현 세부사항(기존 `AgentAccessibilityService.kt`의 압축/원본 동작 유지).
- `LocalJsonLogger` 내부의 1단계 로컬 JSON 파일 세부 구조(2단계에서 공식 스키마로 대체/확정).
- `MainActivity`의 사소한 Compose 레이아웃 세부사항(예: 1단계 수동 테스트 편의상 마이크 버튼 옆에 간단한 텍스트 입력 필드 추가 여부).
- 1단계 동안 `app/build.gradle.kts`의 `copyEvalSet` Gradle 태스크 유지 또는 제거 여부(제거 후 2단계에서 재추가해도 무방).
