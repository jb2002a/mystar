# Spec: `device-control` — V1

- **Capability Map Module ID**: `device-control`
- **Package**: `com.mystar.agent.device` (+ thin Android entry-point shell `com.mystar.agent.AgentAccessibilityService`)
- **Depends on**: 없음 (최하단 기반 계층)

## Objective

기존 1,070줄짜리 God Class(`AgentAccessibilityService`)에서 **접근성 기반 화면 관찰·UI 안정화 대기·기기 조작·설치 앱 조회** 책임만 깔끔하게 분리해 독립 모듈(`device-control`)로 재구성한다.

- **왜 만드는가**: 현재 `AgentAccessibilityService`에 UI 트리 직렬화, 제스처 실행, 디버그/HITL 오버레이, 평가 스냅샷 파일 저장, 전역 싱글톤(`ServiceStatus`, `ReactAgent.shared`, `EvalQueueRunner`) 참조가 한 파일에 뒤섞여 있어 동작 파악과 변경이 어렵다.
- **사용자/소비자**:
  - `agent-core`: 화면 트리 관찰, 안정화 대기, 도구 실행(`open_app`, `tap_node`, `input_text`, `scroll`, `back`)
  - `voice-overlay`: `UiBox` 스냅샷 구독 및 `AccessibilityService` 윈도우 호스트 연결
  - `eval-harness`: 앱 정리(`performHome`, `performRecents`, `findNodeIdByLabel`, `tapNode`) 및 연결 상태 확인
  - `app-shell`: 접근성 서비스 연결 수명주기 관리 및 `DeviceController` 조립
- **핵심 설계 원칙**:
  1. `AgentAccessibilityService`는 안드로이드 시스템 연결(`onServiceConnected`, `onDestroy`)만 담당하는 얇은 껍데기(Thin Shell)로 유지하고, 실제 로직은 `com.mystar.agent.device` 하위 클래스로 분리한다.
  2. `device-control`은 평가(`eval-harness`), 트레이싱(`tracing`), 오버레이(`voice-overlay`), 에이전트(`agent-core`)를 전혀 import하지 않는다.
  3. 기존 AVD 스냅샷(`eval_base`)의 접근성 설정과 100% 호환되도록 `com.mystar.agent.AgentAccessibilityService` 클래스명·패키지·`AndroidManifest.xml` 선언을 그대로 유지한다.

## Tech Stack

- **Language**: Kotlin 2.0.21 (JVM Target 17)
- **Android SDK**: `compileSdk = 35`, `minSdk = 24`, `targetSdk = 35`
- **Core APIs**: `android.accessibilityservice.AccessibilityService`, `GestureDescription`, `AccessibilityNodeInfo`, `PackageManager`
- **Concurrency**: `kotlinx-coroutines-android` 1.9.0 (`delay`, `ensureActive`, `CancellationException`)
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
app/src/main/java/com/mystar/agent/
├── AgentAccessibilityService.kt          → 얇은 Android AccessibilityService 진입점 (수명주기 바인딩만 담당)
└── device/
    ├── DeviceModels.kt                   → TreeMode, StabilizeOutcome, UiBox, ScreenSnapshot 데이터 모델
    ├── ScreenNodeStore.kt                → 마지막 스냅샷의 nodeId → 좌표/라벨/스크롤 노드 참조 보관 및 recycle 관리
    ├── ScreenTreeSerializer.kt           → AccessibilityNodeInfo → 압축(Compressed) / 원본(Raw) 텍스트 트리 직렬화
    ├── UiStabilizer.kt                   → 라벨+속성 지문 폴링 기반 UI 안정화 대기 (waitForUiSettle)
    ├── DeviceActionExecutor.kt           → tapNode, inputText, scrollNode, back/home/recents, openApp 실행
    ├── AppCatalogProvider.kt             → 설치된 런처 앱 목록("이름 | 패키지") 조회
    └── DeviceController.kt               → 위 부품들을 조합해 상위 모듈에 기기 제어·관찰 기능을 제공하는 구체 클래스 + 연결 상태 홀더
```

## Public Boundary Contract (상위 모듈에 제공하는 공개 API)

`device-control`이 `agent-core`, `voice-overlay`, `eval-harness`, `app-shell`에 제공하는 경계 계약:

```kotlin
enum class TreeMode(val apiName: String) {
    COMPRESSED("compressed"),
    RAW("raw"),
}

enum class StabilizeOutcome {
    QUIET,
    HARD_TIMEOUT,
}

data class UiBox(
    val id: String,
    val bounds: Rect,
    val label: String,
    val kind: Kind,
) {
    enum class Kind { TAP, EDIT, SCROLL, CHECK, GENERIC }
}

data class ScreenSnapshot(
    val tree: String,
    val packageName: String?,
    val uiBoxes: List<UiBox>,
    /** includeRawComparison=true로 캡처했을 때만 채워지는 원본 트리 (압축률 비교 기록용). */
    val rawComparisonTree: String? = null,
)

class DeviceController {
    val isConnected: Boolean

    fun captureScreen(
        mode: TreeMode = TreeMode.COMPRESSED,
        includeRawComparison: Boolean = false,
    ): ScreenSnapshot?

    suspend fun waitForUiSettle(hardTimeoutMs: Long = UiStabilizer.DEFAULT_HARD_TIMEOUT_MS): StabilizeOutcome

    fun activePackageName(): String?
    fun describeNode(nodeId: String): String
    fun findNodeIdByLabel(candidates: List<String>): String?

    fun tapNode(nodeId: String): Boolean
    fun inputText(text: String, nodeId: String): Boolean
    fun scrollNode(nodeId: String, direction: String): Boolean
    fun performBack(): Boolean
    fun performHome(): Boolean
    fun performRecents(): Boolean
    fun openApp(packageName: String): Result<Unit>
    fun listInstalledApps(): String
}
```

- **오버레이 연동 훅**: `AgentAccessibilityService`는 연결/해제 시 `app-shell`이 등록한 리스너(`onServiceConnected(service: AccessibilityService)` / `onServiceDisconnected()`)를 호출한다. 이를 통해 `voice-overlay`가 `device-control` 내부에 하드코딩되지 않고도 `TYPE_ACCESSIBILITY_OVERLAY` 창을 띄울 수 있다.
- **노드 박스 갱신 훅**: `captureScreen(...)` 완료 시 선택적 콜백 `onSnapshotCaptured: ((ScreenSnapshot) -> Unit)?`을 호출하여 `TreeBoxOverlay`가 최신 `uiBoxes`를 그릴 수 있게 한다.

## Functional Requirements (기존 동작 100% 보존)

1. **압축 트리 직렬화 (`TreeMode.COMPRESSED`)**:
   - `isVisibleToUser == true`, `!bounds.isEmpty`, `!isFullyOffScreen(bounds)`인 노드만 출력 대상.
   - 의미 있는 노드 조건: `text` 비어있지 않음 OR `contentDescription` 비어있지 않음 OR 상호작용 가능(`clickable`, `scrollable`, `editable`, `checkable`, `longClickable`) OR `ProgressBar`.
   - 들여쓰기: `minOf(depth, 4) * 2` 공백.
   - 포맷: `[n{id}] "{label}" tap edit progress scroll on/off` (라벨 40자 초과 시 `..` 축약, 개행·따옴표 정제).
   - 각 유의미 노드에 대해 `nodeCoords`, `nodeLabels`, `nodeScrollRefs`(`scrollable`일 때 `AccessibilityNodeInfo.obtain`), `uiBoxes`를 기록한다.
2. **원본 트리 직렬화 (`TreeMode.RAW`)**:
   - 필터링 없이 전체 트리를 순회하며 `[n{id}] {className} id={viewId} bounds=(l,t,r,b) vis={bool} text="..." desc="..." clickable ...` 형식으로 출력한다.
   - `mode == TreeMode.RAW`일 때는 원본 노드에도 좌표/라벨/스크롤 참조를 기록해 도구 실행이 가능해야 한다.
   - `mode == TreeMode.COMPRESSED`이고 `includeRawComparison == true`이면, 동일 `root`에서 매핑을 덮어쓰지 않고(`recordMapping = false`) 원본 트리를 함께 생성해 `ScreenSnapshot.rawComparisonTree`에 담아 반환한다. (파일 저장은 `tracing`이 담당)
3. **UI 안정화 대기 (`UiStabilizer`)**:
   - 기본 설정: `pollMs = 200L`, `matchCount = 4`, `hardTimeoutMs = 15_000L`.
   - `ScreenNodeStore` 상태를 건드리지 않고 별도 지문(`label + tap/edit/progress/scroll/on/off`)을 계산한다.
   - `meaningfulCount == 0` 또는 `hasProgress == true`면 연속 일치 카운트를 0으로 리셋한다.
   - 연속 4회 지문이 동일하면 `StabilizeOutcome.QUIET`, 시간 초과 시 `StabilizeOutcome.HARD_TIMEOUT`을 반환한다.
   - 코루틴 취소(`CancellationException`) 시 즉시 중단하고 취소 예외를 전파한다.
4. **기기 조작 (`DeviceActionExecutor`)**:
   - `tapNode(nodeId)`: 대괄호(`[` `]`) 제거 후 좌표 조회 → 100ms 단일 스트로크 제스처 동기 실행(타임아웃 2000ms).
   - `inputText(text, nodeId)`: 노드 탭 → 300ms 대기 → `findFocus(FOCUS_INPUT)`가 `isEditable`인지 최대 5회(200ms 간격) 확인 → `ACTION_FOCUS` + `ACTION_CLICK` + `ACTION_SET_TEXT` 최대 3회 재시도. 포커스된 editable이 없으면 추측 입력하지 않고 `false` 반환.
   - `scrollNode(nodeId, direction)`: `"up"` / `"down"` 검증 → `ACTION_SCROLL_FORWARD` / `BACKWARD` 시도 → 실패 시 노드 중심 기준 ±150px 250ms 스와이프 제스처 폴백.
   - `performBack` / `performHome` / `performRecents`: `AccessibilityService.performGlobalAction` 위임.
   - `openApp(packageName)`: `getLaunchIntentForPackage` + `Intent.FLAG_ACTIVITY_NEW_TASK` + `startActivity`.
5. **메모리 안전성**:
   - 모든 `AccessibilityNodeInfo` 순회와 `rootInActiveWindow` 사용은 `try / finally { node.recycle() }`로 정리한다.
   - 새 스냅샷 캡처 전 및 서비스 `onDestroy()` 시 `ScreenNodeStore.clear()`로 보관 중인 `nodeScrollRefs`를 전부 `recycle()`한다.

## Code Style

- 한국어 KDoc으로 "왜 이 규칙이 필요한지"를 1~2줄로 명시한다.
- 전역 싱글톤(`ServiceStatus.appendLog` 등)을 직접 호출하지 않고, 필요 시 생성자 매개변수 `onLog: (String) -> Unit = {}`와 `android.util.Log`를 사용한다.

```kotlin
class ScreenNodeStore {
    private val coords = ConcurrentHashMap<String, Point>()
    private val labels = ConcurrentHashMap<String, String>()
    private val scrollRefs = ConcurrentHashMap<String, AccessibilityNodeInfo>()

    fun clear() {
        for ((_, node) in scrollRefs) {
            node.recycle()
        }
        scrollRefs.clear()
        coords.clear()
        labels.clear()
    }

    fun normalizeId(rawId: String): String =
        rawId.replace("[", "").replace("]", "").trim()
}
```

## Testing Strategy

- **V1 검증 범위** (`docs/intent/mystar-v1-redesign.md`의 Out of Scope 정책 준수):
  - JVM 단위 테스트 구축은 V2+ 이월 항목이므로 V1에서는 작성하지 않는다.
  - 빌드 검증: `.\gradlew.bat :app:assembleDebug` 성공 및 경고/에러 확인.
  - 정적 경계 검증: `com.mystar.agent.device` 패키지 내 파일이 `.eval`, `.tracing`, `.interaction`, `.core` 패키지를 import하지 않음을 확인.
  - 통합/런타임 검증: 전체 V1 조립 완료 후 AVD(`eval_base`)에서 `scripts/run_eval.ps1`로 기존 시나리오 실행 시 트리 캡처·안정화·탭/입력/스크롤/뒤로가기/앱 실행이 정상 동작하는지 확인.

## Boundaries

- **Always**:
  - `AccessibilityNodeInfo` 인스턴스는 획득한 쪽에서 반드시 `recycle()`한다.
  - `com.mystar.agent.AgentAccessibilityService` 클래스명·패키지·`accessibility_config.xml` 설정을 유지한다.
  - 코루틴 취소(`CancellationException`)를 삼키지 않고 그대로 전파한다.
- **Ask first**:
  - 압축 트리 출력 포맷(`[n1] "라벨" tap ...`)이나 안정화 상수(`200ms`, `4회`, `15s`)의 변경 (LLM 프롬프트 및 기존 평가 결과에 직접 영향).
  - `AndroidManifest.xml` 권한 또는 서비스 속성 변경.
- **Never**:
  - 구현체가 1개뿐인 클래스에 대해 불필요한 인터페이스 추상화를 추가한다.
  - `device-control` 내부에서 `EvalQueueRunner`, `EvalExperimentConfig`, `LangSmithClient`, `ReactAgent`, `HitlOverlayHost`, `TreeBoxOverlay`를 직접 참조하거나 import한다.
  - `files/eval/snapshots/` 같은 평가 파일 I/O를 `device-control` 안에서 직접 수행한다.
  - `inputText`에서 포커스된 editable 노드가 없을 때 임의의 다른 입력 필드에 대신 입력한다.

## Success Criteria

1. `AgentAccessibilityService.kt`가 100줄 이하의 얇은 Android 진입점 껍데기로 축소된다.
2. `com.mystar.agent.device` 하위 각 클래스(`ScreenTreeSerializer`, `UiStabilizer`, `DeviceActionExecutor`, `ScreenNodeStore`, `AppCatalogProvider`)가 단일 책임을 가지며, 다른 상위 모듈(`.core`, `.tracing`, `.interaction`, `.eval`, `.app`)을 전혀 import하지 않는다.
3. `TreeMode.COMPRESSED`, `TreeMode.RAW`, `includeRawComparison = true` 3가지 캡처 경로가 기존 출력 포맷과 동일하게 동작한다.
4. `.\gradlew.bat :app:assembleDebug`가 오류 없이 통과한다.

## Out of Scope (Deferred)

- `ScreenTreeSerializer`, `UiStabilizer`의 JVM 단위 테스트 작성 (V2+ 이월)
- 비전/스크린샷 캡처(`takeScreenshot`) 기능 추가 (V2+ 이월)
- UI 트리 압축 알고리즘/프롬프트 포맷 개선 실험 (V1 베이스라인 재현 완료 후 V2+에서 진행)

## Open Questions

1. **기존 코드 교체 시점**: V1 재작성은 모듈별로 새 패키지(`com.mystar.agent.device` 등)를 먼저 만들고 마지막 `app-shell` 단계에서 기존 구버전 파일들을 정리·교체하는 방식이 안전합니다. 이 방식(점진적 교체 → 마지막에 구버전 코드 제거)으로 진행해도 괜찮을까요?
네