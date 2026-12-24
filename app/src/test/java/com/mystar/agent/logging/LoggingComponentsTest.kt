package com.mystar.agent.logging

import com.mystar.agent.core.AgentRunConfig
import com.mystar.agent.core.AgentRunLogger
import com.mystar.agent.core.RunStatus
import com.mystar.agent.llm.ChatMessage
import com.mystar.agent.llm.LlmToolCall
import com.mystar.agent.llm.LlmToolResponse
import com.mystar.agent.llm.TokenUsage
import com.mystar.agent.tool.ToolResult
import com.mystar.agent.tree.NodeBounds
import com.mystar.agent.tree.NodeKind
import com.mystar.agent.tree.NodeTarget
import com.mystar.agent.tree.ScreenSnapshot
import com.mystar.agent.tree.TreeMode
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LoggingComponentsTest {

    private val sampleConfig = AgentRunConfig(maxRounds = 10)
    private val sampleSnapshot = ScreenSnapshot(
        text = "[1] TAP \"확인\"",
        nodes = mapOf(1 to NodeTarget(1, NodeBounds(0, 0, 100, 100), "확인", NodeKind.TAP)),
        packageName = "com.example.app",
        mode = TreeMode.COMPRESSED,
    )
    private val sampleCall = LlmToolCall(
        id = "call_1",
        name = "input_text",
        argumentsJson = """{"node_id":"1","text":"비밀번호1234","reason":"입력 테스트"}""",
    )
    private val sampleResponse = LlmToolResponse(
        toolCall = sampleCall,
        assistantContent = "텍스트를 입력합니다.",
        usage = TokenUsage(promptTokens = 100, completionTokens = 20, totalTokens = 120),
    )

    @Test
    fun compositeFansOutAllEventsAndIsolatesExceptions() {
        val recorded = mutableListOf<String>()
        val failingLogger = object : AgentRunLogger {
            override fun onRunStarted(goal: String, config: AgentRunConfig) {
                throw IllegalStateException("boom")
            }

            override fun onLog(message: String) {
                throw RuntimeException("log boom")
            }
        }
        val healthyLogger = object : AgentRunLogger {
            override fun onRunStarted(goal: String, config: AgentRunConfig) {
                recorded += "start:$goal"
            }

            override fun onRoundStarted(round: Int) {
                recorded += "round:$round"
            }

            override fun onLlmStarted(round: Int, messages: List<ChatMessage>) {
                recorded += "llmStart:$round"
            }

            override fun onLlmFinished(round: Int, response: LlmToolResponse, durationMs: Long) {
                recorded += "llmEnd:$round:$durationMs"
            }

            override fun onToolStarted(round: Int, call: LlmToolCall) {
                recorded += "toolStart:$round:${call.name}"
            }

            override fun onToolFinished(
                round: Int,
                call: LlmToolCall,
                result: ToolResult,
                durationMs: Long,
            ) {
                recorded += "toolEnd:$round:$durationMs"
            }

            override fun onScreenRefreshed(round: Int, snapshot: ScreenSnapshot) {
                recorded += "screen:$round"
            }

            override fun onRunFinished(status: RunStatus, summary: String?, errorMessage: String?) {
                recorded += "finish:$status"
            }

            override fun onLog(message: String) {
                recorded += "log:$message"
            }
        }

        val composite = CompositeAgentLogger(failingLogger, healthyLogger)
        composite.onRunStarted("테스트 목표", sampleConfig)
        composite.onScreenRefreshed(0, sampleSnapshot)
        composite.onRoundStarted(1)
        composite.onLlmStarted(1)
        composite.onLlmFinished(1, sampleResponse, 120L)
        composite.onToolStarted(1, sampleCall)
        composite.onToolFinished(1, sampleCall, ToolResult.Success("ok"), 35L)
        composite.onLog("hello")
        composite.onRunFinished(RunStatus.FINISH, "완료", null)

        assertEquals(
            listOf(
                "start:테스트 목표",
                "screen:0",
                "round:1",
                "llmStart:1",
                "llmEnd:1:120",
                "toolStart:1:input_text",
                "toolEnd:1:35",
                "log:hello",
                "finish:FINISH",
            ),
            recorded,
        )
    }

    @Test(expected = CancellationException::class)
    fun compositeRethrowsCancellationException() {
        val cancelling = object : AgentRunLogger {
            override fun onLog(message: String) {
                throw CancellationException("cancelled")
            }
        }
        CompositeAgentLogger(cancelling).onLog("x")
    }

    @Test
    fun uiLogStreamEnforcesRingBufferAndLogsArguments() {
        val logcatLines = mutableListOf<String>()
        val stream = UiLogStream(
            maxLines = 3,
            logcatSink = { logcatLines += it },
            timestampProvider = { "12:00:00" },
        )

        stream.onLog("1")
        stream.onLog("2")
        stream.onLog("3")
        stream.onLlmFinished(1, sampleResponse, 42L)

        val lines = stream.logs.value
        assertEquals(3, lines.size)
        assertEquals("[12:00:00] 2", lines[0])
        assertEquals("[12:00:00] 3", lines[1])
        assertTrue(lines[2].contains("비밀번호1234"))
        assertEquals(4, logcatLines.size)

        stream.clear()
        assertTrue(stream.logs.value.isEmpty())
    }

    @Test
    fun payloadTruncatorTruncatesPayloadsWithoutMasking() {
        val longGoal = "010-1234-5678 " + "a".repeat(420)
        val truncatedGoal = LogPayloadTruncator.truncateText(longGoal)
        assertTrue(truncatedGoal.startsWith("010-1234-5678"))
        assertTrue(truncatedGoal.endsWith("…[truncated]"))

        val truncatedArgs = LogPayloadTruncator.truncateToolArgumentsObject(
            """{"node_id":"3","text":"secret","reason":"메모"}""",
            maxValueChars = 4,
        )
        assertEquals("3", truncatedArgs["node_id"]?.jsonPrimitive?.content)
        assertEquals("secr…[truncated]", truncatedArgs["text"]?.jsonPrimitive?.content)
        assertEquals("메모", truncatedArgs["reason"]?.jsonPrimitive?.content)

        val brokenArgs = LogPayloadTruncator.truncateToolArgumentsObject("{broken", maxValueChars = 4)
        assertEquals("{bro…[truncated]", brokenArgs["raw"]?.jsonPrimitive?.content)

        val longTree = "a".repeat(2050)
        val truncated = LogPayloadTruncator.truncateTree(longTree, maxChars = 2000)
        assertTrue(truncated.contains("truncated 50 chars"))
    }

    @Test
    fun localJsonLoggerWritesRawInputByDefaultAndSeparatesConsecutiveRuns() {
        val tempDir = Files.createTempDirectory("mystar-local-log-test").toFile()
        try {
            val clock = AtomicInteger(1_000)
            val ids = AtomicInteger(0)
            val warnings = mutableListOf<String>()
            val logger = LocalJsonLogger(
                runsDir = tempDir,
                clockMs = { clock.addAndGet(500).toLong() },
                idGenerator = { "run-id-${ids.incrementAndGet()}" },
                warningLogger = { warnings += it },
            )

            // onRunStarted 없이 종료 호출 시 무시
            logger.onRunFinished(RunStatus.ERROR, null, "no start")
            assertNull(logger.lastWrittenFile)

            // 1회차 실행 (원문 유지 기본값 확인)
            logger.onRunStarted("첫 번째 목표", sampleConfig)
            logger.onScreenRefreshed(0, sampleSnapshot)
            logger.onRoundStarted(1)
            logger.onLlmFinished(1, sampleResponse, 120L)
            logger.onToolFinished(1, sampleCall, ToolResult.Success("입력 완료"), 40L)
            logger.onScreenRefreshed(1, sampleSnapshot)
            logger.onLog("디버그 로그")
            logger.onRunFinished(RunStatus.FINISH, "완료했습니다", null)

            val firstFile = logger.lastWrittenFile
            assertNotNull(firstFile)
            assertTrue(firstFile!!.exists())
            assertTrue(warnings.isEmpty())

            val parsed1 = Json.parseToJsonElement(firstFile.readText(Charsets.UTF_8)).jsonObject
            assertEquals("run-id-1", parsed1["run_id"]?.jsonPrimitive?.content)
            assertEquals("첫 번째 목표", parsed1["goal"]?.jsonPrimitive?.content)
            assertEquals("FINISH", parsed1["status"]?.jsonPrimitive?.content)
            assertEquals("완료했습니다", parsed1["summary"]?.jsonPrimitive?.content)
            assertEquals("COMPRESSED", parsed1["config"]!!.jsonObject["tree_mode"]?.jsonPrimitive?.content)

            val round1 = parsed1["rounds"]!!.jsonArray[0].jsonObject
            val toolArgs = round1["tool"]!!.jsonObject["arguments_json"]?.jsonPrimitive?.content.orEmpty()
            assertTrue(toolArgs.contains("비밀번호1234"))
            assertEquals("SUCCESS", round1["tool"]!!.jsonObject["outcome"]?.jsonPrimitive?.content)
            assertEquals(120, round1["llm"]!!.jsonObject["usage"]!!.jsonObject["total_tokens"]?.jsonPrimitive?.content?.toInt())
            assertEquals(1, parsed1["logs"]!!.jsonArray.size)

            // 2회차 실행: 별도 파일로 저장되며 이전 로그가 섞이지 않는다.
            logger.onRunStarted("두 번째 목표", sampleConfig)
            logger.onRunFinished(RunStatus.CANCELLED, null, "중지")
            val secondFile = logger.lastWrittenFile
            assertNotNull(secondFile)
            assertTrue(secondFile != firstFile)

            val parsed2 = Json.parseToJsonElement(secondFile!!.readText(Charsets.UTF_8)).jsonObject
            assertEquals("run-id-2", parsed2["run_id"]?.jsonPrimitive?.content)
            assertEquals(0, parsed2["rounds"]!!.jsonArray.size)
            assertEquals(0, parsed2["logs"]!!.jsonArray.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun langSmithDisabledIsNoOp() = runTest {
        val transport = FakeLangSmithTransport()
        val logger = LangSmithLogger(
            config = LangSmithConfig(apiKey = "", projectName = "mystar"),
            transport = transport,
            scope = backgroundScope,
        )
        assertFalse(logger.enabled)
        logger.onRunStarted("목표", sampleConfig)
        logger.onLlmStarted(1)
        logger.onLlmFinished(1, sampleResponse, 10L)
        logger.onRunFinished(RunStatus.FINISH, "done", null)
        advanceUntilIdle()
        assertTrue(transport.events.isEmpty())
    }

    @Test
    fun langSmithSendsOrderedSpansWithoutMasking() = runTest {
        val transport = FakeLangSmithTransport()
        val ids = AtomicInteger(0)
        val workerScope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        try {
            val logger = LangSmithLogger(
                config = LangSmithConfig(apiKey = "ls-key", projectName = "mystar-test"),
                transport = transport,
                scope = workerScope,
                clockMs = { 1_700_000_000_000L },
                idGenerator = { "span-${ids.incrementAndGet()}" },
            )

            logger.onRunStarted("010-1234-5678로 문자 보내", sampleConfig)
            logger.onScreenRefreshed(0, sampleSnapshot)
            logger.onRoundStarted(1)
            val requestMessages = listOf(
                ChatMessage.System("system prompt"),
                ChatMessage.User("010-1234-5678로 문자 보내"),
                ChatMessage.Assistant(null, "call-0", "open_app", """{"package":"com.android.settings"}"""),
                ChatMessage.ToolResult("call-0", "open_app", "앱 실행 완료"),
            )
            logger.onLlmStarted(1, requestMessages)
            logger.onLlmFinished(1, sampleResponse, 120L)
            logger.onToolStarted(1, sampleCall)
            logger.onToolFinished(1, sampleCall, ToolResult.Success("입력 완료"), 35L)
            logger.onRunFinished(RunStatus.FINISH, "완료", null)
            advanceUntilIdle()

            assertEquals(6, transport.events.size)
            assertEquals(
                listOf(
                    "POST:chain:span-1",
                    "POST:llm:span-2",
                    "PATCH:span-2",
                    "POST:tool:span-3",
                    "PATCH:span-3",
                    "PATCH:span-1",
                ),
                transport.events.map { it.label },
            )

            val rootPost = transport.events[0].body
            assertEquals("010-1234-5678로 문자 보내", rootPost["inputs"]!!.jsonObject["goal"]?.jsonPrimitive?.content)

            val llmPost = transport.events[1].body
            assertEquals("span-1", llmPost["parent_run_id"]?.jsonPrimitive?.content)
            val loggedMessages = llmPost["inputs"]!!.jsonObject["messages"]!!.jsonArray
            assertEquals(4, loggedMessages.size)
            assertEquals("system", loggedMessages[0].jsonObject["role"]?.jsonPrimitive?.content)
            assertEquals("user", loggedMessages[1].jsonObject["role"]?.jsonPrimitive?.content)
            assertEquals("assistant", loggedMessages[2].jsonObject["role"]?.jsonPrimitive?.content)
            assertEquals("tool", loggedMessages[3].jsonObject["role"]?.jsonPrimitive?.content)

            val toolPost = transport.events[3].body
            assertEquals("span-1", toolPost["parent_run_id"]?.jsonPrimitive?.content)
            val toolArgs = toolPost["inputs"]!!.jsonObject["arguments"]!!.jsonObject
            assertEquals("비밀번호1234", toolArgs["text"]?.jsonPrimitive?.content)
        } finally {
            workerScope.cancel()
        }
    }

    @Test
    fun langSmithClosesDanglingChildSpanOnFailure() = runTest {
        val transport = FakeLangSmithTransport()
        val ids = AtomicInteger(0)
        val workerScope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        try {
            val logger = LangSmithLogger(
                config = LangSmithConfig(apiKey = "ls-key", projectName = "mystar-test"),
                transport = transport,
                scope = workerScope,
                idGenerator = { "span-${ids.incrementAndGet()}" },
            )

            logger.onRunStarted("실패 테스트", sampleConfig)
            logger.onLlmStarted(1)
            // onLlmFinished 없이 바로 run 종료
            logger.onRunFinished(RunStatus.LLM_FAILURE, null, "HTTP 500")
            advanceUntilIdle()

            assertEquals(
                listOf(
                    "POST:chain:span-1",
                    "POST:llm:span-2",
                    "PATCH:span-2",
                    "PATCH:span-1",
                ),
                transport.events.map { it.label },
            )
            assertEquals("HTTP 500", transport.events[2].body["error"]?.jsonPrimitive?.content)
            assertEquals("HTTP 500", transport.events[3].body["error"]?.jsonPrimitive?.content)
        } finally {
            workerScope.cancel()
        }
    }

    private class FakeLangSmithTransport : LangSmithTransport {
        data class RecordedEvent(val label: String, val body: JsonObject)

        val events = mutableListOf<RecordedEvent>()

        override suspend fun postRun(body: JsonObject) {
            val type = body["run_type"]?.jsonPrimitive?.content.orEmpty()
            val id = body["id"]?.jsonPrimitive?.content.orEmpty()
            events += RecordedEvent("POST:$type:$id", body)
        }

        override suspend fun patchRun(runId: String, body: JsonObject) {
            events += RecordedEvent("PATCH:$runId", body)
        }
    }
}
