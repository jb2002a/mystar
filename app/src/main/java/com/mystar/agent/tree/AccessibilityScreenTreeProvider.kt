package com.mystar.agent.tree

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.mystar.agent.service.AccessibilityConnection
import com.mystar.agent.service.AgentAccessibilityService

/**
 * AgentAccessibilityService에서 AccessibilityNodeInfo를 순수 TreeNodeData로 복사한 뒤
 * 안전하게 recycle하고 ScreenTreeBuilder에 위임한다.
 */
class AccessibilityScreenTreeProvider(
    private val connection: AccessibilityConnection<AgentAccessibilityService>,
    private val stabilizer: UiStabilizer = UiStabilizer(),
) : ScreenTreeProvider {

    override fun capture(mode: TreeMode): ScreenSnapshot {
        val service = connection.requireService()
        val root = service.activeRoot() ?: return ScreenSnapshot.empty(mode)
        val dm = service.displayMetrics
        val packageName: String?
        val rootData: TreeNodeData
        try {
            packageName = root.packageName?.toString()
            rootData = snapshotNode(root, depth = 0)
        } finally {
            root.recycle()
        }
        return ScreenTreeBuilder.build(
            root = rootData,
            mode = mode,
            packageName = packageName,
            screenWidth = dm.widthPixels,
            screenHeight = dm.heightPixels,
        )
    }

    override suspend fun waitForPackage(packageName: String) {
        connection.requireService()
        stabilizer.waitForPackage(packageName) {
            connection.requireService().activePackageName()
        }
    }

    override suspend fun waitForStable() {
        connection.requireService()
        stabilizer.waitForStable { captureSettleSnapshot() }
    }

    private fun captureSettleSnapshot(): SettleSnapshot? {
        val service = connection.requireService()
        val root = service.activeRoot() ?: return null
        val dm = service.displayMetrics
        val rootData = try {
            snapshotNode(root, depth = 0)
        } finally {
            root.recycle()
        }
        return ScreenTreeBuilder.buildSettleSnapshot(
            root = rootData,
            screenWidth = dm.widthPixels,
            screenHeight = dm.heightPixels,
        )
    }

    private fun snapshotNode(node: AccessibilityNodeInfo, depth: Int): TreeNodeData {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val children = if (depth >= MAX_DEPTH) {
            emptyList()
        } else {
            buildList(node.childCount) {
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    try {
                        add(snapshotNode(child, depth + 1))
                    } finally {
                        child.recycle()
                    }
                }
            }
        }
        val rangeInfo = node.rangeInfo?.let { info ->
            if (info.max > info.min) {
                NodeRangeInfo(
                    min = info.min,
                    max = info.max,
                    current = info.current,
                )
            } else {
                null
            }
        }
        return TreeNodeData(
            className = node.className?.toString().orEmpty(),
            viewIdResourceName = node.viewIdResourceName,
            text = node.text?.toString().orEmpty(),
            contentDescription = node.contentDescription?.toString().orEmpty(),
            bounds = NodeBounds(rect.left, rect.top, rect.right, rect.bottom),
            isVisibleToUser = node.isVisibleToUser,
            isClickable = node.isClickable,
            isLongClickable = node.isLongClickable,
            isEditable = node.isEditable,
            isScrollable = node.isScrollable,
            isCheckable = node.isCheckable,
            isChecked = node.isChecked,
            isEnabled = node.isEnabled,
            isFocusable = node.isFocusable,
            isFocused = node.isFocused,
            isSelected = node.isSelected,
            rangeInfo = rangeInfo,
            children = children,
        )
    }

    companion object {
        private const val MAX_DEPTH = 64
    }
}
