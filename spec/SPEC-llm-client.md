# Spec: `llm-client` — V1

- **Capability Map Module ID**: `llm-client`
- **Package**: `com.mystar.agent.llm`
- **Depends on**: 없음 (최하단 기반 계층)

## Objective

OpenAI 호환 Chat Completions API와의 **HTTP 통신·응답/토큰 파싱·프롬프트/메시지 조립·도구 스키마 모델·요청/응답 Logcat** 책임을 상위 모듈(`tracing`, `agent-core`)과 완전히 분리된 독립 기반 모듈(`llm-client`)로 재구성한다.

- **왜 만드는가**: 현재 `OpenAiChatClient`가 최하단 통신 모듈임에도 `LangSmithClient`(트레이싱), `ToolRegistry.definitions`(도구 레지스트리), `BuildConfig`(전역 빌드 설정)를 직접 import·참조하고 있어 계층 의존성이 역전되어 있다. 또한 442줄짜리 단일 클래스에 HTTP 전송, JSON 직렬화/파싱, LangSmith 페이로드 조립, Logcat 출력이 뒤섞여 있어 책임 경계가 흐리다.
- **사용자/소비자**:
  - `agent-core`: 프롬프트/메시지 조립(`LlmPrompt`), 도구 정의(`ToolDefinition`) 전달, 다음 도구 선택 요청(`OpenAiChatClient.chooseNextTool`), 결과(`LlmResult`, `ToolCall`, `TokenUsage`, `latencyMs`) 소비
  - `tracing`: `LlmPrompt.TEMPERATURE`, `LlmPrompt.systemPromptSha`, `LlmResult`/`TokenUsage` 기반 평가·트레이싱 기록
  - `app-shell`: `BuildConfig.LLM_*` 값을 `LlmConfig`로 묶어 `OpenAiChatClient`에 명시적 생성자 주입
- **핵심 설계 원칙**:
  1. `llm-client`는 `tracing`(`LangSmithClient`), `agent-core`(`ReactAgent`, `ToolRegistry`), `device-control`, `eval-harness`, `voice-overlay`를 전혀 import하지 않는다.
  2. LangSmith 트레이싱에 필요한 관측 데이터(`latencyMs`, `TokenUsage`, `ToolCall`, 오류 메시지)는 `LlmResult`에 담아 반환하고, 실제 트레이싱 기록은 상위 모듈(`agent-core` → `tracing`)이 수행한다.
  3. 설정(`LlmConfig`)과 도구 목록(`List<ToolDefinition>`)은 전역 참조 대신 명시적 매개변수로 주입받는다.
  4. 구현체가 1개뿐인 `OpenAiChatClient`와 `OpenAiResponseParser`에 불필요한 인터페이스를 만들지 않는다.

## Tech Stack

- **Language**: Kotlin 2.0.21 (JVM Target 17)
- **Android SDK**: `compileSdk = 35`, `minSdk = 24`, `targetSdk = 35`
- **HTTP Client**: `com.squareup.okhttp3:okhttp:4.12.0`
- **JSON**: `org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3`
- **Concurrency**: `org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0` (`Dispatchers.IO`, `suspendCancellableCoroutine`, `CancellationException`)
- **DI**: 없음 (명시적 생성자 주입)

## Commands

```powershell
# 디버그 APK 빌드 (컴파일 및 매니페스트 검증)
.\gradlew.bat :app:assembleDebug

# 린트 검사
.\gradlew.bat :app:lintDebug

# 연결된 기기/AVD에 디버그 APK 설치
.\gradlew.bat :app:installDebug
```

## Project Structure

```text
app/src/main/java/com/mystar/agent/llm/
├── LlmModels.kt             → LlmConfig, ToolDefinition, ToolCall, TokenUsage, LlmResult 데이터 모델
├── LlmPrompt.kt             → SYSTEM_PROMPT, TEMPERATURE, systemPromptSha, OpenAI messages 조립 빌더
├── OpenAiResponseParser.kt  → 응답 JSON에서 usage(토큰) 및 tool_calls[0]/assistantMessage 파싱
└── OpenAiChatClient.kt      → OkHttp 기반 Chat Completions HTTP 통신, 요청 JSON 조립, Logcat 청크 출력
```

## Public Boundary Contract (상위 모듈에 제공하는 공개 API)

`llm-client`가 `agent-core`, `tracing`, `app-shell`에 제공하는 경계 계약:

```kotlin
data class LlmConfig(
    val apiKey: String,
    val baseUrl: String,
    val model: String,
    val reasoningEffort: String = "",
    val temperature: Int = LlmPrompt.TEMPERATURE,
) {
    fun configErrorOrNull(): String?
}

data class ToolDefinition(
    val name: String,
    val description: String,
    val parameters: JsonObject,
)

data class ToolCall(
    val name: String,
    val args: JsonObject,
    /** OpenAI tool_calls[].id — 히스토리의 role:tool 메시지와 연결할 때 사용. */
    val id: String = "",
)

data class TokenUsage(
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    /** 응답 usage.total_tokens (reasoning 토큰 포함). 없으면 input+output 합계 폴백. */
    val totalTokens: Int? = null,
)

sealed class LlmResult {
    abstract val usage: TokenUsage
    abstract val latencyMs: Long

    data class Success(
        val toolCall: ToolCall,
        /** 영속 히스토리에 그대로 넣을 assistant message (첫 번째 tool_call만 포함). */
        val assistantMessage: JsonObject,
        override val usage: TokenUsage = TokenUsage(),
        override val latencyMs: Long = 0L,
    ) : LlmResult()

    data class Failure(
        val message: String,
        override val usage: TokenUsage = TokenUsage(),
        override val latencyMs: Long = 0L,
    ) : LlmResult()
}

class OpenAiChatClient(
    val config: LlmConfig,
    private val httpClient: OkHttpClient = defaultHttpClient(),
) {
    fun configErrorOrNull(): String?

    suspend fun chooseNextTool(
        messages: List<JsonObject>,
        tools: List<ToolDefinition>,
    ): LlmResult

    companion object {
        fun buildChatCompletionsUrl(baseUrl: String): String
        fun toolsToJson(defs: List<ToolDefinition>): JsonArray
    }
}
```

- `LlmPrompt` 공개 API (기존 시그니처 100% 유지):
  - `TEMPERATURE: Int = 0`
  - `SYSTEM_PROMPT: String`
  - `systemPromptSha: String` (SHA-256 앞 8자리)
  - `buildSystemMessage(): JsonObject`
  - `buildGoalUserMessage(goal: String): JsonObject`
  - `buildInitialAppCatalogMessage(catalog: String): JsonObject`
  - `buildCurrentScreenMessage(screenTree: String): JsonObject`
  - `buildRequestMessages(history: List<JsonObject>, initialAppCatalog: JsonObject? = null, currentScreen: String? = null): List<JsonObject>`
  - `buildToolResultMessage(toolCallId: String, content: String, screenTree: String? = null): JsonObject`

## Functional Requirements (기존 동작 100% 보존)

1. **설정 검증 (`LlmConfig.configErrorOrNull`)**:
   - `apiKey`, `baseUrl`, `model` 중 하나라도 공백이면 각각 `"LLM_API_KEY 미설정 (local.properties)"`, `"LLM_BASE_URL 미설정 (local.properties)"`, `"LLM_MODEL 미설정 (local.properties)"`를 반환한다.
   - `chooseNextTool` 호출 시 설정 오류가 있으면 HTTP 요청을 보내지 않고 즉시 `LlmResult.Failure(configError)`를 반환한다.
2. **프롬프트 및 메시지 조립 (`LlmPrompt`)**:
   - `SYSTEM_PROMPT` 원문과 `TEMPERATURE = 0`을 변경 없이 유지한다 (`systemPromptSha`가 기존 베이스라인과 동일해야 함).
   - `buildRequestMessages`는 `initialAppCatalog`가 주어지면 `history[0]`(system) 바로 뒤에 1회 삽입하고, `currentScreen`이 주어지면 요청 끝에 단발 `<current_screen>` system 메시지를 붙인다.
   - `buildToolResultMessage`는 `screenTree != null`이면 `content` 뒤에 `\n\n<current_screen>\n$screenTree\n</current_screen>`을 붙인다 (`ScreenHistoryMode.ACCUMULATE` 어블레이션 지원).
3. **Chat Completions HTTP 요청 (`OpenAiChatClient`)**:
   - 엔드포인트 조립: `baseUrl` 끝의 `/`를 제거한 뒤 `/chat/completions`로 끝나지 않으면 `/chat/completions`를 붙인다.
   - 요청 헤더: `Authorization: Bearer {apiKey}`, `Content-Type: application/json`.
   - 요청 바디: `model`, `messages`, `tools` (`type = "function"`), `tool_choice = "required"`, `temperature`, 그리고 `reasoningEffort`가 공백이 아닐 때만 `reasoning_effort` 필드를 포함한다.
   - 기본 `OkHttpClient` 타임아웃: `connectTimeout = 20s`, `readTimeout = 60s`, `callTimeout = 75s`.
   - `Dispatchers.IO`에서 실행하며, `suspendCancellableCoroutine`으로 코루틴 취소 시 `Call.cancel()`을 호출하고 `CancellationException`을 삼키지 않고 그대로 전파한다.
4. **응답 및 토큰 파싱 (`OpenAiResponseParser`)**:
   - `parseUsage`: `usage.prompt_tokens` → `inputTokens`, `usage.completion_tokens` → `outputTokens`, `usage.total_tokens` (없으면 `inputTokens`/`outputTokens` 합계 폴백).
   - HTTP 비성공 응답(`!response.isSuccessful`): 본문 앞 200자(개행→공백 치환)를 포함한 `"HTTP {code}: {snippet}"`으로 `LlmResult.Failure`를 반환하되, 파싱 가능한 `usage`와 `latencyMs`를 함께 담는다.
   - `parseToolCall`: `choices[0].message.tool_calls[0]`에서 `id`, `function.name`, `function.arguments`를 추출한다. `arguments`는 `null`/빈 문자열 → 빈 `JsonObject`, `JsonObject` 그대로, JSON 문자열 → 파싱을 모두 지원한다.
   - `assistantMessage` 조립: `role = "assistant"`, `content` 유지(없거나 null이면 `JsonNull`), `tool_calls = [first]` (매 라운드 도구 1회 실행 규칙에 맞춰 첫 번째 호출만 히스토리에 보관).
   - 네트워크/예외 실패 시 `"네트워크/호출 실패: ${e.message}"`와 `latencyMs`를 담아 `LlmResult.Failure`를 반환한다.
5. **요청/응답 Logcat 출력**:
   - 요청 시 엔드포인트·모델·메시지 수와 요청 본문, 응답 시 HTTP 상태 코드·길이와 응답 본문을 3,500자 단위로 분할해 Logcat에 출력한다.
   - `Authorization` 헤더(`apiKey`)는 Logcat에 절대 출력하지 않는다.

## Code Style

- 한국어 KDoc으로 "왜 이 규칙이 필요한지"를 1~2줄로 명시한다.
- 전역 싱글톤(`BuildConfig`, `LangSmithClient.shared`, `ToolRegistry.definitions`)을 `llm-client` 내부에서 직접 참조하지 않는다.

```kotlin
/** HTTP 응답 본문에서 OpenAI 형식의 토큰 사용량과 tool_calls[0]을 추출한다. */
class OpenAiResponseParser(
    private val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    },
) {
    fun parseUsage(responseBody: String): TokenUsage {
        val root = runCatching { json.parseToJsonElement(responseBody).jsonObject }.getOrNull()
            ?: return TokenUsage()
        val usage = root["usage"]?.jsonObject ?: return TokenUsage()
        val input = usage["prompt_tokens"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        val output = usage["completion_tokens"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        if (input == null && output == null) return TokenUsage()
        val total = usage["total_tokens"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            ?: listOfNotNull(input, output).sum()
        return TokenUsage(inputTokens = input, outputTokens = output, totalTokens = total)
    }
}
```

## Testing Strategy

- **V1 검증 범위** (`docs/intent/mystar-v1-redesign.md`의 Out of Scope 정책 준수):
  - JVM 단위 테스트 구축은 V2+ 이월 항목이므로 V1에서는 작성하지 않는다.
  - 빌드 검증: `.\gradlew.bat :app:assembleDebug` 성공 확인.
  - 정적 경계 검증: `com.mystar.agent.llm` 패키지 내 파일이 `.tracing`, `.core`, `.agent`, `.tool`, `.device`, `.interaction`, `.eval`, `.app`, `BuildConfig`를 import하지 않음을 확인.
  - 통합/런타임 검증: 전체 V1 조립 완료 후 AVD(`eval_base`)에서 `scripts/run_eval.ps1` 실행 시 LLM 요청/응답·도구 호출·토큰/지연시간 기록이 정상 동작하는지 확인.

## Boundaries

- **Always**:
  - 코루틴 취소(`CancellationException`) 시 진행 중인 OkHttp `Call`을 취소하고 예외를 그대로 전파한다.
  - `LlmPrompt.SYSTEM_PROMPT` 원문과 `TEMPERATURE = 0`을 보존한다.
  - 응답 스트림(`Response`)은 `use { ... }`로 반드시 닫는다.
- **Ask first**:
  - `SYSTEM_PROMPT` 문구, `TEMPERATURE`, `tool_choice` 정책, HTTP 타임아웃 값 변경 (V1 베이스라인 평가 결과에 직접 영향).
  - `local.properties` / `BuildConfig` 키 이름 변경.
- **Never**:
  - `llm-client` 내부에서 `LangSmithClient`, `ToolRegistry`, `ReactAgent`, `BuildConfig`를 직접 import하거나 참조한다.
  - `apiKey` 또는 `Authorization` 헤더 값을 Logcat이나 오류 메시지에 출력한다.
  - 구현체가 1개뿐인 `OpenAiChatClient`에 불필요한 인터페이스 추상화를 추가한다.
  - `CancellationException`을 `catch (e: Exception)`에서 잡아 `LlmResult.Failure`로 변환한다.

## Success Criteria

1. `com.mystar.agent.llm` 패키지가 `LlmModels.kt`, `LlmPrompt.kt`, `OpenAiResponseParser.kt`, `OpenAiChatClient.kt`로 명확히 책임 분리된다.
2. `com.mystar.agent.llm` 내 어떤 파일도 `LangSmithClient`, `ToolRegistry`, `BuildConfig`, 또는 다른 상위/형제 모듈(`.device`, `.core`, `.tracing`, `.interaction`, `.eval`, `.app`)을 import하지 않는다.
3. `LlmResult`가 `usage: TokenUsage`와 `latencyMs: Long`을 포함해 반환하여, 상위 모듈이 `llm-client` 내부에 LangSmith 코드를 넣지 않고도 기존과 동일한 트레이싱·평가 데이터를 기록할 수 있다.
4. `LlmPrompt.systemPromptSha`와 요청 JSON 포맷, 응답 파싱 동작이 기존 베이스라인과 100% 일치한다.
5. `.\gradlew.bat :app:assembleDebug`가 오류 없이 통과한다.

## Out of Scope (Deferred)

- `OpenAiResponseParser`, `LlmPrompt`의 JVM 단위 테스트 및 MockWebServer 테스트 작성 (V2+ 이월)
- 비전(이미지/스크린샷) 멀티모달 메시지 지원 (V2+ 이월)
- HTTP 재시도(backoff)·스트리밍(SSE) 응답 지원 (V2+ 이월)
- 시스템 프롬프트 튜닝 및 `pass@1` 개선 실험 (V1 베이스라인 재현 완료 후 V2+에서 진행)

## Open Questions

1. **기존 `com.mystar.agent.llm` 파일 교체 시 구버전 호출부 호환 방식**: `device-control`은 새 패키지(`.device`)로 추가해 기존 코드와 충돌이 없었지만, `llm-client`는 기존 `com.mystar.agent.llm` 패키지와 경로가 동일합니다. `OpenAiChatClient`에서 `LangSmithClient`·`ToolRegistry` 의존성을 제거하고 시그니처를 정리할 때, 아직 V1 재작성 전인 구버전 `ReactAgent.kt` / `EvalRunStore.kt`의 호출부만 최소한으로 맞춰 `:app:assembleDebug` 빌드가 깨지지 않게 유지하는 방식으로 진행해도 될까요?
네
2. **Logcat 태그 유지 여부**: 기존 `OpenAiChatClient`는 Logcat 태그로 `"AgentA11y"`를 사용했습니다. 기존 로그 필터링 습관에 맞춰 `"AgentA11y"`를 유지할까요, 아니면 모듈별 태그(`"LlmClient"`)로 분리할까요?
agenta11y 유지하세요