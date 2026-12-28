package com.mystar.agent.eval

import com.mystar.agent.core.AgentRunConfig
import com.mystar.agent.core.RunStatus
import com.mystar.agent.llm.LlmToolCall
import com.mystar.agent.llm.LlmToolResponse
import com.mystar.agent.llm.ScreenHistoryMode
import com.mystar.agent.llm.TokenUsage
import com.mystar.agent.tool.AskUserAnswer
import com.mystar.agent.tool.HitlFailReason
import com.mystar.agent.tool.StopReason
import com.mystar.agent.tool.ToolResult
import com.mystar.agent.tree.NodeBounds
import com.mystar.agent.tree.NodeKind
import com.mystar.agent.tree.NodeTarget
import com.mystar.agent.tree.ScreenSnapshot
import com.mystar.agent.tree.TreeMode
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EvalLeafComponentsTest {

    @Test
    fun autoRejectHitlPrompter_immediatelyReturnsRejected() = runTest {
        val prompter = AutoRejectHitlPrompter()
        val answer = prompter.ask("결제할까요?")
        assertEquals(AskUserAnswer.Failed(HitlFailReason.REJECTED), answer)
    }

    @Test
    fun evalJsonLogger_writesUntruncatedScreensAndTracksLatestFinalScreen() {
        val tempDir = Files.createTempDirectory("mystar-eval-logger-test").toFile()
        try {
            val clock = AtomicLong(1_700_000_000_000L)
            val logger = EvalJsonLogger(
                evalDir = tempDir,
                taskIndex = 3,
                attempt = 2,
                clockMs = { clock.addAndGet(1_250L) },
                idGenerator = { "eval-run-1" },
            )
            val longInitial = "INIT_" + "A".repeat(4_500)
            val longFinal = "FINAL_" + "B".repeat(5_200)
            val snap0 = ScreenSnapshot(
                text = longInitial,
                nodes = mapOf(1 to NodeTarget(1, NodeBounds(0, 0, 10, 10), "초기", NodeKind.TAP)),
                packageName = "com.android.launcher",
                mode = TreeMode.COMPRESSED,
            )
            val snap1 = ScreenSnapshot(
                text = "MID_SCREEN",
                nodes = emptyMap(),
                packageName = "com.example.mid",
                mode = TreeMode.COMPRESSED,
            )
            val snap2 = ScreenSnapshot(
                text = longFinal,
                nodes = mapOf(2 to NodeTarget(2, NodeBounds(0, 0, 20, 20), "결제", NodeKind.TAP)),
                packageName = "com.example.shop",
                mode = TreeMode.COMPRESSED,
            )
            val call = LlmToolCall("c1", "open_app", """{"package":"com.example.shop"}""")
            val resp = LlmToolResponse(call, "앱을 엽니다.", TokenUsage(1200, 45, 1245, reasoningTokens = 18))

            logger.onRunStarted(
                "bhc에서 뿌링클 주문해줘.",
                AgentRunConfig(
                    TreeMode.COMPRESSED,
                    ScreenHistoryMode.EPHEMERAL,
                    maxRounds = 20,
                    reasoningEffort = "medium",
                ),
            )
            logger.onScreenRefreshed(0, snap0)
            logger.onRoundStarted(1)
            logger.onLlmFinished(1, resp, 1820L)
            logger.onToolFinished(1, call, ToolResult.Success("앱 실행: com.example.shop"), 310L)
            logger.onScreenRefreshed(1, snap1)
            logger.onRoundStarted(2)
            logger.onScreenRefreshed(2, snap2)
            logger.onToolFinished(
                2,
                LlmToolCall("c2", "finish", """{"summary":"완료"}"""),
                ToolResult.Stop("finish: 완료", StopReason.Finished("완료")),
                5L,
            )
            logger.onLog("trace line")
            logger.onRunFinished(RunStatus.FINISH, "완료", null)

            val file = logger.lastWrittenFile
            assertNotNull(file)
            assertTrue(file!!.name.startsWith("eval_t3_a2_"))
            assertTrue(file.name.endsWith(".json"))
            assertEquals(RunStatus.FINISH, logger.lastStatus)

            val root = Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
            assertEquals("eval-run-1", root["run_id"]!!.jsonPrimitive.content)
            assertEquals(3, root["task_index"]!!.jsonPrimitive.int)
            assertEquals(2, root["attempt"]!!.jsonPrimitive.int)
            assertEquals(1_250L, root["duration_ms"]!!.jsonPrimitive.long)
            assertEquals("medium", root["config"]!!.jsonObject["reasoning_effort"]!!.jsonPrimitive.content)
            assertEquals("FINISH", root["status"]!!.jsonPrimitive.content)
            assertEquals("완료", root["summary"]!!.jsonPrimitive.content)
            assertEquals(JsonNull, root["error_message"])
            assertEquals("com.example.shop", root["final_package"]!!.jsonPrimitive.content)
            assertEquals(longFinal, root["final_screen"]!!.jsonPrimitive.content)
            assertEquals(longInitial, root["initial_screen"]!!.jsonObject["text"]!!.jsonPrimitive.content)

            val round1 = root["rounds"]!!.jsonArray[0].jsonObject
            val round1Usage = round1["llm"]!!.jsonObject["usage"]!!.jsonObject
            assertEquals(1245, round1Usage["total_tokens"]!!.jsonPrimitive.int)
            assertEquals(18, round1Usage["reasoning_tokens"]!!.jsonPrimitive.int)
            assertEquals("SUCCESS", round1["tool"]!!.jsonObject["outcome"]!!.jsonPrimitive.content)
            assertEquals("MID_SCREEN", round1["screen_after"]!!.jsonObject["text"]!!.jsonPrimitive.content)

            val round2 = root["rounds"]!!.jsonArray[1].jsonObject
            assertEquals(longFinal, round2["screen_after"]!!.jsonObject["text"]!!.jsonPrimitive.content)
            assertEquals("STOP_FINISHED", round2["tool"]!!.jsonObject["outcome"]!!.jsonPrimitive.content)
            assertEquals(1, root["logs"]!!.jsonArray.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun evalJsonLogger_withoutRefresh_writesEmptyFinalScreenAndNullPackage() {
        val tempDir = Files.createTempDirectory("mystar-eval-empty-test").toFile()
        try {
            val logger = EvalJsonLogger(evalDir = tempDir, taskIndex = 1, attempt = 1)
            logger.onRunFinished(RunStatus.ERROR, null, "no start")
            assertNull(logger.lastWrittenFile)

            logger.onRunStarted("목표", AgentRunConfig())
            logger.onRoundStarted(1)
            logger.onLlmFinished(
                1,
                LlmToolResponse(
                    LlmToolCall("c0", "back", """{"reason":"테스트"}"""),
                    null,
                    TokenUsage(10, 5, 15),
                ),
                100L,
            )
            logger.onRunFinished(RunStatus.ERROR, null, "boom")
            val root = Json.parseToJsonElement(logger.lastWrittenFile!!.readText(Charsets.UTF_8)).jsonObject
            assertEquals("", root["final_screen"]!!.jsonPrimitive.content)
            assertEquals(JsonNull, root["final_package"])
            assertEquals("boom", root["error_message"]!!.jsonPrimitive.content)
            val usageObj = root["rounds"]!!.jsonArray[0].jsonObject["llm"]!!.jsonObject["usage"]!!.jsonObject
            assertFalse(usageObj.containsKey("reasoning_tokens"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
