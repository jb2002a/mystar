package com.mystar.agent.core

import com.mystar.agent.llm.ChatMessage
import com.mystar.agent.llm.LlmClient
import com.mystar.agent.llm.LlmException
import com.mystar.agent.llm.LlmToolCall
import com.mystar.agent.llm.LlmToolResponse
import com.mystar.agent.llm.ScreenHistoryMode
import com.mystar.agent.llm.TokenUsage
import com.mystar.agent.tool.AppCatalog
import com.mystar.agent.tool.StopReason
import com.mystar.agent.tool.ToolResult
import com.mystar.agent.tool.ToolRunner
import com.mystar.agent.tree.NodeBounds
import com.mystar.agent.tree.NodeKind
import com.mystar.agent.tree.NodeTarget
import com.mystar.agent.tree.ScreenSnapshot
import com.mystar.agent.tree.ScreenTreeProvider
import com.mystar.agent.tree.TreeMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReactAgentTest {

    private class FakeLlmClient(
        private val responder: suspend (callIndex: Int, messages: List<ChatMessage>) -> LlmToolResponse,
    ) : LlmClient {
        val recordedRequests = mutableListOf<List<ChatMessage>>()

        override suspend fun send(messages: List<ChatMessage>): LlmToolResponse {
            val idx = recordedRequests.size
            recordedRequests.add(messages)
            return responder(idx, messages)
        }
    }

    private class FakeScreenTreeProvider(
        private val snapshots: List<ScreenSnapshot> = listOf(defaultSnapshot("screen0")),
        private val onCapture: ((TreeMode) -> ScreenSnapshot?)? = null,
    ) : ScreenTreeProvider {
        val capturedModes = mutableListOf<TreeMode>()
        val waitEvents = mutableListOf<String>()
        var waitForStableCount = 0

        override fun capture(mode: TreeMode): ScreenSnapshot {
            capturedModes.add(mode)
            onCapture?.invoke(mode)?.let { return it }
            val index = (capturedModes.size - 1).coerceAtMost(snapshots.lastIndex)
            return snapshots[index].copy(mode = mode)
        }

        override suspend fun waitForPackage(packageName: String) {
            waitEvents.add("waitForPackage:$packageName")
        }

        override suspend fun waitForStable() {
            waitEvents.add("waitForStable")
            waitForStableCount++
        }
    }

    private class FakeToolRunner(
        private val executor: suspend (name: String, argsJson: String, snapshot: ScreenSnapshot) -> ToolResult,
    ) : ToolRunner {
        val executed = mutableListOf<Triple<String, String, ScreenSnapshot>>()

        override suspend fun execute(
            name: String,
            argumentsJson: String,
            snapshot: ScreenSnapshot,
        ): ToolResult {
            executed.add(Triple(name, argumentsJson, snapshot))
            return executor(name, argumentsJson, snapshot)
        }
    }

    private class FakeAppCatalog(private val catalog: String = "카카오톡 | com.kakao.talk") : AppCatalog {
        var buildCount = 0

        override fun buildCatalog(): String {
            buildCount++
            return catalog
        }
    }

    private class RecordingLogger : AgentRunLogger {
        val events = mutableListOf<String>()
        var finished: Triple<RunStatus, String?, String?>? = null
        val logs = mutableListOf<String>()

        override fun onRunStarted(goal: String, config: AgentRunConfig) {
            events.add("runStarted:$goal:${config.treeMode}:${config.screenHistoryMode}")
        }

        override fun onRoundStarted(round: Int) {
            events.add("roundStarted:$round")
        }

        override fun onLlmStarted(round: Int, messages: List<ChatMessage>) {
            events.add("llmStarted:$round")
        }

        override fun onLlmFinished(round: Int, response: LlmToolResponse, durationMs: Long) {
            events.add("llmFinished:$round:${response.toolCall.name}")
        }

        override fun onToolStarted(round: Int, call: LlmToolCall) {
            events.add("toolStarted:$round:${call.name}")
        }

        override fun onToolFinished(round: Int, call: LlmToolCall, result: ToolResult, durationMs: Long) {
            events.add("toolFinished:$round:${call.name}")
        }

        override fun onScreenRefreshed(round: Int, snapshot: ScreenSnapshot) {
            events.add("screenRefreshed:$round:${snapshot.text}")
        }

        override fun onRunFinished(status: RunStatus, summary: String?, errorMessage: String?) {
            finished = Triple(status, summary, errorMessage)
            events.add("runFinished:$status")
        }

        override fun onLog(message: String) {
            logs.add(message)
        }
    }

    private fun toolResponse(
        id: String,
        name: String,
        args: String = """{"reason":"test"}""",
    ): LlmToolResponse = LlmToolResponse(
        toolCall = LlmToolCall(id = id, name = name, argumentsJson = args),
        assistantContent = null,
        usage = TokenUsage(promptTokens = 10, completionTokens = 5, totalTokens = 15),
    )

    @Test
    fun multiRoundFinish_emitsLifecycleEventsInOrder() = runTest {
        val llm = FakeLlmClient { index, _ ->
            when (index) {
                0 -> toolResponse("c1", "tap_node", """{"node_id":"n1","reason":"open"}""")
                else -> toolResponse("c2", "finish", """{"summary":"완료했습니다","reason":"done"}""")
            }
        }
        val tree = FakeScreenTreeProvider(listOf(defaultSnapshot("s0"), defaultSnapshot("s1")))
        val tool = FakeToolRunner { name, _, _ ->
            if (name == "tap_node") ToolResult.Success("tap OK")
            else ToolResult.Stop("완료했습니다", StopReason.Finished("완료했습니다"))
        }
        val catalog = FakeAppCatalog()
        val logger = RecordingLogger()

        var time = 100L
        val agent = ReactAgent(
            llmClient = llm,
            screenTreeProvider = tree,
            toolRunner = tool,
            appCatalog = catalog,
            logger = logger,
            isAccessibilityConnected = { true },
            clockMs = { time.also { time += 10L } },
        )

        val result = agent.run("테스트 목표")

        assertEquals(RunStatus.FINISH, result.status)
        assertEquals("완료했습니다", result.summary)
        assertNull(result.errorMessage)
        assertEquals(2, result.rounds)
        assertFalse(agent.isRunning)
        assertEquals(1, tree.waitForStableCount)
        assertEquals(Triple(RunStatus.FINISH, "완료했습니다", null), logger.finished)
        assertEquals(
            listOf(
                "runStarted:테스트 목표:COMPRESSED:EPHEMERAL",
                "screenRefreshed:0:s0",
                "roundStarted:1",
                "llmStarted:1",
                "llmFinished:1:tap_node",
                "toolStarted:1:tap_node",
                "toolFinished:1:tap_node",
                "screenRefreshed:1:s1",
                "roundStarted:2",
                "llmStarted:2",
                "llmFinished:2:finish",
                "toolStarted:2:finish",
                "toolFinished:2:finish",
                "runFinished:FINISH",
            ),
            logger.events,
        )
    }

    @Test
    fun appCatalog_calledOnceAndInjectedOnlyInRound1() = runTest {
        val llm = FakeLlmClient { index, _ ->
            if (index == 0) toolResponse("c1", "back")
            else toolResponse("c2", "finish")
        }
        val catalog = FakeAppCatalog("네이버 | com.nhn.android.search")
        val agent = ReactAgent(
            llmClient = llm,
            screenTreeProvider = FakeScreenTreeProvider(listOf(defaultSnapshot("s0"), defaultSnapshot("s1"))),
            toolRunner = FakeToolRunner { name, _, _ ->
                if (name == "back") ToolResult.Success("back OK")
                else ToolResult.Stop("done", StopReason.Finished("done"))
            },
            appCatalog = catalog,
            isAccessibilityConnected = { true },
        )

        val result = agent.run("앱 열기")
        assertEquals(RunStatus.FINISH, result.status)
        assertEquals(1, catalog.buildCount)

        val round1Messages = llm.recordedRequests[0]
        val round2Messages = llm.recordedRequests[1]
        assertTrue(round1Messages.any { it is ChatMessage.System && it.content.contains("<installed_apps>") && it.content.contains("com.nhn.android.search") })
        assertFalse(round2Messages.any { it is ChatMessage.System && it.content.contains("<installed_apps>") })
    }

    @Test
    fun configModes_rawAndAccumulate_andDefaultCompressedEphemeral_propagated() = runTest {
        val rawTree = FakeScreenTreeProvider(listOf(defaultSnapshot("s0"), defaultSnapshot("s1")))
        val rawLlm = FakeLlmClient { index, _ ->
            if (index == 0) toolResponse("c1", "tap_node")
            else toolResponse("c2", "finish")
        }
        val rawAgent = ReactAgent(
            llmClient = rawLlm,
            screenTreeProvider = rawTree,
            toolRunner = FakeToolRunner { name, _, _ ->
                if (name == "tap_node") ToolResult.Success("tap OK")
                else ToolResult.Stop("ok", StopReason.Finished("ok"))
            },
            appCatalog = FakeAppCatalog(),
            isAccessibilityConnected = { true },
        )
        rawAgent.run(
            goal = "raw accumulate",
            config = AgentRunConfig(
                treeMode = TreeMode.RAW,
                screenHistoryMode = ScreenHistoryMode.ACCUMULATE,
                maxRounds = 5,
            ),
        )

        assertTrue(rawTree.capturedModes.all { it == TreeMode.RAW })
        val accRound2ToolMsg = rawLlm.recordedRequests[1].filterIsInstance<ChatMessage.ToolResult>().single()
        assertTrue(accRound2ToolMsg.content.contains("<current_screen>"))
        assertTrue(accRound2ToolMsg.content.contains("s1"))

        val ephTree = FakeScreenTreeProvider(listOf(defaultSnapshot("e0"), defaultSnapshot("e1")))
        val ephLlm = FakeLlmClient { index, _ ->
            if (index == 0) toolResponse("c1", "tap_node")
            else toolResponse("c2", "finish")
        }
        val ephAgent = ReactAgent(
            llmClient = ephLlm,
            screenTreeProvider = ephTree,
            toolRunner = FakeToolRunner { name, _, _ ->
                if (name == "tap_node") ToolResult.Success("tap OK")
                else ToolResult.Stop("ok", StopReason.Finished("ok"))
            },
            appCatalog = FakeAppCatalog(),
            isAccessibilityConnected = { true },
        )
        ephAgent.run("default modes")

        assertTrue(ephTree.capturedModes.all { it == TreeMode.COMPRESSED })
        val ephRound2ToolMsg = ephLlm.recordedRequests[1].filterIsInstance<ChatMessage.ToolResult>().single()
        assertFalse(ephRound2ToolMsg.content.contains("<current_screen>"))
        assertTrue((ephLlm.recordedRequests[1].last() as ChatMessage.System).content.contains("e1"))
    }

    @Test
    fun askUserSuccess_waitsForStableAndRecapturesScreen() = runTest {
        val tree = FakeScreenTreeProvider(
            listOf(defaultSnapshot("s0"), defaultSnapshot("s1"), defaultSnapshot("s2")),
        )
        val llm = FakeLlmClient { index, _ ->
            when (index) {
                0 -> toolResponse("c1", "ask_user")
                1 -> toolResponse("c2", "tap_node")
                else -> toolResponse("c3", "finish")
            }
        }
        val tool = FakeToolRunner { name, _, _ ->
            when (name) {
                "ask_user" -> ToolResult.Success("approved")
                "tap_node" -> ToolResult.Success("tap OK")
                else -> ToolResult.Stop("done", StopReason.Finished("done"))
            }
        }
        val agent = ReactAgent(
            llmClient = llm,
            screenTreeProvider = tree,
            toolRunner = tool,
            appCatalog = FakeAppCatalog(),
            isAccessibilityConnected = { true },
        )

        val result = agent.run("승인 테스트")
        assertEquals(RunStatus.FINISH, result.status)
        assertEquals(2, tree.waitForStableCount)
        assertEquals(3, tree.capturedModes.size) // 초기 1회 + ask_user 후 1회 + tap_node 후 1회
        assertEquals("s1", tool.executed[1].third.text) // tap_node는 ask_user 후 재캡처된 스냅샷을 사용
    }

    @Test
    fun failedToolResult_skipsWaitForStable_andRecapturesScreen() = runTest {
        val tree = FakeScreenTreeProvider(listOf(defaultSnapshot("s0"), defaultSnapshot("s1")))
        val llm = FakeLlmClient { index, _ ->
            if (index == 0) toolResponse("c1", "tap_node")
            else toolResponse("c2", "finish")
        }
        val agent = ReactAgent(
            llmClient = llm,
            screenTreeProvider = tree,
            toolRunner = FakeToolRunner { name, _, _ ->
                if (name == "tap_node") ToolResult.Failed("node missing")
                else ToolResult.Stop("done", StopReason.Finished("done"))
            },
            appCatalog = FakeAppCatalog(),
            isAccessibilityConnected = { true },
        )

        val result = agent.run("실패 복구")
        assertEquals(RunStatus.FINISH, result.status)
        assertEquals(0, tree.waitForStableCount)
        assertEquals(2, tree.capturedModes.size)
    }

    @Test
    fun openAppSuccess_waitsForTargetPackageBeforeWaitForStable() = runTest {
        val tree = FakeScreenTreeProvider(
            listOf(defaultSnapshot("launcher"), defaultSnapshot("baemin"), defaultSnapshot("done")),
        )
        val llm = FakeLlmClient { index, _ ->
            when (index) {
                0 -> toolResponse("c1", "open_app", """{"package":"com.sampleapp","reason":"앱 실행"}""")
                1 -> toolResponse("c2", "tap_node", """{"node_id":"n1","reason":"탭"}""")
                else -> toolResponse("c3", "finish", """{"summary":"완료","reason":"done"}""")
            }
        }
        val tool = FakeToolRunner { name, _, _ ->
            when (name) {
                "open_app" -> ToolResult.Success("앱 실행: com.sampleapp", expectedPackage = "com.sampleapp")
                "tap_node" -> ToolResult.Success("tap OK")
                else -> ToolResult.Stop("완료", StopReason.Finished("완료"))
            }
        }
        val agent = ReactAgent(
            llmClient = llm,
            screenTreeProvider = tree,
            toolRunner = tool,
            appCatalog = FakeAppCatalog(),
            isAccessibilityConnected = { true },
        )

        val result = agent.run("배민 실행")
        assertEquals(RunStatus.FINISH, result.status)
        assertEquals(
            listOf(
                "waitForPackage:com.sampleapp",
                "waitForStable",
                "waitForStable",
            ),
            tree.waitEvents,
        )
    }

    @Test
    fun askUserAborted_returnsAskUserAbort() = runTest {
        val logger = RecordingLogger()
        val agent = ReactAgent(
            llmClient = FakeLlmClient { _, _ -> toolResponse("c1", "ask_user") },
            screenTreeProvider = FakeScreenTreeProvider(),
            toolRunner = FakeToolRunner { _, _, _ ->
                ToolResult.Stop("중단됨", StopReason.Aborted("hitl_cancelled"))
            },
            appCatalog = FakeAppCatalog(),
            logger = logger,
            isAccessibilityConnected = { true },
        )

        val result = agent.run("결제해줘")
        assertEquals(RunStatus.ASK_USER_ABORT, result.status)
        assertEquals("hitl_cancelled", result.errorMessage)
        assertEquals(1, result.rounds)
        assertEquals(RunStatus.ASK_USER_ABORT, logger.finished?.first)
    }

    @Test
    fun maxRoundsReached_returnsMaxRounds() = runTest {
        val logger = RecordingLogger()
        val agent = ReactAgent(
            llmClient = FakeLlmClient { index, _ -> toolResponse("c$index", "back") },
            screenTreeProvider = FakeScreenTreeProvider(listOf(defaultSnapshot("s0"))),
            toolRunner = FakeToolRunner { _, _, _ -> ToolResult.Success("back OK") },
            appCatalog = FakeAppCatalog(),
            logger = logger,
            isAccessibilityConnected = { true },
        )

        val result = agent.run("무한 루프", AgentRunConfig(maxRounds = 3))
        assertEquals(RunStatus.MAX_ROUNDS, result.status)
        assertEquals(3, result.rounds)
        assertEquals(RunStatus.MAX_ROUNDS, logger.finished?.first)
    }

    @Test
    fun llmException_returnsLlmFailure() = runTest {
        val logger = RecordingLogger()
        val agent = ReactAgent(
            llmClient = FakeLlmClient { _, _ -> throw LlmException("HTTP 500") },
            screenTreeProvider = FakeScreenTreeProvider(),
            toolRunner = FakeToolRunner { _, _, _ -> ToolResult.Success("unused") },
            appCatalog = FakeAppCatalog(),
            logger = logger,
            isAccessibilityConnected = { true },
        )

        val result = agent.run("llm 오류")
        assertEquals(RunStatus.LLM_FAILURE, result.status)
        assertEquals("HTTP 500", result.errorMessage)
        assertEquals(RunStatus.LLM_FAILURE, logger.finished?.first)
        assertFalse(agent.isRunning)
    }

    @Test
    fun accessibilityDisconnectedMidRun_returnsError() = runTest {
        val logger = RecordingLogger()
        var captureCount = 0
        val tree = FakeScreenTreeProvider(
            onCapture = {
                captureCount++
                if (captureCount == 1) defaultSnapshot("s0")
                else throw IllegalStateException("접근성 서비스가 연결되어 있지 않습니다.")
            },
        )
        val agent = ReactAgent(
            llmClient = FakeLlmClient { _, _ -> toolResponse("c1", "tap_node") },
            screenTreeProvider = tree,
            toolRunner = FakeToolRunner { _, _, _ -> ToolResult.Success("tap OK") },
            appCatalog = FakeAppCatalog(),
            logger = logger,
            isAccessibilityConnected = { true },
        )

        val result = agent.run("접근성 끊김")
        assertEquals(RunStatus.ERROR, result.status)
        assertTrue(result.errorMessage.orEmpty().contains("접근성"))
        assertEquals(RunStatus.ERROR, logger.finished?.first)
        assertFalse(agent.isRunning)
    }

    @Test
    fun requestStop_cancelsRunAndGuaranteesOnRunFinished() = runTest {
        val llmEntered = CompletableDeferred<Unit>()
        val logger = RecordingLogger()
        val agent = ReactAgent(
            llmClient = FakeLlmClient { _, _ ->
                llmEntered.complete(Unit)
                awaitCancellation()
            },
            screenTreeProvider = FakeScreenTreeProvider(),
            toolRunner = FakeToolRunner { _, _, _ -> ToolResult.Success("unused") },
            appCatalog = FakeAppCatalog(),
            logger = logger,
            isAccessibilityConnected = { true },
        )

        val deferred = async { agent.run("취소 테스트") }
        llmEntered.await()
        assertTrue(agent.isRunning)

        agent.requestStop()
        val result = deferred.await()

        assertEquals(RunStatus.CANCELLED, result.status)
        assertEquals(RunStatus.CANCELLED, logger.finished?.first)
        assertFalse(agent.isRunning)
    }

    @Test
    fun preconditionsAndDuplicateRun_rejectedCleanly() = runTest {
        val logger = RecordingLogger()
        val disconnectedAgent = ReactAgent(
            llmClient = FakeLlmClient { _, _ -> toolResponse("c1", "finish") },
            screenTreeProvider = FakeScreenTreeProvider(),
            toolRunner = FakeToolRunner { _, _, _ -> ToolResult.Stop("done", StopReason.Finished("done")) },
            appCatalog = FakeAppCatalog(),
            logger = logger,
            isAccessibilityConnected = { false },
        )

        val emptyResult = disconnectedAgent.run("   ")
        assertEquals(RunStatus.ERROR, emptyResult.status)
        assertEquals("empty_goal", emptyResult.errorMessage)
        assertTrue(logger.events.isEmpty())

        val disconnectedResult = disconnectedAgent.run("목표")
        assertEquals(RunStatus.ERROR, disconnectedResult.status)
        assertEquals("accessibility_disconnected", disconnectedResult.errorMessage)
        assertTrue(logger.events.isEmpty())

        val llmEntered = CompletableDeferred<Unit>()
        val allowFinish = CompletableDeferred<Unit>()
        val busyAgent = ReactAgent(
            llmClient = FakeLlmClient { _, _ ->
                llmEntered.complete(Unit)
                allowFinish.await()
                toolResponse("c1", "finish")
            },
            screenTreeProvider = FakeScreenTreeProvider(),
            toolRunner = FakeToolRunner { _, _, _ -> ToolResult.Stop("done", StopReason.Finished("done")) },
            appCatalog = FakeAppCatalog(),
            isAccessibilityConnected = { true },
        )

        val firstRun = async { busyAgent.run("첫 실행") }
        llmEntered.await()
        val secondResult = busyAgent.run("중복 실행")
        assertEquals(RunStatus.ERROR, secondResult.status)
        assertEquals("already_running", secondResult.errorMessage)

        allowFinish.complete(Unit)
        assertEquals(RunStatus.FINISH, firstRun.await().status)
    }

    @Test
    fun loggerExceptions_areIsolatedAndDoNotBreakRun() = runTest {
        val throwingLogger = object : AgentRunLogger {
            override fun onRunStarted(goal: String, config: AgentRunConfig) = throw RuntimeException("boom start")
            override fun onRoundStarted(round: Int) = throw RuntimeException("boom round")
            override fun onLlmStarted(round: Int, messages: List<ChatMessage>) = throw RuntimeException("boom llm start")
            override fun onLlmFinished(round: Int, response: LlmToolResponse, durationMs: Long) = throw RuntimeException("boom llm end")
            override fun onToolStarted(round: Int, call: LlmToolCall) = throw RuntimeException("boom tool start")
            override fun onToolFinished(round: Int, call: LlmToolCall, result: ToolResult, durationMs: Long) = throw RuntimeException("boom tool end")
            override fun onScreenRefreshed(round: Int, snapshot: ScreenSnapshot) = throw RuntimeException("boom screen")
            override fun onRunFinished(status: RunStatus, summary: String?, errorMessage: String?) = throw RuntimeException("boom finish")
            override fun onLog(message: String) = throw RuntimeException("boom log")
        }
        val agent = ReactAgent(
            llmClient = FakeLlmClient { _, _ -> toolResponse("c1", "finish") },
            screenTreeProvider = FakeScreenTreeProvider(),
            toolRunner = FakeToolRunner { _, _, _ -> ToolResult.Stop("ok", StopReason.Finished("안전 완료")) },
            appCatalog = FakeAppCatalog(),
            logger = throwingLogger,
            isAccessibilityConnected = { true },
        )

        val result = agent.run("로거 장애")
        assertEquals(RunStatus.FINISH, result.status)
        assertEquals("안전 완료", result.summary)
        assertFalse(agent.isRunning)
    }

    @Test
    fun wait_blocksAfterMaxConsecutiveWaits_andHintsOnLimit() = runTest {
        val tree = FakeScreenTreeProvider(listOf(defaultSnapshot("splash")))
        val llm = FakeLlmClient { index, _ ->
            when (index) {
                0, 1, 2, 3 -> toolResponse("c${index + 1}", "wait", """{"reason":"로딩 대기"}""")
                else -> toolResponse("c5", "finish", """{"summary":"종료","reason":"done"}""")
            }
        }
        val tool = FakeToolRunner { name, _, _ ->
            when (name) {
                "wait" -> ToolResult.Success("wait(3000ms) OK")
                else -> ToolResult.Stop("종료", StopReason.Finished("종료"))
            }
        }
        val logger = RecordingLogger()
        val agent = ReactAgent(
            llmClient = llm,
            screenTreeProvider = tree,
            toolRunner = tool,
            appCatalog = FakeAppCatalog(),
            logger = logger,
            isAccessibilityConnected = { true },
        )

        val result = agent.run("스플래시 대기 테스트")

        assertEquals(RunStatus.FINISH, result.status)
        assertEquals(5, result.rounds)
        // 4회차 wait는 toolRunner.execute와 waitForStable을 모두 건너뛴다.
        assertEquals(listOf("wait", "wait", "wait", "finish"), tool.executed.map { it.first })
        assertEquals(3, tree.waitForStableCount)

        // 3회차 wait 성공 결과에는 상한 도달 힌트가 포함되고, 4회차 wait는 Failed 메시지가 기록된다.
        val round4Messages = llm.recordedRequests[3].filterIsInstance<ChatMessage.ToolResult>()
        assertFalse(round4Messages[0].content.contains("연속 wait 3/3 도달"))
        assertFalse(round4Messages[1].content.contains("연속 wait 3/3 도달"))
        assertTrue(round4Messages[2].content.contains("연속 wait 3/3 도달"))

        val round5Messages = llm.recordedRequests[4].filterIsInstance<ChatMessage.ToolResult>()
        assertTrue(round5Messages[3].content.contains("연속 3회까지만 사용할 수 있습니다"))
    }

    @Test
    fun wait_resetsCounterAfterOtherTool() = runTest {
        val tree = FakeScreenTreeProvider(listOf(defaultSnapshot("s0")))
        val llm = FakeLlmClient { index, _ ->
            when (index) {
                0, 1 -> toolResponse("c${index + 1}", "wait", """{"reason":"대기"}""")
                2 -> toolResponse("c3", "tap_node", """{"node_id":"n1","reason":"버튼 탭"}""")
                3, 4, 5 -> toolResponse("c${index + 1}", "wait", """{"reason":"대기"}""")
                else -> toolResponse("c7", "finish", """{"summary":"완료","reason":"done"}""")
            }
        }
        val tool = FakeToolRunner { name, _, _ ->
            when (name) {
                "wait" -> ToolResult.Success("wait(3000ms) OK")
                "tap_node" -> ToolResult.Success("tap OK")
                else -> ToolResult.Stop("완료", StopReason.Finished("완료"))
            }
        }
        val agent = ReactAgent(
            llmClient = llm,
            screenTreeProvider = tree,
            toolRunner = tool,
            appCatalog = FakeAppCatalog(),
            isAccessibilityConnected = { true },
        )

        val result = agent.run("wait 리셋 테스트")

        assertEquals(RunStatus.FINISH, result.status)
        assertEquals(
            listOf("wait", "wait", "tap_node", "wait", "wait", "wait", "finish"),
            tool.executed.map { it.first },
        )
        assertEquals(6, tree.waitForStableCount)
    }

    @Test(expected = IllegalArgumentException::class)
    fun agentRunConfig_rejectsNegativeMaxConsecutiveWaits() {
        AgentRunConfig(maxConsecutiveWaits = -1)
    }

    private companion object {
        fun defaultSnapshot(text: String): ScreenSnapshot = ScreenSnapshot(
            text = text,
            nodes = mapOf(
                1 to NodeTarget(
                    id = 1,
                    bounds = NodeBounds(0, 0, 100, 100),
                    label = "버튼",
                    kind = NodeKind.TAP,
                ),
            ),
            packageName = "com.example.app",
            mode = TreeMode.COMPRESSED,
        )
    }
}
