package com.mystar.agent.device

import android.accessibilityservice.AccessibilityService
import android.graphics.Point
import android.graphics.Rect
import android.util.DisplayMetrics
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.atomic.AtomicInteger

/**
 * AccessibilityNodeInfo 트리를 LLM 입력용 압축 텍스트 또는 디버깅용 원본 텍스트로 직렬화한다.
 * 외부 저장소 상태를 직접 변경하지 않고 스냅샷과 수집된 노드 기록 목록을 함께 반환한다.
 */
class ScreenTreeSerializer {

    /** 직렬화 결과 스냅샷과 함께 추출된 노드 기록 목록(소유권은 호출 측 저장소로 이전된다). */
    data class CaptureResult(
        val snapshot: ScreenSnapshot,
        val nodeRecords: List<NodeRecord>,
    )

    /**
     * 현재 활성 창의 화면 트리를 캡처해 스냅샷과 노드 기록 목록으로 반환한다.
     * 활성 창 루트가 없으면 null을 반환한다.
     */
    fun capture(
        service: AccessibilityService,
        mode: TreeMode = TreeMode.COMPRESSED,
        includeRawComparison: Boolean = false,
    ): CaptureResult? {
        val root = service.rootInActiveWindow ?: return null
        val displayMetrics = service.resources.displayMetrics
        val uiBoxes = mutableListOf<UiBox>()
        val nodeRecords = mutableListOf<NodeRecord>()
        val sb = StringBuilder()
        var rawComparison: String? = null
        val pkg = root.packageName?.toString()
        val counter = AtomicInteger(0)

        try {
            when (mode) {
                TreeMode.RAW -> {
                    buildRawNodeTree(
                        node = root,
                        sb = sb,
                        depth = 0,
                        recordMapping = true,
                        counter = counter,
                        nodeRecords = nodeRecords,
                    )
                }
                TreeMode.COMPRESSED -> {
                    buildCompressedTree(
                        node = root,
                        sb = sb,
                        depth = 0,
                        displayMetrics = displayMetrics,
                        counter = counter,
                        uiBoxes = uiBoxes,
                        nodeRecords = nodeRecords,
                    )
                    if (includeRawComparison) {
                        val rawSb = StringBuilder()
                        val cmpCounter = AtomicInteger(0)
                        buildRawNodeTree(
                            node = root,
                            sb = rawSb,
                            depth = 0,
                            recordMapping = false,
                            counter = cmpCounter,
                            nodeRecords = nodeRecords,
                        )
                        rawComparison = rawSb.toString()
                    }
                }
            }
        } catch (t: Throwable) {
            nodeRecords.forEach { it.scrollableNode?.recycle() }
            throw t
        } finally {
            root.recycle()
        }

        val snapshot = ScreenSnapshot(
            tree = sb.toString(),
            packageName = pkg,
            uiBoxes = uiBoxes.toList(),
            rawComparisonTree = rawComparison,
        )
        return CaptureResult(
            snapshot = snapshot,
            nodeRecords = nodeRecords.toList(),
        )
    }

    private fun buildCompressedTree(
        node: AccessibilityNodeInfo,
        sb: StringBuilder,
        depth: Int,
        displayMetrics: DisplayMetrics,
        counter: AtomicInteger,
        uiBoxes: MutableList<UiBox>,
        nodeRecords: MutableList<NodeRecord>,
    ) {
        if (!node.isVisibleToUser) {
            traverseCompressedChildren(node, sb, depth, displayMetrics, counter, uiBoxes, nodeRecords)
            return
        }

        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (bounds.isEmpty || isFullyOffScreen(bounds, displayMetrics)) {
            traverseCompressedChildren(node, sb, depth, displayMetrics, counter, uiBoxes, nodeRecords)
            return
        }

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val hasText = text.isNotEmpty()
        val hasDesc = desc.isNotEmpty()
        val isInteractive = node.isClickable || node.isScrollable || node.isEditable ||
            node.isCheckable || node.isLongClickable
        val isProgress = isProgressNode(node)
        val isMeaningful = hasText || hasDesc || isInteractive || isProgress

        if (isMeaningful) {
            val cx = (bounds.left + bounds.right) / 2
            val cy = (bounds.top + bounds.bottom) / 2
            val nodeId = "n${counter.incrementAndGet()}"

            val line = StringBuilder()
            repeat(minOf(depth, 4)) { line.append("  ") }
            line.append('[').append(nodeId).append("] ")

            val label = when {
                hasText -> sanitizeLabel(text)
                hasDesc -> sanitizeLabel(desc)
                else -> ""
            }
            if (label.isNotEmpty()) {
                line.append('"').append(label).append('"')
            }

            if (node.isClickable) line.append(" tap")
            if (node.isEditable) line.append(" edit")
            if (isProgress) line.append(" progress")
            if (node.isScrollable) line.append(" scroll")
            if (node.isCheckable) line.append(if (node.isChecked) " on" else " off")

            sb.append(line).append('\n')

            nodeRecords.add(
                NodeRecord(
                    nodeId = nodeId,
                    center = Point(cx, cy),
                    label = label,
                    scrollableNode = if (node.isScrollable) AccessibilityNodeInfo.obtain(node) else null,
                ),
            )

            val kind = when {
                node.isScrollable -> UiBox.Kind.SCROLL
                node.isClickable -> UiBox.Kind.TAP
                node.isEditable -> UiBox.Kind.EDIT
                node.isCheckable -> UiBox.Kind.CHECK
                else -> UiBox.Kind.GENERIC
            }
            uiBoxes.add(
                UiBox(
                    id = nodeId,
                    bounds = Rect(bounds),
                    label = label,
                    kind = kind,
                ),
            )
        }

        val childDepth = if (isMeaningful) depth + 1 else depth
        traverseCompressedChildren(node, sb, childDepth, displayMetrics, counter, uiBoxes, nodeRecords)
    }

    private fun traverseCompressedChildren(
        node: AccessibilityNodeInfo,
        sb: StringBuilder,
        depth: Int,
        displayMetrics: DisplayMetrics,
        counter: AtomicInteger,
        uiBoxes: MutableList<UiBox>,
        nodeRecords: MutableList<NodeRecord>,
    ) {
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                buildCompressedTree(child, sb, depth, displayMetrics, counter, uiBoxes, nodeRecords)
            } finally {
                child.recycle()
            }
        }
    }

    private fun buildRawNodeTree(
        node: AccessibilityNodeInfo,
        sb: StringBuilder,
        depth: Int,
        recordMapping: Boolean,
        counter: AtomicInteger,
        nodeRecords: MutableList<NodeRecord>,
    ) {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val nodeId = "n${counter.incrementAndGet()}"
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()

        if (recordMapping) {
            val cx = (bounds.left + bounds.right) / 2
            val cy = (bounds.top + bounds.bottom) / 2
            val label = when {
                text.isNotEmpty() -> sanitizeRawText(text)
                desc.isNotEmpty() -> sanitizeRawText(desc)
                else -> ""
            }
            nodeRecords.add(
                NodeRecord(
                    nodeId = nodeId,
                    center = Point(cx, cy),
                    label = label,
                    scrollableNode = if (node.isScrollable) AccessibilityNodeInfo.obtain(node) else null,
                ),
            )
        }

        val line = StringBuilder()
        repeat(depth) { line.append("  ") }
        line.append('[').append(nodeId).append("] ")
        line.append(node.className?.toString().orEmpty().ifEmpty { "View" })
        node.viewIdResourceName?.takeIf { it.isNotBlank() }?.let {
            line.append(" id=").append(it)
        }
        line.append(" bounds=(")
            .append(bounds.left).append(',').append(bounds.top).append(',')
            .append(bounds.right).append(',').append(bounds.bottom).append(')')
        line.append(" vis=").append(node.isVisibleToUser)
        if (text.isNotEmpty()) line.append(" text=\"").append(sanitizeRawText(text)).append('"')
        if (desc.isNotEmpty()) line.append(" desc=\"").append(sanitizeRawText(desc)).append('"')
        if (node.isClickable) line.append(" clickable")
        if (node.isLongClickable) line.append(" longClickable")
        if (node.isEditable) line.append(" editable")
        if (node.isScrollable) line.append(" scrollable")
        if (node.isCheckable) line.append(if (node.isChecked) " checked" else " checkable")
        if (node.isEnabled) line.append(" enabled")
        if (node.isFocusable) line.append(" focusable")
        if (node.isFocused) line.append(" focused")
        if (node.isSelected) line.append(" selected")
        sb.append(line).append('\n')

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                buildRawNodeTree(child, sb, depth + 1, recordMapping, counter, nodeRecords)
            } finally {
                child.recycle()
            }
        }
    }

    private fun isProgressNode(node: AccessibilityNodeInfo): Boolean {
        val className = node.className?.toString().orEmpty()
        return className.contains("ProgressBar")
    }

    private fun isFullyOffScreen(bounds: Rect, dm: DisplayMetrics): Boolean =
        bounds.right <= 0 ||
            bounds.bottom <= 0 ||
            bounds.left >= dm.widthPixels ||
            bounds.top >= dm.heightPixels

    private fun sanitizeLabel(raw: String): String {
        val cleaned = raw
            .replace('\n', ' ')
            .replace('\r', ' ')
            .replace('"', '\'')
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (cleaned.length > MAX_LABEL_LEN) {
            cleaned.take(MAX_LABEL_LEN) + ".."
        } else {
            cleaned
        }
    }

    private fun sanitizeRawText(raw: String): String =
        raw.replace('\n', ' ').replace('\r', ' ').replace('"', '\'')

    companion object {
        private const val MAX_LABEL_LEN = 40
    }
}
