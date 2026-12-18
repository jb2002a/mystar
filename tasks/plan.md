# Implementation Plan: `device-control` (V1)

Source spec: [SPEC-device-control.md](../spec/SPEC-device-control.md)

## Overview

기존 1,070줄짜리 `AgentAccessibilityService`에서 **접근성 기반 화면 트리 관찰·UI 안정화 대기·기기 조작·설치 앱 목록 조회** 책임을 분리해 독립 패키지 `com.mystar.agent.device`로 재구성한다. 점진적 교체 전략(Open Question 1 승인)에 따라 먼저 `com.mystar.agent.device` 하위 7개 클래스를 완결된 경계로 구축하고, `AgentAccessibilityService`에는 수명주기 리스너 훅만 비파괴적으로 연결해 기존 호출부(`MainActivity`, `ReactAgent`, `ToolRegistry`, `EvalQueueRunner` 등)가 깨지지 않도록 유지한다. `AgentAccessibilityService.kt`의 기존 레거시 코드 제거(100줄 이하 Thin Shell 완성)는 모든 상위 모듈 전환이 끝나는 `app-shell` 단계에서 마무리한다.

## Architecture Decisions

- **점진적 교체 (Strangler Fig 방식)**: 새 패키지 `com.mystar.agent.device`를 먼저 독립적으로 구현해 빌드를 항상 초록색(성공) 상태로 유지하고, 구버전 코드(`ServiceStatus`, `TreeBoxOverlay`, `HitlOverlayHost`, `saveTreeSnapshotComparison` 등)는 `app-shell` 조립 시점에 제거한다.
- **불필요한 인터페이스 금지**: 구현체가 1개뿐인 클래스(`DeviceController`, `ScreenTreeSerializer`, `UiStabilizer`, `DeviceActionExecutor`, `ScreenNodeStore`, `AppCatalogProvider`)는 모두 구체 클래스로 구현한다.
- **단방향 경계 엄수**: `com.mystar.agent.device` 패키지는 안드로이드 SDK, Kotlin 표준 라이브러리, `kotlinx.coroutines`만 의존하며 `.core`, `.tracing`, `.interaction`, `.eval`, `.app` 및 기존 전역 싱글톤(`ServiceStatus`, `EvalQueueRunner`, `EvalExperimentConfig`, `ReactAgent`)을 전혀 import하지 않는다.
- **로그 및 오버레이 연동은 콜백 주입**: 내부 로그는 `android.util.Log`와 생성자 주입 콜백 `onLog: (String) -> Unit = {}`으로 처리하고, 박스 오버레이 갱신은 `onSnapshotCaptured: ((ScreenSnapshot) -> Unit)?` 훅으로 외부에 위임한다.
- **기존 출력/동작 100% 호환**: 압축 트리 포맷(`[n{id}] "{label}" tap edit progress scroll on/off`), Raw 트리 포맷, 안정화 상수(`pollMs = 200L`, `matchCount = 4`, `hardTimeoutMs = 15_000L`), `inputText`의 포커스 기반 안전 입력 규칙, `scrollNode`의 제스처 폴백 규칙을 그대로 보존한다.

## Dependency Graph

```text
DeviceModels.kt (TreeMode, StabilizeOutcome, UiBox, ScreenSnapshot)
    ├── ScreenNodeStore.kt (coords/labels/scrollRefs + recycle + 조회)
    │       ├── ScreenTreeSerializer.kt (COMPRESSED / RAW / rawComparison 직렬화)
    │       └── DeviceActionExecutor.kt (tap / input / scroll / global / openApp)
    ├── UiStabilizer.kt (지문 폴링 기반 UI 안정화 — ScreenNodeStore 독립)
    └── AppCatalogProvider.kt (설치된 런처 앱 목록 조회)
            │
            ▼
DeviceController.kt (위 부품 조립 + AccessibilityService 연결 상태 홀더)
            │
            ▼
AgentAccessibilityService.kt (수명주기 연결/해제 리스너 훅 추가)
```

## Task List

상세 작업 명세(수락 기준·검증 방법·대상 파일)는 [tasks/todo.md](./todo.md)에 기록한다.

### Phase 1: Foundation (기반 모델 및 노드 저장소)
- [ ] Task 1: `DeviceModels.kt` 공개 데이터 모델 정의
- [ ] Task 2: `ScreenNodeStore.kt` 노드 상태 저장소 및 `recycle` 관리 구현

### Checkpoint: Foundation
- [ ] `:app:assembleDebug` 빌드 성공 및 경계 import 검증

### Phase 2: Observation & Stabilization (화면 직렬화 및 안정화)
- [ ] Task 3: `ScreenTreeSerializer.kt` 압축/원본 트리 직렬화 구현
- [ ] Task 4: `UiStabilizer.kt` 지문 폴링 기반 UI 안정화 대기 구현

### Checkpoint: Observation & Stabilization
- [ ] `:app:assembleDebug` 및 `:app:lintDebug` 통과
- [ ] 기존 트리 출력 포맷 및 안정화 상수 100% 일치 대조 완료

### Phase 3: Actions & Catalog (기기 조작 및 앱 목록 조회)
- [ ] Task 5: `DeviceActionExecutor.kt` 탭·입력·스크롤·시스템 키·앱 실행 구현
- [ ] Task 6: `AppCatalogProvider.kt` 설치된 런처 앱 목록 조회 구현

### Checkpoint: Actions & Catalog
- [ ] `:app:assembleDebug` 통과 및 정적 경계 검증

### Phase 4: Controller & Service Hook (컨트롤러 조립 및 수명주기 훅 연결)
- [ ] Task 7: `DeviceController.kt` 공개 경계 API 조립 및 연결 상태 관리 구현
- [ ] Task 8: `AgentAccessibilityService.kt` 수명주기 리스너 훅 추가 (레거시 호환 유지)

### Checkpoint: Complete (`device-control` V1)
- [ ] `:app:assembleDebug` 및 `:app:lintDebug` 오류 없이 통과
- [ ] `com.mystar.agent.device` 정적 경계 검증 통과 (상위 모듈·전역 싱글톤 import 0건)
- [ ] 모든 `AccessibilityNodeInfo` 경로의 `try / finally { recycle() }` 점검 완료
- [ ] 사용자 리뷰 완료

## Risks and Mitigations

| Risk | Impact | Mitigation |
|------|--------|------------|
| `AccessibilityNodeInfo` `recycle()` 누락으로 인한 네이티브 메모리 누수 또는 시스템 서비스 장애 | High | `rootInActiveWindow`, `getChild(i)`, `findFocus(FOCUS_INPUT)`, `nodeScrollRefs`의 모든 획득 지점에 `try / finally` 패턴을 적용하고 Checkpoint에서 전수 점검한다. |
| 압축 트리 포맷이나 라벨 정제 규칙의 미세한 변경으로 LLM 프롬프트/평가 성능 저하 | High | `ScreenTreeSerializer`와 `UiStabilizer`의 상수(`MAX_LABEL_LEN = 40`, `minOf(depth, 4) * 2`, `200ms / 4회 / 15s`) 및 공백/따옴표 치환 로직을 기존 `AgentAccessibilityService`와 1:1 대조한다. |
| 기존 `com.mystar.agent.StabilizeOutcome`·`UiBox`와 새 `com.mystar.agent.device.*` 클래스명 중복으로 인한 import 혼선 | Med | V1 점진적 교체 기간 동안 새 모델은 `com.mystar.agent.device` 패키지 아래에만 두고, 기존 루트 패키지 모델은 `app-shell` 최종 정리 시점에 제거한다. |
| `AgentAccessibilityService` 축소(100줄 이하) 미완 상태로 착각할 위험 | Low | Task 8에서 수명주기 훅만 선반영함을 명시하고, 100줄 이하 Thin Shell 최종 정리는 `app-shell` 계획의 마감 조건으로 이월 기록한다. |

## Parallelization Opportunities

- **병렬 작업 가능**: Phase 1 완료 후 `ScreenTreeSerializer`(Task 3), `UiStabilizer`(Task 4), `DeviceActionExecutor`(Task 5), `AppCatalogProvider`(Task 6)는 서로 의존하지 않으므로 병렬 구현 가능하다.
- **순차 작업 필수**: `DeviceModels` → `ScreenNodeStore` → `DeviceController` → `AgentAccessibilityService` 훅 연결 순서는 의존성 체인이므로 순차 진행한다.

## Open Questions

- 없음 (기존 코드 교체 시점은 `SPEC-device-control.md` Open Question 1에서 **점진적 교체 → `app-shell` 단계에서 구버전 제거**로 확정됨).
