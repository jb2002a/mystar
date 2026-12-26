package com.mystar.agent.tree

/** 슬라이더(SeekBar 등)의 범위 및 현재 값 정보. */
data class NodeRangeInfo(
    val min: Float,
    val max: Float,
    val current: Float,
)

/** AccessibilityNodeInfo에서 분리한 순수 Kotlin 트리 노드 데이터. JVM 단위 테스트에서 직접 생성한다. */
data class TreeNodeData(
    val className: String = "",
    val viewIdResourceName: String? = null,
    val text: String = "",
    val contentDescription: String = "",
    val bounds: NodeBounds = NodeBounds(0, 0, 0, 0),
    val isVisibleToUser: Boolean = true,
    val isClickable: Boolean = false,
    val isLongClickable: Boolean = false,
    val isEditable: Boolean = false,
    val isScrollable: Boolean = false,
    val isCheckable: Boolean = false,
    val isChecked: Boolean = false,
    val isEnabled: Boolean = true,
    val isFocusable: Boolean = false,
    val isFocused: Boolean = false,
    val isSelected: Boolean = false,
    val rangeInfo: NodeRangeInfo? = null,
    val children: List<TreeNodeData> = emptyList(),
)
