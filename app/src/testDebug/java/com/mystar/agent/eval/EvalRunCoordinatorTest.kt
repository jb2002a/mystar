package com.mystar.agent.eval

import com.mystar.agent.core.AgentRunConfig
import com.mystar.agent.core.AgentRunLogger
import com.mystar.agent.core.ReactAgent
import com.mystar.agent.llm.ChatMessage
import com.mystar.agent.llm.LlmClient
import com.mystar.agent.llm.LlmToolCall
import com.mystar.agent.llm.LlmToolResponse
import com.mystar.agent.tool.AppCatalog
import com.mystar.agent.tool.StopReason
import com.mystar.agent.tool.ToolResult
import com.mystar.agent.tool.ToolRunner
import com.mystar.agent.tree.ScreenSnapshot
import com.mystar.agent.tree.ScreenTreeProvider
import com.mystar.agent.tree.TreeMode
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EvalRunCoordinatorTest {

    private fun buildCoordinator(
        scope: TestScope,
        evalDir: File,
        connected: () -> Boolean = { true },
        prodRunning: () -> Boolean = { false },
        llmResponder: suspend (List<ChatMessage>) -> LlmToolResponse,
    ): EvalRunCoordinator {
        val screenProvider = object : ScreenTreeProvider {
            override fun capture(mode: TreeMode) = ScreenSnapshot("screen", emptyMap(), "pkg", mode)
            override suspend fun waitForStable() {}
        }
        val toolRunner = object : ToolRunner {
            override suspend fun execute(name: String, argumentsJson: String, snapshot: ScreenSnapshot): ToolResult =
                ToolResult.Stop("finish: ok", StopReason.Finished("ok"))
        }
        return EvalRunCoordinator(
            appScope = scope,
            evalDir = evalDir,
            isAccessibilityConnected = connected,
            isProductionRunning = prodRunning,
            agentFactory = { evalLogger: AgentRunLogger ->
                ReactAgent(
                    llmClient = object : LlmClient {
                        override suspend fun send(messages: List<ChatMessage>) = llmResponder(messages)
                    },
                    screenTreeProvider = screenProvider,
                    toolRunner = toolRunner,
                    appCatalog = AppCatalog { "" },
                    logger = evalLogger,
                    isAccessibilityConnected = connected,
                )
            },
        )
    }

    @Test
    fun start_validatesPreconditionsWithExactReasonCodes() {
        val tempDir = Files.createTempDirectory("mystar-coord-pre").toFile()
        try {
            val scope = TestScope(StandardTestDispatcher())
            var connected = false
            var prodRunning = false
            val coord = buildCoordinator(scope, tempDir, { connected }, { prodRunning }) {
                LlmToolResponse(LlmToolCall("1", "finish", """{"summary":"ok"}"""), null, null)
            }

            assertEquals(
                EvalStartResult.Rejected("empty_goal"),
                coord.start("   ", 1, 1, AgentRunConfig()),
            )
            assertEquals(
                EvalStartResult.Rejected("accessibility_disconnected"),
                coord.start("볼륨 올려줘", 1, 1, AgentRunConfig()),
            )

            connected = true
            prodRunning = true
            assertEquals(
                EvalStartResult.Rejected("already_running"),
                coord.start("볼륨 올려줘", 1, 1, AgentRunConfig()),
            )
            assertTrue(coord.status().running)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun start_rejectsConcurrentRun_andStopCancelsActiveRun() {
        val tempDir = Files.createTempDirectory("mystar-coord-stop").toFile()
        try {
            val scope = TestScope(StandardTestDispatcher())
            val gate = CompletableDeferred<LlmToolResponse>()
            val coord = buildCoordinator(scope, tempDir) { gate.await() }

            assertEquals(EvalStartResult.Started, coord.start("목표", 2, 1, AgentRunConfig()))
            scope.runCurrent()
            assertTrue(coord.status().running)
            assertEquals(
                EvalStartResult.Rejected("already_running"),
                coord.start("다른 목표", 2, 2, AgentRunConfig()),
            )

            assertTrue(coord.stop())
            scope.advanceUntilIdle()

            val status = coord.status()
            assertFalse(status.running)
            assertEquals("CANCELLED", status.lastStatus)
            assertTrue(status.lastFile.startsWith("eval_t2_a1_"))
            assertFalse(coord.stop())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun completionInvariant_clearsPreviousFileOnStart_andPublishesBeforeRunningFalse() {
        val tempDir = Files.createTempDirectory("mystar-coord-order").toFile()
        try {
            val scope = TestScope(StandardTestDispatcher())
            val run2Gate = CompletableDeferred<LlmToolResponse>()
            var callCount = 0
            val coord = buildCoordinator(scope, tempDir) {
                callCount++
                if (callCount == 1) {
                    LlmToolResponse(LlmToolCall("1", "finish", """{"summary":"done1"}"""), null, null)
                } else {
                    run2Gate.await()
                }
            }

            assertEquals(EvalStartResult.Started, coord.start("목표1", 1, 1, AgentRunConfig()))
            scope.advanceUntilIdle()
            val afterRun1 = coord.status()
            assertFalse(afterRun1.running)
            assertEquals("FINISH", afterRun1.lastStatus)
            assertTrue(afterRun1.lastFile.startsWith("eval_t1_a1_"))

            assertEquals(EvalStartResult.Started, coord.start("목표2", 1, 2, AgentRunConfig()))
            scope.runCurrent()
            val duringRun2 = coord.status()
            assertTrue(duringRun2.running)
            assertEquals("", duringRun2.lastFile)
            assertEquals("", duringRun2.lastStatus)

            run2Gate.complete(LlmToolResponse(LlmToolCall("2", "finish", """{"summary":"done2"}"""), null, null))
            scope.advanceUntilIdle()
            val afterRun2 = coord.status()
            assertFalse(afterRun2.running)
            assertEquals("FINISH", afterRun2.lastStatus)
            assertTrue(afterRun2.lastFile.startsWith("eval_t1_a2_"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun stop_immediatelyAfterStartBeforeRunCurrent_cancelsWithoutRunningLlm() {
        val tempDir = Files.createTempDirectory("mystar-coord-early-stop").toFile()
        try {
            val scope = TestScope(StandardTestDispatcher())
            var llmCalled = false
            val coord = buildCoordinator(scope, tempDir) {
                llmCalled = true
                LlmToolResponse(LlmToolCall("1", "finish", """{"summary":"ok"}"""), null, null)
            }

            assertEquals(EvalStartResult.Started, coord.start("목표", 3, 1, AgentRunConfig()))
            assertTrue(coord.stop())
            scope.advanceUntilIdle()

            assertFalse(llmCalled)
            val status = coord.status()
            assertFalse(status.running)
            assertEquals("CANCELLED", status.lastStatus)
            assertFalse(coord.stop())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun start_whenAgentFactoryThrows_doesNotWedgeEvalRunning() {
        val tempDir = Files.createTempDirectory("mystar-coord-factory-fail").toFile()
        try {
            val scope = TestScope(StandardTestDispatcher())
            val screenProvider = object : ScreenTreeProvider {
                override fun capture(mode: TreeMode) = ScreenSnapshot("screen", emptyMap(), "pkg", mode)
                override suspend fun waitForStable() {}
            }
            val toolRunner = object : ToolRunner {
                override suspend fun execute(name: String, argumentsJson: String, snapshot: ScreenSnapshot): ToolResult =
                    ToolResult.Stop("finish: ok", StopReason.Finished("ok"))
            }
            var shouldThrow = true
            val coord = EvalRunCoordinator(
                appScope = scope,
                evalDir = tempDir,
                isAccessibilityConnected = { true },
                isProductionRunning = { false },
                agentFactory = { evalLogger ->
                    if (shouldThrow) {
                        throw IllegalStateException("factory boom")
                    }
                    ReactAgent(
                        llmClient = object : LlmClient {
                            override suspend fun send(messages: List<ChatMessage>) =
                                LlmToolResponse(LlmToolCall("1", "finish", """{"summary":"ok"}"""), null, null)
                        },
                        screenTreeProvider = screenProvider,
                        toolRunner = toolRunner,
                        appCatalog = AppCatalog { "" },
                        logger = evalLogger,
                        isAccessibilityConnected = { true },
                    )
                },
            )

            try {
                coord.start("실패 목표", 4, 1, AgentRunConfig())
                fail("Expected IllegalStateException")
            } catch (e: IllegalStateException) {
                assertEquals("factory boom", e.message)
            }

            assertFalse(coord.status().running)

            shouldThrow = false
            assertEquals(EvalStartResult.Started, coord.start("복구 목표", 4, 2, AgentRunConfig()))
            scope.advanceUntilIdle()

            val status = coord.status()
            assertFalse(status.running)
            assertEquals("FINISH", status.lastStatus)
            assertTrue(status.lastFile.startsWith("eval_t4_a2_"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
