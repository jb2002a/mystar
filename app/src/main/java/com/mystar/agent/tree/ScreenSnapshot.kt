package com.mystar.agent.tree

enum class TreeMode { COMPRESSED, RAW }

data class NodeBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val isEmpty: Boolean get() = left >= right || top >= bottom
}

enum class NodeKind {
    TAP,
    EDIT,
    SCROLL,
    CHECK,
    SLIDER,
    GENERIC,
}

data class NodeTarget(
    val id: Int,
    val bounds: NodeBounds,
    val label: String,
    val kind: NodeKind,
    val rangeInfo: NodeRangeInfo? = null,
)

data class ScreenSnapshot(
    val text: String,
    val nodes: Map<Int, NodeTarget>,
    val packageName: String?,
    val mode: TreeMode,
) {
    companion object {
        fun empty(mode: TreeMode, packageName: String? = null): ScreenSnapshot =
            ScreenSnapshot(
                text = "",
                nodes = emptyMap(),
                packageName = packageName,
                mode = mode,
            )
    }
}

interface ScreenTreeProvider {
    /** 접근성 서비스 끊김 시 예외 throw, 루트 노드가 비어 있으면 빈 ScreenSnapshot 반환. */
    fun capture(mode: TreeMode): ScreenSnapshot
    suspend fun waitForPackage(packageName: String) {}
    suspend fun waitForStable()
}
