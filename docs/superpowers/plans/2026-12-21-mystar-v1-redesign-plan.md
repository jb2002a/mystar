# MyStar Agent V1 재설계 구현 계획 (작은 Diff 단위, 8개 패키지 개정판)

- **작성일**: 2026-12-21
- **기준 스펙**: [2026-12-19-mystar-v1-redesign-design.md](../specs/2026-12-19-mystar-v1-redesign-design.md)
- **아키텍처 요약**: 8개 패키지 (`service`, `tree`, `tool`, `llm`, `core`, `logging`, `ui`, `eval`) / 6개 경계 인터페이스 (`AgentRunLogger`, `LlmClient`, `ScreenTreeProvider`, `ToolRunner`, `AppCatalog`, `HitlPrompter`)

---

## 진행 원칙

- **승인 전 구현 금지**: 계획 승인 후 다음 단계부터 순차 진행합니다.
- **단계별 게이트**: 매 단계 구현 후 **단위 테스트 실행 결과 + `git diff`** 를 확인받은 뒤 다음 단계로 넘어갑니다.
- **매 단계 빌드/테스트 그린 유지**: 모든 단계에서 `.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug` 통과를 원칙으로 합니다.
- **임시 심(Shim) 금지**: 전역 싱글톤·레거시 어댑터를 남기지 않습니다.

---

## 확정된 설계 결정 및 스펙 개정 반영 사항

1. **레거시 코드 선행 제거**: Step 1에서 레거시 Kotlin 파일과 `app/src/debug`를 먼저 제거(git `HEAD`에 보존)하여 패키지·클래스 충돌 없이 진행합니다.
2. **8개 패키지로 통합 (`messages/` → `llm/` 흡수)**: `ChatMessage`, `SystemPrompt`, `ConversationHistory`(`EPHEMERAL`/`ACCUMULATE`)를 `llm/` 패키지 내부로 통합합니다.
3. **`tool/` 및 `llm/` 경계 계약 개정**:
   - `ToolCall`은 `tool/`에서 제거하고 `llm/`의 `LlmToolCall`로 단일화합니다.
   - `ToolRunner.execute(name: String, argumentsJson: String, snapshot: ScreenSnapshot): ToolResult`로 시그니처를 단순화하여 `tool/`이 `llm/`에 의존하지 않도록 유지합니다.
   - `AppCatalog`를 `tool/`의 `fun interface AppCatalog { fun buildCatalog(): String }` 경계 인터페이스로 추출하고, Android 구현체를 `AndroidAppCatalog`로 분리합니다(`core/`가 `AppCatalog`를 직접 주입받아 1라운드에서만 호출).
   - `LlmClient.send()` 반환 타입을 `LlmToolResponse(toolCall: LlmToolCall, assistantContent: String?, usage: TokenUsage?)`로 통일하고, `AgentRunLogger`도 `LlmToolResponse` / `LlmToolCall`을 사용합니다.
4. **도구 파라미터 세부 규격**:
   - `open_app`: 기존 프롬프트와 동일하게 `package` 인자 유지 (`open_app(package, reason)`).
   - `scroll`: 4방향(`up`/`down`/`left`/`right`) + `node_id` 선택(생략 시 화면 중앙 스와이프).
5. **디버그 오버레이 (`TreeBoxOverlay`)**: 노드 박스와 함께 플로팅 `덤프` / `Finish`(중지) 버튼을 유지하며, HITL 오버레이 표시 중 함께 숨김/복원합니다.

---

## 진행 현황 (Step 1~9 완료)

| 단계 | 내용 | 상태 | 비고 |
|---|---|---|---|
| **Step 1** | 빌드/테스트 기반 구성 & 레거시 정리 (`libs.versions.toml`, `app/build.gradle.kts`, 레거시 26개 파일 삭제) | 완료 | `assembleDebug` 통과 |
| **Step 2** | `service/` — `AccessibilityConnection`, 얇은 `AgentAccessibilityService`, Manifest 등록 | 완료 | `AccessibilityConnectionTest` 4/4 통과 |
| **Step 3** | `tree/` (1/2) — `ScreenSnapshot`, `TreeNodeData`, `ScreenTreeBuilder` (`COMPRESSED`/`RAW`) | 완료 | `ScreenTreeBuilderTest` 6/6 통과 |
| **Step 4** | `tree/` (2/2) — `UiStabilizer`, `AccessibilityScreenTreeProvider` | 완료 | `UiStabilizerTest` 6/6 통과 |
| **Step 5** | `tool/` (1/2) — `ToolModels`, `ToolSchemas`, `ToolArgParser`, `HitlSpeechParser` | 완료 | `ToolSchemasAndParserTest` 6/6, `HitlSpeechParserTest` 3/3 통과 |
| **Step 6** | `tool/` (2/2) — `AppCatalog`, `DeviceToolRunner` | 완료 | `DeviceToolRunnerTest` 9/9 통과 |
| **Step 7** | `tool/` 스펙 개정 반영 (`ToolCall` 제거, `execute` 시그니처 개정, `AppCatalog` 인터페이스 / `AndroidAppCatalog` 분리) | 완료 | 커밋 `9313fbd`, 단위 테스트 통과 |
| **Step 8** | `llm/` (1/2) — `LlmModels`, `SystemPrompt`, `ConversationHistory` | 완료 | `ConversationHistoryTest` 6/6 통과 |
| **Step 9** | `llm/` (2/2) — `OpenAiCodec`, `OpenAiClient` (`LlmClient.send()`) | 완료 | `OpenAiCodecTest` 8/8, `ConversationHistoryTest` 6/6 통과 |

---

## 남은 단계별 작은 Diff 계획 (Step 10~14)

### Step 10. `core/` — ReAct 메인 루프(`ReactAgent`) 및 `AgentRunLogger` 계약
- **목적**: `ui/`와 `logging/`에 전혀 의존하지 않는 순수 ReAct 오케스트레이터를 구현합니다.
- **신규 파일**:
  - `app/src/main/java/com/mystar/agent/core/AgentRunConfig.kt`: `AgentRunConfig(treeMode, screenHistoryMode, maxRounds)`, `RunStatus`, `AgentRunResult`.
  - `app/src/main/java/com/mystar/agent/core/AgentRunLogger.kt`: `AgentRunLogger` 인터페이스 (`LlmToolResponse`, `LlmToolCall` 사용) 및 예외 격리 확장 함수(`CancellationException` 제외 catch).
  - `app/src/main/java/com/mystar/agent/core/ReactAgent.kt`:
    - 생성자 주입: `LlmClient`, `ScreenTreeProvider`, `ToolRunner`, `AppCatalog`, `AgentRunLogger`, `isAccessibilityConnected: () -> Boolean`.
    - 1라운드에서 `appCatalog.buildCatalog()`를 1회 호출해 `ConversationHistory`에 전달.
    - `reason → act → stabilize → observe` 루프(`ToolResult.Success`/`Failed` 단일 분기 처리, `Success` 시에만 `waitForStable()` 실행 후 공통 재캡처·히스토리 갱신), `AtomicBoolean` 동시 실행 가드, `requestStop()` 코루틴 취소, `NonCancellable` `finally`에서 `onRunFinished` 보장, 사전 조건 검사(`empty_goal`, `accessibility_disconnected`).
- **단위 테스트**:
  - `app/src/test/java/com/mystar/agent/core/ReactAgentTest.kt`: Fake `LlmClient` / `ScreenTreeProvider` / `ToolRunner` / `AppCatalog` / `AgentRunLogger`로 정상 다중 라운드(`FINISH`), 1라운드 `AppCatalog` 1회 호출 확인, `COMPRESSED`/`RAW` + `EPHEMERAL`/`ACCUMULATE` 전파, `ask_user` 성공 시에도 `waitForStable` 및 재캡처 수행, `ask_user` 중단(`ASK_USER_ABORT`), 최대 라운드(`MAX_ROUNDS`), `LlmException`(`LLM_FAILURE`), 접근성 끊김(`ERROR`), `requestStop()`(`CANCELLED`), 사전 조건 실패/중복 실행 거부, `AgentRunLogger` 예외 격리 검증.

---

### Step 11. `logging/` — `CompositeAgentLogger`, `UiLogStream`, `LocalJsonLogger`, `LangSmithLogger`
- **목적**: `core.AgentRunLogger`의 4개 프로덕션 구현체를 구축합니다.
- **신규 파일**:
  - `app/src/main/java/com/mystar/agent/logging/CompositeAgentLogger.kt`: 등록된 로거들로 팬아웃 + 개별 예외 격리.
  - `app/src/main/java/com/mystar/agent/logging/UiLogStream.kt`: `StateFlow<List<String>>` 링 버퍼(최대 500줄) + 선택적 Logcat 출력.
  - `app/src/main/java/com/mystar/agent/logging/LocalJsonLogger.kt`: 실행별 JSON 트레이스를 `filesDir/runs/`에 기록.
  - `app/src/main/java/com/mystar/agent/logging/LangSmithSanitizer.kt` & `LangSmithLogger.kt`: 페이로드 절단 및 LangSmith Run API(`chain`/`llm`/`tool` 스팬) 전송.
- **단위 테스트**:
  - `app/src/test/java/com/mystar/agent/logging/LoggingComponentsTest.kt`: 팬아웃/격리, 링 버퍼 최대 줄 수, 임시 디렉터리 JSON 파일 기록, 페이로드 절단 검증.

---

### Step 12. `ui/` (1/3) — 음성 컴포넌트 (`TtsHelper`, `MicForegroundService`, `HitlSpeechRecognizer`)
- **목적**: TTS 낭독, 포그라운드 마이크 서비스, HITL 인앱 STT를 구현합니다.
- **신규/수정 파일**:
  - `app/src/main/java/com/mystar/agent/ui/TtsHelper.kt`: 한국어 TTS(`speak`, `speakAwaitingDone`) 및 `TtsRunLogger`(`RunStatus.FINISH` 요약 낭독).
  - `app/src/main/java/com/mystar/agent/ui/MicForegroundService.kt`: `FOREGROUND_SERVICE_TYPE_MICROPHONE` 서비스.
  - `app/src/main/java/com/mystar/agent/ui/HitlSpeechRecognizer.kt`: `tool.HitlSpeechParser`를 사용하는 인앱 `SpeechRecognizer`(전역 싱글톤 제거).
  - `app/src/main/AndroidManifest.xml`: `.ui.MicForegroundService` 등록.
- **단위 테스트**:
  - `app/src/test/java/com/mystar/agent/ui/TtsRunLoggerTest.kt`: `FINISH`에서만 낭독 호출, 실패/취소 시 미호출, 빈 요약 처리 검증.

---

### Step 13. `ui/` (2/3) — 오버레이 (`TreeBoxOverlay`, `HitlOverlayHost`, `OverlayHitlPrompter`)
- **목적**: 디버그 오버레이(노드 박스 + 플로팅 `덤프`/`Finish` 버튼)와 `tool.HitlPrompter` 프로덕션 구현체를 구축합니다.
- **신규 파일**:
  - `app/src/main/java/com/mystar/agent/ui/TreeBoxOverlay.kt`: `AgentRunLogger.onScreenRefreshed`로 `ScreenSnapshot.nodes` 바운딩 박스 렌더링 + 플로팅 `덤프` / `Finish`(중지) 버튼 함께 표시(콜백 주입), 토글 및 HITL 표시 중 전체 임시 숨김/복원.
  - `app/src/main/java/com/mystar/agent/ui/HitlOverlayHost.kt`: 접근성 오버레이 패널(승인/거절/마이크 버튼 + TTS 완료 후 자동 음성 인식).
  - `app/src/main/java/com/mystar/agent/ui/OverlayHitlPrompter.kt`: `HitlPrompter` 구현체(기본 15초 타임아웃, `TreeBoxOverlay` 임시 숨김/복원, 취소 시 `AskUserAnswer.Failed(CANCELLED)`).
- **단위 테스트**:
  - `app/src/test/java/com/mystar/agent/ui/OverlayHitlPrompterTest.kt`: 타임아웃(`TIMEOUT`), 취소(`CANCELLED`), 승인/거절 반환 및 오버레이 숨김/복원 순서 검증.

---

### Step 14. `ui/` (3/3) + `AppContainer` + `MyStarApplication` + `MainActivity` 배선 및 최종 검증
- **목적**: 단일 조합 루트(`AppContainer`)로 8개 패키지를 연결하고 Compose `MainActivity`, 최종 Manifest, 아키텍처 경계 검증 및 전체 빌드/린트를 완료합니다.
- **신규/수정 파일**:
  - `app/src/main/java/com/mystar/agent/AppContainer.kt`: 8개 패키지 명시적 생성자 배선(`AndroidAppCatalog` → `AppCatalog`, `OpenAiClient` → `LlmClient`, `AccessibilityScreenTreeProvider` → `ScreenTreeProvider`, `DeviceToolRunner` → `ToolRunner`, `OverlayHitlPrompter` → `HitlPrompter`, `CompositeAgentLogger` → `AgentRunLogger`).
  - `app/src/main/java/com/mystar/agent/MyStarApplication.kt`: `AccessibilityConnectionOwner` 구현 및 `AppContainer` 보유 `Application`.
  - `app/src/main/java/com/mystar/agent/ui/MainActivity.kt`: 접근성 상태 카드, 오버레이 토글, 마이크 권한, 목표 입력(음성 STT + 텍스트 입력), 시작/중지 제어, `UiLogStream` 실시간 로그 뷰어.
  - `app/src/main/AndroidManifest.xml` & `app/src/main/res/xml/accessibility_config.xml`: `.MyStarApplication`, `.ui.MainActivity` 최종 반영.
- **단위 테스트 & 최종 검증**:
  - `app/src/test/java/com/mystar/agent/ArchitectureBoundaryTest.kt`: 8개 패키지 import 경계 정적 검증 (`core`가 `ui`/`logging` 미참조, `tool`이 `ui`/`llm` 미참조, `llm`이 `core`/`ui`/`service`/`tree` 미참조, 전역 싱글톤 부재 확인).
  - `.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` 통과 및 AVD 스모크 테스트 체크리스트 확인.
