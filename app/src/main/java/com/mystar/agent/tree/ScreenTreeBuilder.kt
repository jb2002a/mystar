package com.mystar.agent.tree

import java.util.Locale

/**
 * 순수 Kotlin 접근성 트리 직렬화기.
 * COMPRESSED: 가시성·화면 내·의미 있는 노드 중심으로 가지치기하고 깊이 들여쓰기를 4단계로 제한한다.
 * RAW: 비가시·빈 bounds 노드까지 전체 원본 트리를 직렬화한다.
 */
object ScreenTreeBuilder {

    const val MAX_LABEL_LEN = 40
    private const val MAX_COMPRESSED_INDENT = 4

    fun build(
        root: TreeNodeData?,
        mode: TreeMode,
        packageName: String?,
        screenWidth: Int,
        screenHeight: Int,
    ): ScreenSnapshot {
        if (root == null) return ScreenSnapshot.empty(mode, packageName)

        val sb = StringBuilder()
        val nodes = linkedMapOf<Int, NodeTarget>()
        var nextId = 0

        when (mode) {
            TreeMode.COMPRESSED -> appendCompressed(
                node = root,
                sb = sb,
                nodes = nodes,
                depth = 0,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                allocateId = { ++nextId },
            )
            TreeMode.RAW -> appendRaw(
                node = root,
                sb = sb,
                nodes = nodes,
                depth = 0,
                allocateId = { ++nextId },
            )
        }

        return ScreenSnapshot(
            text = sb.toString(),
            nodes = nodes,
            packageName = packageName,
            mode = mode,
        )
    }

    /**
     * UI 안정화 폴링용 라벨+종류 지문 스냅샷을 생성한다.
     * 루트가 null이면 null을 반환한다.
     */
    fun buildSettleSnapshot(
        root: TreeNodeData?,
        screenWidth: Int,
        screenHeight: Int,
    ): SettleSnapshot? {
        if (root == null) return null
        val sb = StringBuilder()
        var meaningfulCount = 0
        var hasProgress = false
        appendSettleFingerprint(
            node = root,
            sb = sb,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            onMeaningful = { meaningfulCount++ },
            onProgress = { hasProgress = true },
        )
        return SettleSnapshot(
            fingerprint = sb.toString(),
            meaningfulCount = meaningfulCount,
            hasProgress = hasProgress,
        )
    }

    private fun appendSettleFingerprint(
        node: TreeNodeData,
        sb: StringBuilder,
        screenWidth: Int,
        screenHeight: Int,
        onMeaningful: () -> Unit,
        onProgress: () -> Unit,
    ) {
        if (!node.isVisibleToUser || node.bounds.isEmpty || isFullyOffScreen(node.bounds, screenWidth, screenHeight)) {
            for (child in node.children) {
                appendSettleFingerprint(child, sb, screenWidth, screenHeight, onMeaningful, onProgress)
            }
            return
        }

        val text = node.text.trim()
        val desc = node.contentDescription.trim()
        val hasText = text.isNotEmpty()
        val hasDesc = desc.isNotEmpty()
        val isSlider = isSliderNode(node)
        val isInteractive = node.isClickable || node.isScrollable || node.isEditable ||
            node.isCheckable || node.isLongClickable || isSlider
        val isProgress = node.className.contains("ProgressBar")
        val isMeaningful = hasText || hasDesc || isInteractive || isProgress

        if (isMeaningful) {
            val label = when {
                hasText -> sanitizeLabel(text)
                hasDesc -> sanitizeLabel(desc)
                else -> ""
            }
            if (label.isNotEmpty()) {
                sb.append('"').append(label).append('"')
            }
            if (node.isClickable) sb.append(" tap")
            if (node.isEditable) sb.append(" edit")
            if (isProgress) {
                sb.append(" progress")
                onProgress()
            }
            if (isSlider) sb.append(formatSliderTag(node.rangeInfo))
            if (node.isScrollable) sb.append(" scroll")
            if (node.isCheckable) sb.append(if (node.isChecked) " on" else " off")
            sb.append('\n')
            onMeaningful()
        }

        for (child in node.children) {
            appendSettleFingerprint(child, sb, screenWidth, screenHeight, onMeaningful, onProgress)
        }
    }

    private fun appendCompressed(
        node: TreeNodeData,
        sb: StringBuilder,
        nodes: MutableMap<Int, NodeTarget>,
        depth: Int,
        screenWidth: Int,
        screenHeight: Int,
        allocateId: () -> Int,
    ) {
        if (!node.isVisibleToUser || node.bounds.isEmpty || isFullyOffScreen(node.bounds, screenWidth, screenHeight)) {
            for (child in node.children) {
                appendCompressed(child, sb, nodes, depth, screenWidth, screenHeight, allocateId)
            }
            return
        }

        val text = node.text.trim()
        val desc = node.contentDescription.trim()
        val hasText = text.isNotEmpty()
        val hasDesc = desc.isNotEmpty()
        val isSlider = isSliderNode(node)
        val isInteractive = node.isClickable || node.isScrollable || node.isEditable ||
            node.isCheckable || node.isLongClickable || isSlider
        val isProgress = node.className.contains("ProgressBar")
        val isMeaningful = hasText || hasDesc || isInteractive || isProgress

        if (isMeaningful) {
            val id = allocateId()
            val label = when {
                hasText -> sanitizeLabel(text)
                hasDesc -> sanitizeLabel(desc)
                else -> ""
            }
            val kind = nodeKindOf(node)
            nodes[id] = NodeTarget(
                id = id,
                bounds = node.bounds,
                label = label,
                kind = kind,
                rangeInfo = node.rangeInfo,
            )

            repeat(minOf(depth, MAX_COMPRESSED_INDENT)) { sb.append("  ") }
            sb.append("[n").append(id).append("] ")
            if (label.isNotEmpty()) {
                sb.append('"').append(label).append('"')
            }
            if (node.isClickable) sb.append(" tap")
            if (node.isEditable) sb.append(" edit")
            if (isProgress) sb.append(" progress")
            if (isSlider) sb.append(formatSliderTag(node.rangeInfo))
            if (node.isScrollable) sb.append(" scroll")
            if (node.isCheckable) sb.append(if (node.isChecked) " on" else " off")
            sb.append('\n')
        }

        val childDepth = if (isMeaningful) depth + 1 else depth
        for (child in node.children) {
            appendCompressed(child, sb, nodes, childDepth, screenWidth, screenHeight, allocateId)
        }
    }

    private fun appendRaw(
        node: TreeNodeData,
        sb: StringBuilder,
        nodes: MutableMap<Int, NodeTarget>,
        depth: Int,
        allocateId: () -> Int,
    ) {
        val id = allocateId()
        val text = node.text.trim()
        val desc = node.contentDescription.trim()
        val label = when {
            text.isNotEmpty() -> sanitizeRawText(text)
            desc.isNotEmpty() -> sanitizeRawText(desc)
            else -> ""
        }
        nodes[id] = NodeTarget(
            id = id,
            bounds = node.bounds,
            label = label,
            kind = nodeKindOf(node),
            rangeInfo = node.rangeInfo,
        )

        repeat(depth) { sb.append("  ") }
        sb.append("[n").append(id).append("] ")
        sb.append(node.className.ifEmpty { "View" })
        node.viewIdResourceName?.takeIf { it.isNotBlank() }?.let {
            sb.append(" id=").append(it)
        }
        sb.append(" bounds=(")
            .append(node.bounds.left).append(',').append(node.bounds.top).append(',')
            .append(node.bounds.right).append(',').append(node.bounds.bottom).append(')')
        sb.append(" vis=").append(node.isVisibleToUser)
        if (text.isNotEmpty()) sb.append(" text=\"").append(sanitizeRawText(text)).append('"')
        if (desc.isNotEmpty()) sb.append(" desc=\"").append(sanitizeRawText(desc)).append('"')
        if (node.isClickable) sb.append(" clickable")
        if (node.isLongClickable) sb.append(" longClickable")
        if (node.isEditable) sb.append(" editable")
        if (node.isScrollable) sb.append(" scrollable")
        if (node.isCheckable) sb.append(if (node.isChecked) " checked" else " checkable")
        if (node.isEnabled) sb.append(" enabled")
        if (node.isFocusable) sb.append(" focusable")
        if (node.isFocused) sb.append(" focused")
        if (node.isSelected) sb.append(" selected")
        node.rangeInfo?.let { info ->
            sb.append(" range=")
                .append(formatNumber(info.current)).append('/')
                .append(formatNumber(info.min)).append("..")
                .append(formatNumber(info.max))
        }
        sb.append('\n')

        for (child in node.children) {
            appendRaw(child, sb, nodes, depth + 1, allocateId)
        }
    }

    private fun isSliderNode(node: TreeNodeData): Boolean =
        node.rangeInfo != null || node.className.contains("SeekBar")

    private fun formatSliderTag(rangeInfo: NodeRangeInfo?): String =
        if (rangeInfo != null) {
            " slider(${formatNumber(rangeInfo.current)}/${formatNumber(rangeInfo.min)}..${formatNumber(rangeInfo.max)})"
        } else {
            " slider"
        }

    private fun formatNumber(value: Float): String {
        val asInt = value.toInt()
        if (value == asInt.toFloat()) return asInt.toString()
        return String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')
    }

    private fun nodeKindOf(node: TreeNodeData): NodeKind = when {
        isSliderNode(node) -> NodeKind.SLIDER
        node.isScrollable -> NodeKind.SCROLL
        node.isClickable -> NodeKind.TAP
        node.isEditable -> NodeKind.EDIT
        node.isCheckable -> NodeKind.CHECK
        else -> NodeKind.GENERIC
    }

    private fun isFullyOffScreen(bounds: NodeBounds, screenWidth: Int, screenHeight: Int): Boolean =
        bounds.right <= 0 ||
            bounds.bottom <= 0 ||
            bounds.left >= screenWidth ||
            bounds.top >= screenHeight

    internal fun sanitizeLabel(raw: String): String {
        val cleaned = raw
            .replace('\n', ' ')
            .replace('\r', ' ')
            .replace('"', '\'')
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        return if (cleaned.length > MAX_LABEL_LEN) {
            cleaned.take(MAX_LABEL_LEN) + ".."
        } else {
            cleaned
        }
    }

    private fun sanitizeRawText(raw: String): String =
        raw.replace('\n', ' ').replace('\r', ' ').replace('"', '\'')

    private val WHITESPACE_REGEX = Regex("\\s+")
}
