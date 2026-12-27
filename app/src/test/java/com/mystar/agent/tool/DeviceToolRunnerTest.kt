package com.mystar.agent.tool

import com.mystar.agent.service.AccessibilityConnection
import com.mystar.agent.service.AccessibilityDisconnectedException
import com.mystar.agent.service.AgentAccessibilityService
import com.mystar.agent.tree.NodeBounds
import com.mystar.agent.tree.NodeKind
import com.mystar.agent.tree.NodeTarget
import com.mystar.agent.tree.ScreenSnapshot
import com.mystar.agent.tree.TreeMode
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceToolRunnerTest {

    private class FakeHitlPrompter(private val answer: AskUserAnswer) : HitlPrompter {
        var lastQuestion: String? = null
        override suspend fun ask(question: String): AskUserAnswer {
            lastQuestion = question
            return answer
        }
    }

    private fun runner(answer: AskUserAnswer = AskUserAnswer.Success()): Pair<DeviceToolRunner, FakeHitlPrompter> {
        val prompter = FakeHitlPrompter(answer)
        val runner = DeviceToolRunner(
            connection = AccessibilityConnection<AgentAccessibilityService>(),
            hitlPrompter = prompter,
        )
        return runner to prompter
    }

    private fun sampleSnapshot(): ScreenSnapshot = ScreenSnapshot(
        text = "[n1] \"보내기\" tap\n",
        nodes = mapOf(
            1 to NodeTarget(1, NodeBounds(100, 200, 300, 400), "보내기", NodeKind.TAP),
        ),
        packageName = "com.example",
        mode = TreeMode.COMPRESSED,
    )

    @Test
    fun wait_delaysConfiguredDurationAndReturnsSuccess() = runTest {
        val (runner, _) = runner()
        val before = currentTime

        val result = runner.execute(
            "wait",
            """{"reason":"스플래시 로딩 대기"}""",
            sampleSnapshot(),
        )

        val elapsed = currentTime - before
        assertTrue(result is ToolResult.Success)
        assertEquals(DeviceToolRunner.DEFAULT_WAIT_DURATION_MS, elapsed)
        assertTrue(result.output.contains("3000ms"))
    }

    @Test
    fun askUser_approved_returnsSuccess() = runTest {
        val (runner, prompter) = runner(AskUserAnswer.Success("approved"))

        val result = runner.execute(
            "ask_user",
            """{"question":"전송할까요?","reason":"전송 확인"}""",
            sampleSnapshot(),
        )

        assertEquals("전송할까요?", prompter.lastQuestion)
        assertTrue(result is ToolResult.Success)
        assertTrue(result.output.contains("approved"))
    }

    @Test
    fun askUser_rejected_returnsFailed() = runTest {
        val (runner, _) = runner(AskUserAnswer.Failed(HitlFailReason.REJECTED))

        val result = runner.execute(
            "ask_user",
            """{"question":"결제할까요?","reason":"결제 확인"}""",
            sampleSnapshot(),
        )

        assertTrue(result is ToolResult.Failed)
        assertTrue(result.output.contains("rejected"))
    }

    @Test
    fun askUser_timeout_returnsFailed() = runTest {
        val (runner, _) = runner(AskUserAnswer.Failed(HitlFailReason.TIMEOUT))

        val result = runner.execute(
            "ask_user",
            """{"question":"결제할까요?","reason":"결제 확인"}""",
            sampleSnapshot(),
        )

        assertTrue(result is ToolResult.Failed)
        assertTrue(result.output.contains("초과"))
    }

    @Test
    fun askUser_cancelled_returnsStopAborted() = runTest {
        val (runner, _) = runner(AskUserAnswer.Failed(HitlFailReason.CANCELLED))

        val result = runner.execute(
            "ask_user",
            """{"question":"결제할까요?","reason":"결제 확인"}""",
            sampleSnapshot(),
        )

        assertTrue(result is ToolResult.Stop)
        assertTrue((result as ToolResult.Stop).reason is StopReason.Aborted)
    }

    @Test
    fun finish_usesSummaryOrDefaultFallback() = runTest {
        val (runner, _) = runner()

        val withSummary = runner.execute(
            "finish",
            """{"summary":"완료했습니다.","reason":"종료"}""",
            sampleSnapshot(),
        )
        assertEquals(
            StopReason.Finished("완료했습니다."),
            (withSummary as ToolResult.Stop).reason,
        )

        val emptySummary = runner.execute(
            "finish",
            """{"summary":"  ","reason":"종료"}""",
            sampleSnapshot(),
        )
        assertEquals(
            StopReason.Finished(DeviceToolRunner.DEFAULT_FINISH_SUMMARY),
            (emptySummary as ToolResult.Stop).reason,
        )
    }

    @Test
    fun execute_unknownToolOrInvalidArgs_returnsFailed() = runTest {
        val (runner, _) = runner()

        val unknown = runner.execute("no_such_tool", "{}", sampleSnapshot())
        assertTrue(unknown is ToolResult.Failed)

        val badJson = runner.execute("open_app", "{broken", sampleSnapshot())
        assertTrue(badJson is ToolResult.Failed)

        val missingPkg = runner.execute("open_app", """{"reason":"앱 열기"}""", sampleSnapshot())
        assertTrue(missingPkg is ToolResult.Failed)

        val missingNode = runner.execute("tap_node", """{"node_id":"n99","reason":"탭"}""", sampleSnapshot())
        assertTrue(missingNode is ToolResult.Failed)

        val badDir = runner.execute("scroll", """{"direction":"diagonal","reason":"스크롤"}""", sampleSnapshot())
        assertTrue(badDir is ToolResult.Failed)

        val badPercent = runner.execute(
            "set_slider",
            """{"node_id":"n1","percent":"120","reason":"범위 초과"}""",
            sampleSnapshot(),
        )
        assertTrue(badPercent is ToolResult.Failed)

        val missingSliderNode = runner.execute(
            "set_slider",
            """{"node_id":"n99","percent":"100","reason":"없는 노드"}""",
            sampleSnapshot(),
        )
        assertTrue(missingSliderNode is ToolResult.Failed)
    }

    @Test(expected = AccessibilityDisconnectedException::class)
    fun setSlider_whenServiceDisconnected_throws() = runTest {
        val (runner, _) = runner()

        runner.execute(
            "set_slider",
            """{"node_id":"n1","percent":"100","reason":"슬라이더 조절"}""",
            sampleSnapshot(),
        )
    }

    @Test(expected = AccessibilityDisconnectedException::class)
    fun tapNode_whenServiceDisconnected_throws() = runTest {
        val (runner, _) = runner()

        runner.execute(
            "tap_node",
            """{"node_id":"n1","reason":"보내기 탭"}""",
            sampleSnapshot(),
        )
    }

    @Test
    fun computeSwipePoints_matchesAllFourDirections() {
        val bounds = NodeBounds(0, 0, 1000, 1000)

        val down = DeviceToolRunner.computeSwipePoints(bounds, "down")
        assertTrue(down.startY > down.endY)
        assertEquals(500, down.startX)

        val up = DeviceToolRunner.computeSwipePoints(bounds, "up")
        assertTrue(up.startY < up.endY)

        val right = DeviceToolRunner.computeSwipePoints(bounds, "right")
        assertTrue(right.startX > right.endX)
        assertEquals(500, right.startY)

        val left = DeviceToolRunner.computeSwipePoints(bounds, "left")
        assertTrue(left.startX < left.endX)
    }

    @Test
    fun appCatalogFormat_filtersSelfDeduplicatesAndSorts() {
        val formatted = AndroidAppCatalog.formatCatalog(
            entries = listOf(
                "설정" to "com.android.settings",
                "MyStar" to "com.mystar.agent",
                "네이버" to "com.nhn.android.search",
                "설정" to "com.android.settings",
            ),
            selfPackage = "com.mystar.agent",
        )

        assertEquals(
            "네이버 | com.nhn.android.search\n설정 | com.android.settings",
            formatted,
        )
        assertEquals(
            AndroidAppCatalog.EMPTY_CATALOG,
            AndroidAppCatalog.formatCatalog(listOf("MyStar" to "com.mystar.agent"), "com.mystar.agent"),
        )
    }
}
