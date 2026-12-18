# Task List: `device-control` (V1)

Source plan: [tasks/plan.md](./plan.md) | Source spec: [spec/SPEC-device-control.md](../spec/SPEC-device-control.md)

---

## Task 1: `DeviceModels.kt` 공개 데이터 모델 정의

**Description:** `device-control` 모듈이 상위 모듈(`agent-core`, `voice-overlay`, `eval-harness`, `app-shell`)에 노출할 공개 경계 데이터 모델(`TreeMode`, `StabilizeOutcome`, `UiBox`, `ScreenSnapshot`)을 `com.mystar.agent.device` 패키지에 정의한다.

**Acceptance criteria:**
- [ ] `TreeMode(apiName)`(`COMPRESSED("compressed")`, `RAW("raw")`)와 `StabilizeOutcome`(`QUIET`, `HARD_TIMEOUT`) enum이 스펙 시그니처와 정확히 일치한다.
- [ ] `UiBox(id, bounds: Rect, label, kind: Kind)`와 `ScreenSnapshot(tree, packageName, uiBoxes, rawComparisonTree = null)` 데이터 클래스가 정의된다.
- [ ] 한국어 KDoc으로 각 모델의 용도를 1~2줄로 명시하며 상위 모듈/전역 싱글톤 import가 0건이다.

**Verification:**
- [ ] Build succeeds: `.\gradlew.bat :app:assembleDebug`
- [ ] Manual check: `SPEC-device-control.md`의 Public Boundary Contract 블록과 필드명·타입·기본값 1:1 대조

**Dependencies:** None

**Files likely touched:**
- `app/src/main/java/com/mystar/agent/device/DeviceModels.kt`

**Estimated scope:** Small (1 file)

---

## Task 2: `ScreenNodeStore.kt` 노드 상태 저장소 및 `recycle` 관리 구현

**Description:** 마지막 화면 스냅샷에서 발급된 `nodeId`별 중심 좌표(`Point`), 라벨(`String`), 스크롤 노드 참조(`AccessibilityNodeInfo`)를 스레드 안전하게 보관하고 정리하는 `ScreenNodeStore`를 구현한다.

**Acceptance criteria:**
- [ ] `ConcurrentHashMap` 기반으로 `coords`, `labels`, `scrollRefs` 저장·조회 및 `clear()` 호출 시 모든 `scrollRefs`를 `recycle()` 후 비운다.
- [ ] `normalizeId(rawId)`가 `[` `]` 대괄호와 앞뒤 공백을 제거하고, `describeNode(nodeId)`가 `n12 "라벨"`(라벨 없으면 `n12`)을 반환한다.
- [ ] `findNodeIdByLabel(candidates)`가 공백·대소문자를 무시하고 부분 일치하는 첫 번째 `nodeId`를 반환한다.

**Verification:**
- [ ] Build succeeds: `.\gradlew.bat :app:assembleDebug`
- [ ] Manual check: 기존 `AgentAccessibilityService.kt`의 `describeNode`, `findNodeIdByLabel`, `clearScrollRefs` 동작과 동일함 확인

**Dependencies:** Task 1

**Files likely touched:**
- `app/src/main/java/com/mystar/agent/device/ScreenNodeStore.kt`

**Estimated scope:** Small (1 file)

---

## Checkpoint: After Tasks 1-2 (Foundation)
- [ ] `.\gradlew.bat :app:assembleDebug` 빌드 성공
- [ ] `com.mystar.agent.device` 파일들에 상위 모듈(`.core`, `.tracing`, `.interaction`, `.eval`, `.app`) import 없음 확인

---

## Task 3: `ScreenTreeSerializer.kt` 압축/원본 트리 직렬화 구현

**Description:** `AccessibilityNodeInfo` 루트 트리를 `TreeMode.COMPRESSED`, `TreeMode.RAW`, 그리고 `includeRawComparison = true` 비교 경로로 직렬화하고, 필요한 경우 `ScreenNodeStore`와 `UiBox` 목록을 채우는 `ScreenTreeSerializer`를 구현한다.

**Acceptance criteria:**
- [ ] `COMPRESSED` 모드에서 `isVisibleToUser && !bounds.isEmpty && !isFullyOffScreen` 필터, `minOf(depth, 4) * 2` 들여쓰기, `[n{id}] "{label}" tap edit progress scroll on/off` 포맷, 40자 `..` 축약 및 `ScreenNodeStore`/`UiBox` 기록이 기존과 100% 동일하다.
- [ ] `RAW` 모드에서 전체 트리 출력 및 `recordMapping = true`로 좌표·라벨·스크롤 참조를 기록하고, `COMPRESSED` + `includeRawComparison = true`에서는 `recordMapping = false`로 `ScreenNodeStore`를 덮어쓰지 않고 `rawComparisonTree`를 생성한다.
- [ ] `root` 및 모든 자식 노드(`getChild`)가 `try / finally { recycle() }`로 정리되며, 파일 저장(`files/eval/snapshots/`) I/O를 전혀 수행하지 않는다.

**Verification:**
- [ ] Build succeeds: `.\gradlew.bat :app:assembleDebug`
- [ ] Manual check: 기존 `AgentAccessibilityService.kt`의 `getScreenTree`, `buildNodeTree`, `buildRawNodeTree`, `sanitizeLabel`, `isFullyOffScreen`과 줄 단위 대조

**Dependencies:** Task 1, Task 2

**Files likely touched:**
- `app/src/main/java/com/mystar/agent/device/ScreenTreeSerializer.kt`

**Estimated scope:** Small (1 file)

---

## Task 4: `UiStabilizer.kt` 지문 폴링 기반 UI 안정화 대기 구현

**Description:** 기기 조작 직후 UI가 안정될 때까지 200ms 간격으로 화면 지문을 폴링해 연속 4회 일치 시 `StabilizeOutcome.QUIET`, 15초 초과 시 `StabilizeOutcome.HARD_TIMEOUT`을 반환하는 `UiStabilizer`를 구현한다.

**Acceptance criteria:**
- [ ] `DEFAULT_POLL_MS = 200L`, `DEFAULT_MATCH_COUNT = 4`, `DEFAULT_HARD_TIMEOUT_MS = 15_000L` 상수와 지문 포맷(`label + tap/edit/progress/scroll/on/off`)이 기존과 동일하다.
- [ ] `ScreenNodeStore` 상태를 변경하지 않으며, `meaningfulCount == 0` 또는 `hasProgress == true`일 때 연속 일치 카운트를 0으로 리셋한다.
- [ ] 모든 순회 노드를 `try / finally { recycle() }`로 정리하고, 코루틴 취소(`CancellationException`) 시 로그 기록 후 예외를 그대로 재전파한다.

**Verification:**
- [ ] Build succeeds: `.\gradlew.bat :app:assembleDebug`
- [ ] Lint passes: `.\gradlew.bat :app:lintDebug`
- [ ] Manual check: 기존 `AgentAccessibilityService.kt`의 `waitForUiSettle`, `captureSettleSnapshot`, `buildSettleFingerprint`와 로직 1:1 대조

**Dependencies:** Task 1

**Files likely touched:**
- `app/src/main/java/com/mystar/agent/device/UiStabilizer.kt`

**Estimated scope:** Small (1 file)

---

## Checkpoint: After Tasks 3-4 (Observation & Stabilization)
- [ ] `.\gradlew.bat :app:assembleDebug` 및 `.\gradlew.bat :app:lintDebug` 통과
- [ ] 압축 트리·원본 트리 포맷 및 안정화 상수가 기존 `AgentAccessibilityService`와 100% 일치함을 확인
- [ ] `ScreenTreeSerializer`와 `UiStabilizer`에 누락된 `recycle()`이 없는지 점검

---

## Task 5: `DeviceActionExecutor.kt` 기기 조작 실행기 구현

**Description:** `AccessibilityService`와 `ScreenNodeStore`를 이용해 탭(`tapNode`), 텍스트 입력(`inputText`), 스크롤(`scrollNode`), 시스템 키(`performBack`/`performHome`/`performRecents`), 앱 실행(`openApp`)을 수행하는 `DeviceActionExecutor`를 구현한다.

**Acceptance criteria:**
- [ ] `tapNode`: ID 정규화 후 좌표 조회 → 100ms 단일 스트로크 제스처 동기 실행(타임아웃 2000ms).
- [ ] `inputText`: 노드 탭 → 300ms 대기 → `findFocus(FOCUS_INPUT)`가 `isEditable`인지 최대 5회(200ms 간격) 확인 → `ACTION_FOCUS` + `ACTION_CLICK` + `ACTION_SET_TEXT` 최대 3회 재시도(포커스된 editable 없으면 추측 입력 없이 `false` 반환, 획득한 `root`/`focused` 모두 `recycle()`).
- [ ] `scrollNode`는 `"up"`/`"down"` 검증 후 `ACTION_SCROLL_FORWARD`/`BACKWARD` 시도 및 실패 시 ±150px 250ms 스와이프 폴백을 수행하고, `openApp`은 `getLaunchIntentForPackage` + `FLAG_ACTIVITY_NEW_TASK`로 실행해 `Result<Unit>`을 반환한다.

**Verification:**
- [ ] Build succeeds: `.\gradlew.bat :app:assembleDebug`
- [ ] Manual check: 기존 `AgentAccessibilityService.kt`(`tapNode`, `inputText`, `scrollNode`, `perform*`) 및 `ToolRegistry.kt`(`executeOpenApp`) 로직과 1:1 대조

**Dependencies:** Task 2

**Files likely touched:**
- `app/src/main/java/com/mystar/agent/device/DeviceActionExecutor.kt`

**Estimated scope:** Small (1 file)

---

## Task 6: `AppCatalogProvider.kt` 설치된 런처 앱 목록 조회 구현

**Description:** `Context.packageManager`로 런처에 노출된 설치 앱 목록을 `"이름 | 패키지"` 형식으로 정렬해 반환하는 `AppCatalogProvider`를 구현한다.

**Acceptance criteria:**
- [ ] `Intent.ACTION_MAIN` + `Intent.CATEGORY_LAUNCHER` + `PackageManager.MATCH_ALL`로 조회하고 자기 앱(`context.packageName`)은 제외한다.
- [ ] 중복 제거·정렬 후 `"\n"`으로 결합하며, 빈 목록은 `"(설치된 런처 앱 없음)"`, 예외 시 `"(앱 목록 조회 실패: ${e.message})"`를 반환한다.
- [ ] 전역 싱글톤이 아닌 `Context` 생성자 주입 구체 클래스로 구현한다.

**Verification:**
- [ ] Build succeeds: `.\gradlew.bat :app:assembleDebug`
- [ ] Manual check: 기존 `app/src/main/java/com/mystar/agent/tool/AppCatalog.kt`와 출력 포맷 일치 확인

**Dependencies:** None

**Files likely touched:**
- `app/src/main/java/com/mystar/agent/device/AppCatalogProvider.kt`

**Estimated scope:** Small (1 file)

---

## Checkpoint: After Tasks 5-6 (Actions & Catalog)
- [ ] `.\gradlew.bat :app:assembleDebug` 통과
- [ ] `DeviceActionExecutor`와 `AppCatalogProvider`가 `ServiceStatus` 등 전역 싱글톤을 직접 호출하지 않고 `onLog` 콜백 / `android.util.Log`만 사용함을 확인

---

## Task 7: `DeviceController.kt` 공개 경계 API 조립 및 연결 상태 관리 구현

**Description:** `ScreenNodeStore`, `ScreenTreeSerializer`, `UiStabilizer`, `DeviceActionExecutor`, `AppCatalogProvider`를 조합해 상위 모듈에 단일 진입점을 제공하는 `DeviceController`를 구현한다.

**Acceptance criteria:**
- [ ] `attach(service: AccessibilityService)` / `detach()`(호출 시 `nodeStore.clear()`로 `scrollRefs` 정리)와 `isConnected` 프로퍼티를 제공한다.
- [ ] `SPEC-device-control.md`의 `DeviceController` 공개 메서드(`captureScreen`, `waitForUiSettle`, `activePackageName`, `describeNode`, `findNodeIdByLabel`, `tapNode`, `inputText`, `scrollNode`, `performBack`, `performHome`, `performRecents`, `openApp`, `listInstalledApps`)를 빠짐없이 제공한다.
- [ ] `captureScreen(...)` 성공 시 선택적 콜백 `onSnapshotCaptured: ((ScreenSnapshot) -> Unit)?`을 호출하며, 서비스 미연결 시 안전하게 `null`/`false`/`Result.failure`를 반환한다.

**Verification:**
- [ ] Build succeeds: `.\gradlew.bat :app:assembleDebug`
- [ ] Manual check: `SPEC-device-control.md`의 Public Boundary Contract 시그니처와 전 메서드 대조

**Dependencies:** Task 1, Task 2, Task 3, Task 4, Task 5, Task 6

**Files likely touched:**
- `app/src/main/java/com/mystar/agent/device/DeviceController.kt`

**Estimated scope:** Small (1 file)

---

## Task 8: `AgentAccessibilityService.kt` 수명주기 리스너 훅 추가

**Description:** `AgentAccessibilityService`가 `onServiceConnected()` / `onDestroy()` 시점에 외부(`app-shell`)가 등록한 연결 리스너(`onServiceConnected(service)` / `onServiceDisconnected()`)를 호출하도록 훅을 추가한다. 점진적 교체 정책에 따라 기존 레거시 메서드와 `ServiceStatus` 연동은 `app-shell` 단계까지 유지한다.

**Acceptance criteria:**
- [ ] `AgentAccessibilityService` 클래스명·패키지(`com.mystar.agent`)·`AndroidManifest.xml` 선언을 변경하지 않는다.
- [ ] 외부에서 연결/해제 리스너를 등록·해제할 수 있으며, 이미 서비스가 바인딩된 상태에서 리스너를 등록해도 즉시 연결 상태를 통지받는다.
- [ ] 기존 호출부(`MainActivity`, `ToolRegistry`, `ReactAgent`, `EvalQueueRunner`, `TreeBoxOverlay`, `HitlOverlayHost`)가 컴파일 오류나 동작 변경 없이 그대로 빌드된다.

**Verification:**
- [ ] Build succeeds: `.\gradlew.bat :app:assembleDebug`
- [ ] Lint passes: `.\gradlew.bat :app:lintDebug`
- [ ] Manual check: `onServiceConnected` / `onDestroy`에서 리스너 호출 순서 및 메모리 누수(리스너 참조 해제 가능 여부) 확인

**Dependencies:** Task 7

**Files likely touched:**
- `app/src/main/java/com/mystar/agent/AgentAccessibilityService.kt`

**Estimated scope:** Small (1 file)

---

## Checkpoint: Complete (`device-control` V1)
- [ ] `.\gradlew.bat :app:assembleDebug` 및 `.\gradlew.bat :app:lintDebug` 오류 없이 통과
- [ ] 정적 경계 검증: `Select-String`으로 `app/src/main/java/com/mystar/agent/device/*.kt`에 `.core`, `.tracing`, `.interaction`, `.eval`, `.app`, `ServiceStatus`, `EvalQueueRunner`, `EvalExperimentConfig`, `ReactAgent`, `HitlOverlayHost`, `TreeBoxOverlay` 참조가 0건임을 확인
- [ ] 메모리 안전성 검증: `device/` 내 모든 `rootInActiveWindow`, `getChild`, `findFocus`, `obtain` 호출에 대응하는 `recycle()` 존재 확인
- [ ] 사용자 리뷰 완료 (참고: `AgentAccessibilityService.kt`의 100줄 이하 Thin Shell 최종 축소는 `app-shell` 통합 단계에서 레거시 호출부 제거와 함께 완료)
