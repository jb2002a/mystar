package com.mystar.agent.device

import android.graphics.Rect

/**
 * 화면 트리 직렬화 모드.
 * 어블레이션 실험 및 디버깅 시 압축 트리와 원본 트리를 동일한 경계 API로 전환하기 위해 사용한다.
 */
enum class TreeMode(val apiName: String) {
    COMPRESSED("compressed"),
    RAW("raw"),
}

/**
 * 기기 조작 후 UI 안정화 대기 결과.
 * 화면이 멈춘 정상 상태(QUIET)와 시간 초과(HARD_TIMEOUT)를 상위 루프가 구분해 대응하기 위해 사용한다.
 */
enum class StabilizeOutcome {
    QUIET,
    HARD_TIMEOUT,
}

/**
 * 화면 트리 노드 하나의 시각적 경계와 역할 정보.
 * 오버레이 모듈이 접근성 내부 구현을 알지 않고도 노드 박스를 그릴 수 있도록 경계 모델로 제공한다.
 */
data class UiBox(
    val id: String,
    val bounds: Rect,
    val label: String,
    val kind: Kind,
) {
    enum class Kind { TAP, EDIT, SCROLL, CHECK, GENERIC }
}

/**
 * 한 번의 화면 캡처 결과를 묶은 스냅샷.
 * 직렬화된 트리 문자열과 함께 패키지명, 박스 목록, 선택적 원본 비교 트리를 한 번에 전달하기 위해 사용한다.
 */
data class ScreenSnapshot(
    val tree: String,
    val packageName: String?,
    val uiBoxes: List<UiBox>,
    /** includeRawComparison=true로 캡처했을 때만 채워지는 원본 트리 (압축률 비교 기록용). */
    val rawComparisonTree: String? = null,
)
