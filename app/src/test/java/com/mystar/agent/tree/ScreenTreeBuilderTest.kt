package com.mystar.agent.tree

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenTreeBuilderTest {

    private val screenW = 1080
    private val screenH = 2400

    @Test
    fun build_withNullRoot_returnsEmptySnapshot() {
        val snapshot = ScreenTreeBuilder.build(
            root = null,
            mode = TreeMode.COMPRESSED,
            packageName = "com.example.app",
            screenWidth = screenW,
            screenHeight = screenH,
        )

        assertEquals("", snapshot.text)
        assertTrue(snapshot.nodes.isEmpty())
        assertEquals("com.example.app", snapshot.packageName)
        assertEquals(TreeMode.COMPRESSED, snapshot.mode)
    }

    @Test
    fun compressed_prunesEmptyWrapperAndPreservesChildWithoutIndent() {
        val root = TreeNodeData(
            className = "android.widget.FrameLayout",
            bounds = NodeBounds(0, 0, 1080, 2400),
            children = listOf(
                TreeNodeData(
                    className = "android.widget.TextView",
                    text = "설정",
                    bounds = NodeBounds(100, 200, 300, 280),
                    isClickable = true,
                ),
            ),
        )

        val snapshot = ScreenTreeBuilder.build(root, TreeMode.COMPRESSED, "com.android.settings", screenW, screenH)

        assertEquals("[n1] \"설정\" tap\n", snapshot.text)
        assertEquals(1, snapshot.nodes.size)
        val node = snapshot.nodes.getValue(1)
        assertEquals(1, node.id)
        assertEquals("설정", node.label)
        assertEquals(NodeKind.TAP, node.kind)
        assertEquals(200, node.bounds.centerX)
        assertEquals(240, node.bounds.centerY)
    }

    @Test
    fun compressed_skipsInvisibleAndOffscreenNodes_butTraversesChildren() {
        val root = TreeNodeData(
            className = "FrameLayout",
            bounds = NodeBounds(0, 0, 1080, 2400),
            children = listOf(
                TreeNodeData(
                    text = "숨겨진 부모",
                    bounds = NodeBounds(0, 0, 500, 500),
                    isVisibleToUser = false,
                    children = listOf(
                        TreeNodeData(
                            text = "보이는 자식",
                            bounds = NodeBounds(10, 10, 200, 60),
                        ),
                    ),
                ),
                TreeNodeData(
                    text = "화면 밖",
                    bounds = NodeBounds(1200, 100, 1400, 200),
                    isClickable = true,
                ),
                TreeNodeData(
                    text = "빈 박스",
                    bounds = NodeBounds(10, 10, 10, 100),
                    isClickable = true,
                ),
            ),
        )

        val snapshot = ScreenTreeBuilder.build(root, TreeMode.COMPRESSED, "pkg", screenW, screenH)

        assertEquals("[n1] \"보이는 자식\"\n", snapshot.text)
        assertEquals(1, snapshot.nodes.size)
        assertEquals("보이는 자식", snapshot.nodes.getValue(1).label)
    }

    @Test
    fun compressed_sanitizesAndTruncatesLongLabels() {
        val longText = "가".repeat(45)
        val root = TreeNodeData(
            bounds = NodeBounds(0, 0, 1000, 1000),
            children = listOf(
                TreeNodeData(
                    text = "첫줄\n둘째 \"인용\"   공백",
                    bounds = NodeBounds(0, 0, 400, 80),
                ),
                TreeNodeData(
                    contentDescription = longText,
                    bounds = NodeBounds(0, 100, 400, 180),
                ),
            ),
        )

        val snapshot = ScreenTreeBuilder.build(root, TreeMode.COMPRESSED, "pkg", screenW, screenH)

        val expectedTruncated = "가".repeat(40) + ".."
        assertEquals(
            "[n1] \"첫줄 둘째 '인용' 공백\"\n[n2] \"$expectedTruncated\"\n",
            snapshot.text,
        )
        assertEquals(expectedTruncated, snapshot.nodes.getValue(2).label)
    }

    @Test
    fun compressed_capsIndentationAndRendersAllFlags() {
        fun wrap(depth: Int, leaf: TreeNodeData): TreeNodeData {
            if (depth == 0) return leaf
            return TreeNodeData(
                text = "L$depth",
                bounds = NodeBounds(0, 0, 500, 500),
                isScrollable = depth == 5,
                children = listOf(wrap(depth - 1, leaf)),
            )
        }

        val leaf = TreeNodeData(
            className = "android.widget.ProgressBar",
            text = "로딩",
            bounds = NodeBounds(10, 10, 100, 100),
            isClickable = true,
            isEditable = true,
            isCheckable = true,
            isChecked = true,
        )
        val root = wrap(5, leaf)

        val snapshot = ScreenTreeBuilder.build(root, TreeMode.COMPRESSED, "pkg", screenW, screenH)
        val lines = snapshot.text.trimEnd('\n').lines()

        assertEquals(6, lines.size)
        assertTrue(lines.first().startsWith("[n1] \"L5\" scroll"))
        assertEquals("        [n6] \"로딩\" tap edit progress on", lines.last())
        assertEquals(NodeKind.SCROLL, snapshot.nodes.getValue(1).kind)
        assertEquals(NodeKind.TAP, snapshot.nodes.getValue(6).kind)
    }

    @Test
    fun raw_keepsInvisibleNodesAndRecordsAllTargets() {
        val root = TreeNodeData(
            className = "",
            viewIdResourceName = "com.example:id/root",
            bounds = NodeBounds(0, 0, 1080, 2400),
            isVisibleToUser = true,
            children = listOf(
                TreeNodeData(
                    className = "android.widget.Button",
                    contentDescription = "닫기\n버튼",
                    bounds = NodeBounds(0, 0, 0, 0),
                    isVisibleToUser = false,
                    isClickable = true,
                    isCheckable = true,
                    isChecked = false,
                    isFocusable = true,
                ),
            ),
        )

        val snapshot = ScreenTreeBuilder.build(root, TreeMode.RAW, "com.example", screenW, screenH)

        assertEquals(TreeMode.RAW, snapshot.mode)
        assertEquals(2, snapshot.nodes.size)
        assertTrue(snapshot.text.contains("[n1] View id=com.example:id/root bounds=(0,0,1080,2400) vis=true enabled"))
        assertTrue(snapshot.text.contains("  [n2] android.widget.Button bounds=(0,0,0,0) vis=false desc=\"닫기 버튼\" clickable checkable enabled focusable"))
        assertEquals("닫기 버튼", snapshot.nodes.getValue(2).label)
        assertFalse(snapshot.nodes.getValue(2).bounds.centerX != 0)
    }

    @Test
    fun compressedAndRaw_renderSliderWithRangeInfo() {
        val root = TreeNodeData(
            className = "android.widget.LinearLayout",
            bounds = NodeBounds(0, 0, 1080, 1000),
            children = listOf(
                TreeNodeData(
                    className = "android.widget.SeekBar",
                    contentDescription = "통화 볼륨,",
                    bounds = NodeBounds(174, 833, 300, 959),
                    rangeInfo = NodeRangeInfo(min = 1f, max = 15f, current = 3f),
                ),
                TreeNodeData(
                    className = "android.widget.SeekBar",
                    contentDescription = "밝기",
                    bounds = NodeBounds(100, 500, 900, 600),
                ),
            ),
        )

        val compressed = ScreenTreeBuilder.build(root, TreeMode.COMPRESSED, "com.android.settings", screenW, screenH)
        assertEquals(
            "[n1] \"통화 볼륨,\" slider(3/1..15)\n[n2] \"밝기\" slider\n",
            compressed.text,
        )
        assertEquals(NodeKind.SLIDER, compressed.nodes.getValue(1).kind)
        assertEquals(NodeRangeInfo(1f, 15f, 3f), compressed.nodes.getValue(1).rangeInfo)
        assertEquals(NodeKind.SLIDER, compressed.nodes.getValue(2).kind)

        val raw = ScreenTreeBuilder.build(root, TreeMode.RAW, "com.android.settings", screenW, screenH)
        assertTrue(raw.text.contains("range=3/1..15"))
    }
}
