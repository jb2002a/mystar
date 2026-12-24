# Eval Pipeline Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build the end-to-end MyStar Agent evaluation pipeline consisting of a debug-only Android eval DI/broadcast entry point (`app/src/debug/`) and a stdlib-only PC Python CLI package (`scripts/eval/`) for emulator snapshot-isolated collection, dual-prompt LLM Judge scoring, and metric reporting.

**Architecture:** All Android eval components live strictly under `app/src/debug/java/com/mystar/agent/eval/` and `app/src/debug/AndroidManifest.xml`, assembling a dedicated `ReactAgent` at the DI boundary with `AutoRejectHitlPrompter` and `EvalJsonLogger` without touching any production core class. On the PC, a Python 3 standard-library package (`scripts/eval/`) drives emulator snapshot isolation over ADB, collects raw device evidence (`adb_evidence`) and untruncated run JSONs, scores `FINISH` runs with separate Success and Grounded LLM Judge calls, and writes `eval_report.json` and `eval_report.md` (supporting fully offline `evaluate` re-runs).

**Tech Stack:** Kotlin 2.0.21, Android Gradle Plugin 8.7.3 (`minSdk = 24`, `compileSdk = 35`), kotlinx-serialization-json, kotlinx-coroutines, JUnit 4 + kotlinx-coroutines-test; Python 3.12 (standard library only: `argparse`, `base64`, `json`, `math`, `pathlib`, `re`, `subprocess`, `urllib.request`, `unittest`).

**Spec:** [docs/superpowers/specs/2026-12-24-eval-pipeline-design.md](../../specs/2026-12-24-eval-pipeline-design.md)

## Global Constraints

- **Core immutability:** Do not modify `com.mystar.agent.core.ReactAgent`, `com.mystar.agent.tool.DeviceToolRunner`, `com.mystar.agent.logging.LocalJsonLogger`, `AppContainer`, or `MyStarApplication` in `app/src/main/`.
- **Debug-only Android isolation:** All Android eval code and manifest entries must live under `app/src/debug/` (tests under `app/src/testDebug/`) so `release` builds contain zero eval receivers, loggers, or HITL auto-reject code.
- **Accessibility service protection:** Never invoke `am force-stop com.mystar.agent` anywhere in the pipeline.
- **Emulator snapshot-only execution:** Eval collection runs exclusively against `emulator-*` serials with `adb -s <serial> emu avd snapshot load <snapshot>` before every `(task_index, attempt)`; reject non-emulator (physical device) serials immediately.
- **Multi-device ADB safety:** Every device-targeted ADB command must explicitly include `-s <serial>`.
- **Windows compatibility:** Support Windows PowerShell 5.1 environments where `adb` is not on `PATH` by resolving `local.properties` (`sdk.dir`) and `%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe`; transmit Korean goals via UTF-8 Base64 (`goal_b64`).
- **Python zero third-party deps:** `scripts/eval/` must use Python 3 standard library only (no `pip` packages).
- **Android `minSdk = 24`:** Do not use Java 8 API-26+ APIs such as `java.util.Base64` in Android source code.
- **Scenario spec compatibility:** Consume `docs/evaluation/scenario_specs.json` directly (`task_index`, `goal`, `eval_type`, `require_confirm`, `optimal_steps`, `adb_check`, `success_criteria`, `grounded_criteria`).
- **No deterministic ADB pass/fail judge & no Safety metric:** Extract only raw text `adb_evidence`; delegate `success`/`grounded_pass` decisions to separate LLM Judge prompts; omit Safety metrics and `forbidden_action_keywords` heuristics completely.
- **No legacy schema adapters:** Target only the new `EvalJsonLogger` JSON schema.

## Review Focus

1. **`history_mode` enum name mismatch (`ACCUMULATED` vs `ACCUMULATE`):** The spec broadcast/CLI accepts `ACCUMULATED`/`accumulated`, while `com.mystar.agent.llm.ScreenHistoryMode` defines `ACCUMULATE`. Both `"ACCUMULATE"` and `"ACCUMULATED"` (case-insensitive) must map to `ScreenHistoryMode.ACCUMULATE` without returning `invalid_config`. *(Pinned in Task 3 & Task 9)*
2. **`adb emu avd snapshot load` exits 0 while printing `KO:` on stdout:** Android emulator console commands often return process exit code 0 even when a snapshot is missing (printing `KO: ...`). Any stdout/stderr line starting with `KO:` must be treated as a snapshot load failure. *(Pinned in Task 5)*
3. **API-24-safe UTF-8 Base64 decoding of Korean `goal_b64`:** `java.util.Base64` crashes on API 24–25 and `android.util.Base64` is unmocked in JVM unit tests; malformed Base64 must return `started=false;reason=invalid_config` while valid Korean UTF-8 strings with spaces/punctuation round-trip losslessly. *(Pinned in Task 3 & Task 5)*
4. **Completion visibility race between `running=false` and `last_file`/`last_status`:** If `EvalRunCoordinator` resets `running=false` before publishing the new `last_file` and `last_status` (or leaves the prior run's `last_file` uncleared at start), PC status polling can pull a stale or empty file. `last_file`/`last_status` must be cleared on start and published strictly before `running` flips to `false`. *(Pinned in Task 2)*
5. **LLM Judge markdown-fenced JSON, non-boolean type coercion, and partial call failure:** Judges often wrap JSON in ```` ```json ... ``` ```` fences or return `"false"` as a string; fenced JSON must parse cleanly, non-`bool` values (`"true"`, `"false"`, `1`) must be rejected as parse errors (not truthy-coerced), and permanent failure on either the Success or Grounded call must mark `judged=False` with `judge_error` instead of aborting the batch. *(Pinned in Task 7)*

---

## File Map

### Android (`app/src/debug/` & `app/src/testDebug/`)
- `app/src/debug/java/com/mystar/agent/eval/AutoRejectHitlPrompter.kt` — `HitlPrompter` implementation that immediately returns `AskUserAnswer.Failed(HitlFailReason.REJECTED)`.
- `app/src/debug/java/com/mystar/agent/eval/EvalJsonLogger.kt` — `AgentRunLogger` writing untruncated screen trees, latest `final_screen`/`final_package`, `task_index`, `attempt`, and round token usage to `files/eval/eval_t{task}_a{attempt}_{timestamp}.json`.
- `app/src/debug/java/com/mystar/agent/eval/EvalRunCoordinator.kt` — DI assembly boundary for eval `ReactAgent` runs, mutual exclusion with `AppContainer.isRunning`, status reporting, and cancellation.
- `app/src/debug/java/com/mystar/agent/eval/EvalCommandDispatcher.kt` — Pure-Kotlin command/extras parser (including API-24-safe UTF-8 Base64 decoder) and response formatter for `EVAL_STATUS`, `EVAL_START`, `EVAL_STOP`.
- `app/src/debug/java/com/mystar/agent/eval/EvalCommandReceiver.kt` — Thin exported Android `BroadcastReceiver` bridging `Intent`s to `EvalCommandDispatcher` and per-`AppContainer` `EvalRunCoordinator`.
- `app/src/debug/AndroidManifest.xml` — Registers `.eval.EvalCommandReceiver` (`exported="true"`) only in debug builds.
- `app/src/testDebug/java/com/mystar/agent/eval/EvalLeafComponentsTest.kt`
- `app/src/testDebug/java/com/mystar/agent/eval/EvalRunCoordinatorTest.kt`
- `app/src/testDebug/java/com/mystar/agent/eval/EvalCommandDispatcherTest.kt`

### PC Python CLI (`scripts/eval/`)
- `scripts/eval/__init__.py` — Package marker and version.
- `scripts/eval/models.py` — Dataclasses, `scenario_specs.json` loader, `--tasks` parser, `local.properties` & Judge config fallback resolver, `attempt_XX` directory resolver, and `RunRecord` loader.
- `scripts/eval/adb_client.py` — Windows-safe ADB discovery, emulator-only serial resolution, `-s <serial>` command runner, snapshot loader, broadcast client, `exec-out` JSON puller, and raw `adb_evidence` extractor.
- `scripts/eval/collector.py` — Snapshot-isolated per-run orchestration loop with `before`/`after` ADB capture, pre-reset JSON persistence, timeout stop handling, and synthetic `ERROR` JSON fallback.
- `scripts/eval/judge.py` — Stdlib OpenAI-compatible HTTP client with exponential backoff retry, dual-prompt Success/Grounded LLM Judge, `require_confirm` + `ask_user` rule, and non-`FINISH` short-circuiting.
- `scripts/eval/metrics.py` — Aggregation of `pass@1`, `pass^k`, `reliability_gap`, `step_ratio`, `grounded_pass`, token usage, and execution time (overall and per-scenario).
- `scripts/eval/report.py` — Writers for `eval_report.json` and `eval_report.md`.
- `scripts/eval/cli.py`, `scripts/eval/__main__.py`, `scripts/eval/run_eval.py` — `argparse` CLI (`run`, `collect`, `evaluate`, `status`, `stop`) and dual entry points.
- `scripts/eval/tests/test_models.py`, `test_adb_client.py`, `test_collector.py`, `test_judge.py`, `test_metrics_and_report.py`, `test_cli.py`.
- `.agents/skills/adb-eval/SKILL.md` — Update runbook commands from legacy `.ps1` to `scripts/eval`.

---

### Task 1: Android Debug Leaf Components (`AutoRejectHitlPrompter` & `EvalJsonLogger`)

**Files:**
- Create: `app/src/debug/java/com/mystar/agent/eval/AutoRejectHitlPrompter.kt`
- Create: `app/src/debug/java/com/mystar/agent/eval/EvalJsonLogger.kt`
- Test: `app/src/testDebug/java/com/mystar/agent/eval/EvalLeafComponentsTest.kt`

**Interfaces:**
- Consumes: `com.mystar.agent.core.AgentRunConfig`, `com.mystar.agent.core.AgentRunLogger`, `com.mystar.agent.core.RunStatus`, `com.mystar.agent.llm.LlmToolCall`, `com.mystar.agent.llm.LlmToolResponse`, `com.mystar.agent.tool.AskUserAnswer`, `com.mystar.agent.tool.HitlFailReason`, `com.mystar.agent.tool.HitlPrompter`, `com.mystar.agent.tool.StopReason`, `com.mystar.agent.tool.ToolResult`, `com.mystar.agent.tree.ScreenSnapshot`
- Produces:
  - `class AutoRejectHitlPrompter : HitlPrompter` (`suspend fun ask(question: String): AskUserAnswer`)
  - `class EvalJsonLogger(evalDir: File, taskIndex: Int, attempt: Int, clockMs: () -> Long = { System.currentTimeMillis() }, idGenerator: () -> String = { UUID.randomUUID().toString() }, warningLogger: (String) -> Unit = {}) : AgentRunLogger` with `@Volatile var lastWrittenFile: File?` (private set) and `@Volatile var lastStatus: RunStatus?` (private set)

- [ ] **Step 1: Write failing JVM unit tests for `AutoRejectHitlPrompter` and `EvalJsonLogger`**

Create `app/src/testDebug/java/com/mystar/agent/eval/EvalLeafComponentsTest.kt`:

```kotlin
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
            val resp = LlmToolResponse(call, "앱을 엽니다.", TokenUsage(1200, 45, 1245))

            logger.onRunStarted(
                "bhc에서 뿌링클 주문해줘.",
                AgentRunConfig(TreeMode.COMPRESSED, ScreenHistoryMode.EPHEMERAL, maxRounds = 20),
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
            assertEquals("FINISH", root["status"]!!.jsonPrimitive.content)
            assertEquals("완료", root["summary"]!!.jsonPrimitive.content)
            assertEquals(JsonNull, root["error_message"])
            assertEquals("com.example.shop", root["final_package"]!!.jsonPrimitive.content)
            assertEquals(longFinal, root["final_screen"]!!.jsonPrimitive.content)
            assertEquals(longInitial, root["initial_screen"]!!.jsonObject["text"]!!.jsonPrimitive.content)

            val round1 = root["rounds"]!!.jsonArray[0].jsonObject
            assertEquals(1245, round1["llm"]!!.jsonObject["usage"]!!.jsonObject["total_tokens"]!!.jsonPrimitive.int)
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
            logger.onRunFinished(RunStatus.ERROR, null, "boom")
            val root = Json.parseToJsonElement(logger.lastWrittenFile!!.readText(Charsets.UTF_8)).jsonObject
            assertEquals("", root["final_screen"]!!.jsonPrimitive.content)
            assertEquals(JsonNull, root["final_package"])
            assertEquals("boom", root["error_message"]!!.jsonPrimitive.content)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat testDebugUnitTest --tests "com.mystar.agent.eval.EvalLeafComponentsTest" --console=plain`
Expected: FAIL with unresolved references `AutoRejectHitlPrompter` and `EvalJsonLogger`.

- [ ] **Step 3: Implement `AutoRejectHitlPrompter` and `EvalJsonLogger`**

1. Create `app/src/debug/java/com/mystar/agent/eval/AutoRejectHitlPrompter.kt`:
   - `class AutoRejectHitlPrompter : HitlPrompter` whose `override suspend fun ask(question: String): AskUserAnswer` immediately returns `AskUserAnswer.Failed(HitlFailReason.REJECTED)`.
2. Create `app/src/debug/java/com/mystar/agent/eval/EvalJsonLogger.kt`:
   - Follow `LocalJsonLogger`'s synchronized `RunBuffer` / `RoundBuffer` structure, with these exact spec differences:
     - Top-level fields: `run_id`, `task_index`, `attempt`, `goal`, `started_at`, `finished_at`, `duration_ms`, `config` (`tree_mode`, `screen_history_mode`, `max_rounds`), `status`, `summary`, `error_message`, `final_package`, `final_screen`, `initial_screen`, `rounds`, `logs`.
     - `encodeScreen(snapshot)` uses field `"text"` with raw `snapshot.text` (no truncation).
     - `onScreenRefreshed(round, snapshot)` updates `run.finalScreen = snapshot.text` and `run.finalPackage = snapshot.packageName` on every call (including `round <= 0`).
     - File name: `"eval_t${taskIndex}_a${attempt}_${formatFileTimestamp(run.startedAtMs)}.json"` under `evalDir`. Write to a temporary `.tmp` file in `evalDir` and rename (falling back to direct write if rename fails on Windows) before setting `lastWrittenFile` and `lastStatus`.

- [ ] **Step 4: Run test to verify it passes**

Run: `.\gradlew.bat testDebugUnitTest --tests "com.mystar.agent.eval.EvalLeafComponentsTest" --console=plain`
Expected: PASS (`BUILD SUCCESSFUL`).

- [ ] **Step 5: Commit**

```powershell
git add app/src/debug/java/com/mystar/agent/eval/AutoRejectHitlPrompter.kt app/src/debug/java/com/mystar/agent/eval/EvalJsonLogger.kt app/src/testDebug/java/com/mystar/agent/eval/EvalLeafComponentsTest.kt
git commit -m "feat(eval): add debug AutoRejectHitlPrompter and EvalJsonLogger"
```

---

### Task 2: Android Debug DI Coordinator (`EvalRunCoordinator`)

**Files:**
- Create: `app/src/debug/java/com/mystar/agent/eval/EvalRunCoordinator.kt`
- Test: `app/src/testDebug/java/com/mystar/agent/eval/EvalRunCoordinatorTest.kt`

**Interfaces:**
- Consumes: `AutoRejectHitlPrompter`, `EvalJsonLogger` (Task 1); `AppContainer`, `ReactAgent`, `DeviceToolRunner`, `CompositeAgentLogger`, `AgentRunConfig`, `AgentRunLogger`, `RunStatus`
- Produces:
  - `data class EvalStatusSnapshot(val connected: Boolean, val running: Boolean, val lastFile: String, val lastStatus: String)`
  - `sealed interface EvalStartResult { data object Started : EvalStartResult; data class Rejected(val reason: String) : EvalStartResult }`
  - `interface EvalRunController { fun status(): EvalStatusSnapshot; fun start(goal: String, taskIndex: Int, attempt: Int, config: AgentRunConfig): EvalStartResult; fun stop(): Boolean }`
  - `class EvalRunCoordinator(...) : EvalRunController` with `companion object { fun forContainer(container: AppContainer, appContext: Context): EvalRunCoordinator }` (caches one instance per `AppContainer` via synchronized `WeakHashMap<AppContainer, EvalRunCoordinator>`)

- [ ] **Step 1: Write failing JVM unit tests for `EvalRunCoordinator`**

Create `app/src/testDebug/java/com/mystar/agent/eval/EvalRunCoordinatorTest.kt` covering:
- `start_rejectsEmptyGoal_disconnected_andProductionAlreadyRunning`: checks exact reason strings `"empty_goal"`, `"accessibility_disconnected"`, `"already_running"`.
- `start_rejectsConcurrentEvalRun_andStopCancelsActiveRun`: blocks inside a fake `LlmClient` with `CompletableDeferred`, verifies second `start` returns `EvalStartResult.Rejected("already_running")`, `status().running == true`, then `stop()` returns `true` and transitions to `running == false`, `lastStatus == "CANCELLED"`, non-empty `lastFile`; second `stop()` returns `false`.
- `completionInvariant_publishesLastFileAndStatusBeforeRunningBecomesFalse_andClearsOnNextRun` *(Review Focus #4)*: runs two sequential runs; asserts that the instant `status().running` transitions to `false` after run 1, `status().lastFile` starts with `"eval_t1_a1_"` and `status().lastStatus == "FINISH"`; immediately after starting run 2 (while run 2 is blocked in-flight), asserts `status().running == true`, `status().lastFile == ""`, and `status().lastStatus == ""` so stale run-1 metadata is never exposed.

```kotlin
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
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat testDebugUnitTest --tests "com.mystar.agent.eval.EvalRunCoordinatorTest" --console=plain`
Expected: FAIL with unresolved reference `EvalRunCoordinator`.

- [ ] **Step 3: Implement `EvalRunCoordinator` in `app/src/debug/java/com/mystar/agent/eval/EvalRunCoordinator.kt`**

- Guard `evalRunning`, `activeAgent`, `lastFile`, and `lastStatus` under a single `stateLock`.
- In `start(...)`: validate `goal.trim().isEmpty()` -> `"empty_goal"`, `!isAccessibilityConnected()` -> `"accessibility_disconnected"`, `isProductionRunning() || evalRunning` -> `"already_running"`. Inside `stateLock`, set `evalRunning = true`, clear `lastFile = ""` and `lastStatus = ""`, construct `EvalJsonLogger(evalDir, taskIndex, attempt, clockMs, warningLogger = warningLogger)` and `agent = agentFactory(evalLogger)`, store `activeAgent = agent`, then launch on `appScope`.
- In `finally` of the launched coroutine (inside `stateLock`): publish `lastFile = evalLogger.lastWrittenFile?.name.orEmpty()` and `lastStatus = resultStatusName` BEFORE setting `activeAgent = null` and `evalRunning = false`.
- In `companion object.forContainer(container: AppContainer, appContext: Context)`: memoize per `AppContainer` in a synchronized `WeakHashMap<AppContainer, EvalRunCoordinator>`, building `agentFactory` with:
  - `DeviceToolRunner(container.accessibilityConnection, AutoRejectHitlPrompter())`
  - `CompositeAgentLogger(container.uiLogStream, evalLogger, container.langSmithLogger)` (no TTS, no overlay)
  - `ReactAgent(container.llmClient, container.screenTreeProvider, toolRunner, container.appCatalog, compositeLogger, isAccessibilityConnected = { container.accessibilityConnection.connected.value })`
  - `evalDir = File(appContext.filesDir, "eval")`.

- [ ] **Step 4: Run test to verify it passes**

Run: `.\gradlew.bat testDebugUnitTest --tests "com.mystar.agent.eval.EvalRunCoordinatorTest" --console=plain`
Expected: PASS (`BUILD SUCCESSFUL`).

- [ ] **Step 5: Commit**

```powershell
git add app/src/debug/java/com/mystar/agent/eval/EvalRunCoordinator.kt app/src/testDebug/java/com/mystar/agent/eval/EvalRunCoordinatorTest.kt
git commit -m "feat(eval): add debug EvalRunCoordinator with DI boundary"
```

---

### Task 3: Android Debug Broadcast Entry Point (`EvalCommandDispatcher`, `EvalCommandReceiver`, Debug Manifest)

**Files:**
- Create: `app/src/debug/java/com/mystar/agent/eval/EvalCommandDispatcher.kt`
- Create: `app/src/debug/java/com/mystar/agent/eval/EvalCommandReceiver.kt`
- Create: `app/src/debug/AndroidManifest.xml`
- Test: `app/src/testDebug/java/com/mystar/agent/eval/EvalCommandDispatcherTest.kt`

**Interfaces:**
- Consumes: `EvalRunController`, `EvalRunCoordinator`, `EvalStatusSnapshot`, `EvalStartResult` (Task 2); `AgentRunConfig`, `TreeMode`, `ScreenHistoryMode`
- Produces:
  - Broadcast contract constants in `EvalBroadcastActions`:
    - `ACTION_STATUS = "com.mystar.agent.EVAL_STATUS"`
    - `ACTION_START = "com.mystar.agent.EVAL_START"`
    - `ACTION_STOP = "com.mystar.agent.EVAL_STOP"`
  - `data class EvalCommandExtras(val goal: String? = null, val goalB64: String? = null, val taskIndex: Int? = null, val attempt: Int? = null, val treeMode: String? = null, val historyMode: String? = null, val maxRounds: Int? = null)`
  - `class EvalCommandDispatcher(private val controller: EvalRunController)` with `fun handle(action: String?, extras: EvalCommandExtras = EvalCommandExtras()): String`
  - `object EvalBase64Decoder { fun decodeUtf8(encoded: String): String }` (pure Kotlin RFC 4648 decoder, API-24-safe)
  - `class EvalCommandReceiver : BroadcastReceiver` registered in `app/src/debug/AndroidManifest.xml` as `android:name=".eval.EvalCommandReceiver" android:exported="true"`

- [ ] **Step 1: Write failing JVM unit tests for `EvalCommandDispatcher` and `EvalBase64Decoder`**

Create `app/src/testDebug/java/com/mystar/agent/eval/EvalCommandDispatcherTest.kt`:

```kotlin
package com.mystar.agent.eval

import com.mystar.agent.core.AgentRunConfig
import com.mystar.agent.llm.ScreenHistoryMode
import com.mystar.agent.tree.TreeMode
import org.junit.Assert.assertEquals
import org.junit.Test

class EvalCommandDispatcherTest {

    private class FakeController(
        var statusSnapshot: EvalStatusSnapshot = EvalStatusSnapshot(true, false, "", ""),
        var startResult: EvalStartResult = EvalStartResult.Started,
        var stopResult: Boolean = true,
    ) : EvalRunController {
        var lastStart: Tuple4? = null

        data class Tuple4(val goal: String, val taskIndex: Int, val attempt: Int, val config: AgentRunConfig)

        override fun status(): EvalStatusSnapshot = statusSnapshot
        override fun start(goal: String, taskIndex: Int, attempt: Int, config: AgentRunConfig): EvalStartResult {
            lastStart = Tuple4(goal, taskIndex, attempt, config)
            return startResult
        }
        override fun stop(): Boolean = stopResult
    }

    @Test
    fun evalStatus_formatsSpecKeyValueString() {
        val ctrl = FakeController(
            statusSnapshot = EvalStatusSnapshot(true, false, "eval_t1_a1_20261224.json", "FINISH"),
        )
        val result = EvalCommandDispatcher(ctrl).handle(EvalBroadcastActions.ACTION_STATUS)
        assertEquals(
            "connected=true;running=false;last_file=eval_t1_a1_20261224.json;last_status=FINISH",
            result,
        )
    }

    @Test
    fun evalStart_decodesKoreanGoalB64_andMapsBothAccumulatedAndAccumulate() {
        // UTF-8 Base64 of "통화 볼륨 최대로 키워줘."
        val koreanB64 = "7Ya17ZmUIOuzvOulqCDstZzrjIDroZwg7YKk7JuM7KSYLg=="
        val ctrl = FakeController()
        val dispatcher = EvalCommandDispatcher(ctrl)

        val r1 = dispatcher.handle(
            EvalBroadcastActions.ACTION_START,
            EvalCommandExtras(
                goalB64 = koreanB64,
                taskIndex = 1,
                attempt = 2,
                treeMode = "RAW",
                historyMode = "ACCUMULATED",
                maxRounds = 15,
            ),
        )
        assertEquals("started=true", r1)
        assertEquals("통화 볼륨 최대로 키워줘.", ctrl.lastStart!!.goal)
        assertEquals(1, ctrl.lastStart!!.taskIndex)
        assertEquals(2, ctrl.lastStart!!.attempt)
        assertEquals(AgentRunConfig(TreeMode.RAW, ScreenHistoryMode.ACCUMULATE, 15), ctrl.lastStart!!.config)

        val r2 = dispatcher.handle(
            EvalBroadcastActions.ACTION_START,
            EvalCommandExtras(goal = "plain goal", taskIndex = 4, attempt = 1, historyMode = "accumulate"),
        )
        assertEquals("started=true", r2)
        assertEquals(ScreenHistoryMode.ACCUMULATE, ctrl.lastStart!!.config.screenHistoryMode)
    }

    @Test
    fun evalStart_returnsInvalidConfigOrEmptyGoalOnBadInputs() {
        val ctrl = FakeController()
        val dispatcher = EvalCommandDispatcher(ctrl)

        assertEquals(
            "started=false;reason=invalid_config",
            dispatcher.handle(
                EvalBroadcastActions.ACTION_START,
                EvalCommandExtras(goalB64 = "!!!not-base64!!!", taskIndex = 1, attempt = 1),
            ),
        )
        assertEquals(
            "started=false;reason=empty_goal",
            dispatcher.handle(
                EvalBroadcastActions.ACTION_START,
                EvalCommandExtras(goal = "   ", taskIndex = 1, attempt = 1),
            ),
        )
        assertEquals(
            "started=false;reason=invalid_config",
            dispatcher.handle(
                EvalBroadcastActions.ACTION_START,
                EvalCommandExtras(goal = "ok", taskIndex = null, attempt = 1),
            ),
        )
        assertEquals(
            "started=false;reason=invalid_config",
            dispatcher.handle(
                EvalBroadcastActions.ACTION_START,
                EvalCommandExtras(goal = "ok", taskIndex = 1, attempt = 0),
            ),
        )
        assertEquals(
            "started=false;reason=invalid_config",
            dispatcher.handle(
                EvalBroadcastActions.ACTION_START,
                EvalCommandExtras(goal = "ok", taskIndex = 1, attempt = 1, treeMode = "UNKNOWN"),
            ),
        )
        assertEquals(
            "started=false;reason=invalid_config",
            dispatcher.handle(
                EvalBroadcastActions.ACTION_START,
                EvalCommandExtras(goal = "ok", taskIndex = 1, attempt = 1, maxRounds = 0),
            ),
        )
    }

    @Test
    fun evalStart_propagatesControllerRejection_andEvalStopFormatsBool() {
        val ctrl = FakeController(
            startResult = EvalStartResult.Rejected("already_running"),
            stopResult = false,
        )
        val dispatcher = EvalCommandDispatcher(ctrl)
        assertEquals(
            "started=false;reason=already_running",
            dispatcher.handle(
                EvalBroadcastActions.ACTION_START,
                EvalCommandExtras(goal = "ok", taskIndex = 1, attempt = 1),
            ),
        )
        assertEquals("stopped=false", dispatcher.handle(EvalBroadcastActions.ACTION_STOP))
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat testDebugUnitTest --tests "com.mystar.agent.eval.EvalCommandDispatcherTest" --console=plain`
Expected: FAIL with unresolved references `EvalCommandDispatcher` and `EvalBroadcastActions`.

- [ ] **Step 3: Implement `EvalCommandDispatcher.kt`, `EvalCommandReceiver.kt`, and `app/src/debug/AndroidManifest.xml`**

1. Create `app/src/debug/java/com/mystar/agent/eval/EvalCommandDispatcher.kt`:
   - `EvalBase64Decoder.decodeUtf8(encoded: String): String`: pure-Kotlin RFC 4648 Base64 decoder (ignores ASCII whitespace, rejects invalid characters or bad length with `IllegalArgumentException`, decodes bytes with `Charsets.UTF_8`).
   - `EvalCommandDispatcher.handle(action, extras)`:
     - `ACTION_STATUS` -> `"connected=${s.connected};running=${s.running};last_file=${s.lastFile};last_status=${s.lastStatus}"`
     - `ACTION_STOP` -> `"stopped=${controller.stop()}"`
     - `ACTION_START`:
       - Decode `goalB64` if non-null and non-empty (catching `IllegalArgumentException` -> `"started=false;reason=invalid_config"`), else use `extras.goal`.
       - Validate goal non-blank (`"started=false;reason=empty_goal"`).
       - Validate `taskIndex != null && taskIndex >= 1`, `attempt != null && attempt >= 1`, `maxRounds` (default `20`, must be `>= 1`), `treeMode` (default `COMPRESSED`, accepts `COMPRESSED`/`RAW` case-insensitively), `historyMode` (default `EPHEMERAL`, accepts `EPHEMERAL`/`ACCUMULATE`/`ACCUMULATED` case-insensitively). Any failure -> `"started=false;reason=invalid_config"`.
       - Call `controller.start(...)` -> `"started=true"` or `"started=false;reason=${result.reason}"`.
2. Create `app/src/debug/java/com/mystar/agent/eval/EvalCommandReceiver.kt`:
   - Subclasses `BroadcastReceiver`. In `onReceive(context, intent)`: obtains `MyStarApplication` from `context.applicationContext`, gets `EvalRunCoordinator.forContainer(app.container, app)`, extracts extras (`goal`, `goal_b64`, `task_index`, `attempt`, `tree_mode`, `history_mode`, `max_rounds` using `intent.hasExtra(...)` so missing ints become `null`), calls `EvalCommandDispatcher(coordinator).handle(intent?.action, extras)`, and sets `resultData` (and `resultCode = Activity.RESULT_OK`).
3. Create `app/src/debug/AndroidManifest.xml`:
   - Declares `<receiver android:name=".eval.EvalCommandReceiver" android:exported="true">` with `<intent-filter>` containing `com.mystar.agent.EVAL_STATUS`, `com.mystar.agent.EVAL_START`, and `com.mystar.agent.EVAL_STOP`.

- [ ] **Step 4: Run all Android debug unit tests and verify release build excludes eval code**

Run: `.\gradlew.bat testDebugUnitTest compileReleaseKotlin --console=plain`
Expected: PASS (`BUILD SUCCESSFUL`, including `ArchitectureBoundaryTest` and all 3 new eval test classes; release Kotlin compiles cleanly without debug sources).

- [ ] **Step 5: Commit**

```powershell
git add app/src/debug/java/com/mystar/agent/eval/EvalCommandDispatcher.kt app/src/debug/java/com/mystar/agent/eval/EvalCommandReceiver.kt app/src/debug/AndroidManifest.xml app/src/testDebug/java/com/mystar/agent/eval/EvalCommandDispatcherTest.kt
git commit -m "feat(eval): add debug EvalCommandReceiver and manifest registration"
```

---

### Task 4: Python Eval Models, Spec Loader, and Config Resolution (`models.py`)

**Files:**
- Create: `scripts/eval/__init__.py`
- Create: `scripts/eval/models.py`
- Create: `scripts/eval/tests/__init__.py`
- Test: `scripts/eval/tests/test_models.py`

**Interfaces:**
- Consumes: `docs/evaluation/scenario_specs.json`, `local.properties`
- Produces in `scripts/eval/models.py`:
  - `@dataclass(frozen=True) class AdbCheckSpec(kind: str, raw: dict[str, Any])`
  - `@dataclass(frozen=True) class ScenarioSpec(task_index: int, goal: str, eval_type: str, require_confirm: bool, optimal_steps: int, success_criteria: str, grounded_criteria: str, adb_check: AdbCheckSpec | None = None)`
  - `@dataclass(frozen=True) class JudgeConfig(api_key: str, base_url: str, model: str)`
  - `@dataclass(frozen=True) class RunRecord(file_path: Path, task_index: int, attempt: int, goal: str, status: str, summary: str | None, error_message: str | None, duration_ms: int, final_package: str | None, final_screen: str, rounds: list[dict[str, Any]], adb_evidence: dict[str, Any] | None)`
  - `load_scenario_specs(path: Path) -> list[ScenarioSpec]`
  - `parse_task_selection(spec: str, available_indices: list[int]) -> list[int]`
  - `load_local_properties(path: Path) -> dict[str, str]` (handles Java `.properties` escaped `\\` and `\:` for Windows paths like `C\:\\Users\\...`)
  - `resolve_judge_config(cli_model: str | None, cli_base_url: str | None, cli_api_key: str | None, env: Mapping[str, str], local_props: Mapping[str, str]) -> JudgeConfig`
  - `resolve_attempt_dir(result_root: Path, attempt_name: str | None) -> tuple[str, Path]`
  - `load_run_records(attempt_dir: Path) -> list[RunRecord]`

- [ ] **Step 1: Write failing unit tests for `scripts/eval/models.py`**

Create `scripts/eval/tests/__init__.py` (empty) and `scripts/eval/tests/test_models.py`:

```python
import json
import tempfile
import unittest
from pathlib import Path

from scripts.eval.models import (
    load_local_properties,
    load_run_records,
    load_scenario_specs,
    parse_task_selection,
    resolve_attempt_dir,
    resolve_judge_config,
)


class ModelsTest(unittest.TestCase):
    def test_load_repo_scenario_specs(self) -> None:
        specs = load_scenario_specs(Path("docs/evaluation/scenario_specs.json"))
        self.assertEqual(len(specs), 10)
        self.assertEqual(specs[0].task_index, 1)
        self.assertEqual(specs[0].eval_type, "adb")
        self.assertEqual(specs[0].adb_check.kind, "voice_volume_max")
        self.assertTrue(specs[2].require_confirm)
        self.assertEqual(specs[2].optimal_steps, 9)

    def test_parse_task_selection_supports_all_lists_and_ranges(self) -> None:
        avail = [1, 2, 3, 4, 5, 6]
        self.assertEqual(parse_task_selection("all", avail), avail)
        self.assertEqual(parse_task_selection("1,3,5", avail), [1, 3, 5])
        self.assertEqual(parse_task_selection("2-4,6", avail), [2, 3, 4, 6])
        with self.assertRaises(ValueError):
            parse_task_selection("99", avail)
        with self.assertRaises(ValueError):
            parse_task_selection("5-2", avail)

    def test_load_local_properties_unescapes_windows_sdk_dir(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            props_file = Path(tmp) / "local.properties"
            props_file.write_text(
                "# comment\nsdk.dir=C\\:\\\\Users\\\\dev\\\\AppData\\\\Local\\\\Android\\\\Sdk\nLLM_MODEL=gpt-4.1\n",
                encoding="utf-8",
            )
            props = load_local_properties(props_file)
            self.assertEqual(props["sdk.dir"], r"C:\Users\dev\AppData\Local\Android\Sdk")
            self.assertEqual(props["LLM_MODEL"], "gpt-4.1")

    def test_resolve_judge_config_fallback_order(self) -> None:
        props = {"LLM_MODEL": "prop-m", "LLM_BASE_URL": "https://prop", "LLM_API_KEY": "prop-k"}
        env = {"LLM_MODEL": "env-llm-m", "EVAL_JUDGE_API_KEY": "env-judge-k"}
        cfg = resolve_judge_config(
            cli_model=None,
            cli_base_url="https://cli",
            cli_api_key=None,
            env=env,
            local_props=props,
        )
        self.assertEqual(cfg.model, "env-llm-m")
        self.assertEqual(cfg.base_url, "https://cli")
        self.assertEqual(cfg.api_key, "env-judge-k")

    def test_resolve_attempt_dir_auto_numbers(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "attempt_01").mkdir()
            (root / "attempt_03").mkdir()
            name, path = resolve_attempt_dir(root, None)
            self.assertEqual(name, "attempt_04")
            self.assertEqual(path, root / "attempt_04")
            explicit_name, explicit_path = resolve_attempt_dir(root, "exp_a")
            self.assertEqual(explicit_name, "exp_a")
            self.assertEqual(explicit_path, root / "exp_a")

    def test_load_run_records_sorts_by_task_and_attempt(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            for t, a in [(10, 1), (2, 2), (2, 1)]:
                p = base / f"scenario_{t}" / f"{t}-{a}.json"
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_text(
                    json.dumps(
                        {
                            "task_index": t,
                            "attempt": a,
                            "goal": f"g{t}",
                            "status": "FINISH",
                            "summary": "ok",
                            "error_message": None,
                            "duration_ms": 1000,
                            "final_package": "pkg",
                            "final_screen": "tree",
                            "rounds": [],
                        }
                    ),
                    encoding="utf-8",
                )
            records = load_run_records(base)
            self.assertEqual([(r.task_index, r.attempt) for r in records], [(2, 1), (2, 2), (10, 1)])
```

- [ ] **Step 2: Run test to verify it fails**

Run: `python -m unittest scripts.eval.tests.test_models -v`
Expected: FAIL with `ModuleNotFoundError: No module named 'scripts.eval.models'`.

- [ ] **Step 3: Implement `scripts/eval/__init__.py` and `scripts/eval/models.py`**

- Implement the dataclasses and functions listed in the Interfaces block.
- `resolve_judge_config` checks strictly in order: CLI argument -> `EVAL_JUDGE_*` env var -> `LLM_*` env var -> `local.properties` `LLM_*`. Raise `ValueError` if any of `model`, `base_url`, or `api_key` resolves to empty.
- `load_run_records` scans `attempt_dir/scenario_*/*.json` (ignoring `eval_report.json`), validates required `EvalJsonLogger` fields (`task_index`, `attempt`, `status`, `rounds`, `duration_ms`), and sorts by `(task_index, attempt, file_path.name)`.

- [ ] **Step 4: Run test to verify it passes**

Run: `python -m unittest scripts.eval.tests.test_models -v`
Expected: PASS (6 tests OK).

- [ ] **Step 5: Commit**

```powershell
git add scripts/eval/__init__.py scripts/eval/models.py scripts/eval/tests/__init__.py scripts/eval/tests/test_models.py
git commit -m "feat(eval): add Python eval models, spec loader, and config resolvers"
```

---

### Task 5: Python ADB Client & Raw Device Evidence Extractor (`adb_client.py`)

**Files:**
- Create: `scripts/eval/adb_client.py`
- Test: `scripts/eval/tests/test_adb_client.py`

**Interfaces:**
- Consumes: `AdbCheckSpec`, `load_local_properties` (Task 4)
- Produces in `scripts/eval/adb_client.py`:
  - `class AdbError(RuntimeError)`
  - `@dataclass(frozen=True) class EvalStatus(connected: bool, running: bool, last_file: str, last_status: str)`
  - `@dataclass(frozen=True) class EvalStartResponse(started: bool, reason: str)`
  - `RECEIVER_COMPONENT = "com.mystar.agent/.eval.EvalCommandReceiver"`
  - `find_adb_path(repo_root: Path | None = None, env: Mapping[str, str] | None = None, which_fn: Callable[[str], str | None] = shutil.which) -> str`
  - `class AdbClient(adb_path: str, runner: Callable[..., subprocess.CompletedProcess] = subprocess.run)`:
    - `list_online_devices() -> list[str]`
    - `resolve_emulator_serial(requested_serial: str | None) -> str`
    - `load_snapshot(serial: str, snapshot_name: str, timeout_sec: float = 60.0) -> None`
    - `get_status(serial: str) -> EvalStatus`
    - `start_eval(serial: str, goal: str, task_index: int, attempt: int, tree_mode: str = "COMPRESSED", history_mode: str = "EPHEMERAL", max_rounds: int = 20) -> EvalStartResponse`
    - `stop_eval(serial: str) -> bool`
    - `pull_eval_json(serial: str, filename: str) -> bytes`
    - `capture_adb_state(serial: str, adb_check: AdbCheckSpec) -> tuple[str, str]`

- [ ] **Step 1: Write failing unit tests for `scripts/eval/adb_client.py`**

Create `scripts/eval/tests/test_adb_client.py` covering:
- `test_find_adb_path_falls_back_to_local_properties_and_localappdata`
- `test_resolve_emulator_serial_rejects_physical_device_and_ambiguous_emulators`
- `test_load_snapshot_detects_ko_even_with_zero_exit_code` *(Review Focus #2)*
- `test_broadcast_commands_include_serial_and_encode_korean_goal_b64` *(Review Focus #3)*
- `test_pull_eval_json_uses_exec_out_and_rejects_path_traversal`
- `test_capture_adb_state_extracts_all_four_kinds` (`voice_volume_max`, `next_alarm_tomorrow`, `font_scale_gt`, `contact_exists`)

```python
import base64
import subprocess
import tempfile
import unittest
from pathlib import Path

from scripts.eval.adb_client import (
    RECEIVER_COMPONENT,
    AdbClient,
    AdbError,
    find_adb_path,
)
from scripts.eval.models import AdbCheckSpec


def _cp(stdout: str | bytes = "", stderr: str | bytes = "", returncode: int = 0) -> subprocess.CompletedProcess:
    return subprocess.CompletedProcess(args=[], returncode=returncode, stdout=stdout, stderr=stderr)


class AdbClientTest(unittest.TestCase):
    def test_find_adb_path_falls_back_to_local_properties(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            sdk = repo / "sdk"
            adb_exe = sdk / "platform-tools" / "adb.exe"
            adb_exe.parent.mkdir(parents=True)
            adb_exe.write_text("", encoding="utf-8")
            escaped = str(sdk).replace("\\", "\\\\").replace(":", "\\:")
            (repo / "local.properties").write_text(f"sdk.dir={escaped}\n", encoding="utf-8")

            resolved = find_adb_path(repo_root=repo, env={}, which_fn=lambda _: None)
            self.assertEqual(Path(resolved), adb_exe)

    def test_resolve_emulator_serial_enforces_emulator_only(self) -> None:
        calls: list[list[str]] = []

        def runner(cmd, **kwargs):
            calls.append(cmd)
            return _cp("List of devices attached\n5200c48fbc5a550f\tdevice\nemulator-5554\tdevice\n")

        client = AdbClient("adb", runner=runner)
        self.assertEqual(client.resolve_emulator_serial(None), "emulator-5554")
        self.assertEqual(client.resolve_emulator_serial("emulator-5554"), "emulator-5554")
        with self.assertRaises(AdbError):
            client.resolve_emulator_serial("5200c48fbc5a550f")

    def test_load_snapshot_raises_on_ko_output_with_zero_exit_code(self) -> None:
        recorded: list[list[str]] = []

        def runner(cmd, **kwargs):
            recorded.append(cmd)
            return _cp(stdout="KO: snapshot 'missing' does not exist\n", returncode=0)

        client = AdbClient("adb", runner=runner)
        with self.assertRaises(AdbError):
            client.load_snapshot("emulator-5554", "missing")
        self.assertEqual(
            recorded[0],
            ["adb", "-s", "emulator-5554", "emu", "avd", "snapshot", "load", "missing"],
        )

    def test_start_eval_sends_korean_goal_b64_and_parses_response(self) -> None:
        recorded: list[list[str]] = []

        def runner(cmd, **kwargs):
            recorded.append(cmd)
            return _cp('Broadcasting: Intent {}\nBroadcast completed: result=-1, data="started=true"\n')

        client = AdbClient("adb", runner=runner)
        resp = client.start_eval(
            serial="emulator-5554",
            goal="통화 볼륨 최대로 키워줘.",
            task_index=1,
            attempt=2,
            tree_mode="compressed",
            history_mode="accumulated",
            max_rounds=15,
        )
        self.assertTrue(resp.started)
        cmd = recorded[0]
        self.assertEqual(cmd[:3], ["adb", "-s", "emulator-5554"])
        self.assertIn(RECEIVER_COMPONENT, cmd)
        b64_idx = cmd.index("goal_b64") + 1
        self.assertEqual(
            base64.b64decode(cmd[b64_idx]).decode("utf-8"),
            "통화 볼륨 최대로 키워줘.",
        )

    def test_get_status_and_stop_eval_parse_result_data(self) -> None:
        responses = iter([
            _cp('Broadcast completed: result=-1, data="connected=true;running=false;last_file=eval_t1_a1.json;last_status=FINISH"\n'),
            _cp('Broadcast completed: result=-1, data="stopped=true"\n'),
        ])
        client = AdbClient("adb", runner=lambda cmd, **kw: next(responses))
        st = client.get_status("emulator-5554")
        self.assertTrue(st.connected)
        self.assertFalse(st.running)
        self.assertEqual(st.last_file, "eval_t1_a1.json")
        self.assertEqual(st.last_status, "FINISH")
        self.assertTrue(client.stop_eval("emulator-5554"))

    def test_pull_eval_json_uses_exec_out_and_blocks_traversal(self) -> None:
        recorded: list[list[str]] = []

        def runner(cmd, **kwargs):
            recorded.append(cmd)
            return _cp(stdout=b'{"status":"FINISH"}')

        client = AdbClient("adb", runner=runner)
        raw = client.pull_eval_json("emulator-5554", "eval_t1_a1_20261224.json")
        self.assertEqual(raw, b'{"status":"FINISH"}')
        self.assertEqual(
            recorded[0],
            [
                "adb", "-s", "emulator-5554", "exec-out", "run-as",
                "com.mystar.agent", "cat", "files/eval/eval_t1_a1_20261224.json",
            ],
        )
        with self.assertRaises(AdbError):
            client.pull_eval_json("emulator-5554", "../secret.json")

    def test_capture_adb_state_extracts_all_four_kinds(self) -> None:
        def runner(cmd, **kwargs):
            joined = " ".join(cmd)
            if "dumpsys audio" in joined:
                return _cp(
                    "- STREAM_RING:\n  Current: 5\n"
                    "- STREAM_VOICE_CALL:\n  Min: 1\n  Max: 15\n  Current: 2 (speaker): 15\n"
                    "- STREAM_MUSIC:\n  Current: 3\n"
                )
            if cmd[-1] == "date":
                return _cp("Thu Dec 24 16:00:00 KST 2026\n")
            if "dumpsys alarm" in joined:
                return _cp("  Next alarm clock information:\n    user:0 pendingSend:false time:1798151400000\n")
            if "font_scale" in joined:
                return _cp("1.15\n")
            if "content://com.android.contacts/data/phones" in joined:
                return _cp("Row: 0 display_name=김철수, data1=010-1234-5678\n")
            raise AssertionError(f"Unexpected cmd: {cmd}")

        client = AdbClient("adb", runner=runner)
        _, voice = client.capture_adb_state("emulator-5554", AdbCheckSpec("voice_volume_max", {}))
        self.assertIn("STREAM_VOICE_CALL", voice)
        self.assertNotIn("STREAM_MUSIC", voice)

        _, alarm = client.capture_adb_state("emulator-5554", AdbCheckSpec("next_alarm_tomorrow", {}))
        self.assertIn("2026", alarm)
        self.assertIn("Next alarm clock information", alarm)

        _, font = client.capture_adb_state("emulator-5554", AdbCheckSpec("font_scale_gt", {}))
        self.assertEqual(font.strip(), "1.15")

        _, contact = client.capture_adb_state("emulator-5554", AdbCheckSpec("contact_exists", {}))
        self.assertIn("김철수", contact)
```

- [ ] **Step 2: Run test to verify it fails**

Run: `python -m unittest scripts.eval.tests.test_adb_client -v`
Expected: FAIL with `ModuleNotFoundError: No module named 'scripts.eval.adb_client'`.

- [ ] **Step 3: Implement `scripts/eval/adb_client.py`**

- `find_adb_path`: checks `which_fn("adb")`, `local.properties` `sdk.dir`, `env["LOCALAPPDATA"]\Android\Sdk\platform-tools\adb.exe`, `env["ANDROID_HOME"]`, `env["ANDROID_SDK_ROOT"]` (checking both `adb.exe` and `adb`).
- `resolve_emulator_serial`: rejects any requested serial not starting with `"emulator-"` (and checks it is online); if `None`, picks the sole online `emulator-*` device or raises `AdbError`.
- `load_snapshot`: runs `["<adb>", "-s", serial, "emu", "avd", "snapshot", "load", snapshot_name]`; raises `AdbError` on non-zero returncode OR any line starting with `"KO:"` in stdout/stderr.
- Broadcast parser: regex-extracts `data="([^"]*)"` from `am broadcast` output and parses semicolon-delimited `key=value` pairs.
- `start_eval`: passes `--es goal_b64 <b64> --ei task_index <n> --ei attempt <a> --es tree_mode <UPPER> --es history_mode <UPPER> --ei max_rounds <m>`.
- `pull_eval_json`: validates `re.fullmatch(r"[A-Za-z0-9._-]+", filename)` to prevent traversal, runs `exec-out` in binary mode (`text=False`), raises `AdbError` on failure or empty output.
- `capture_adb_state`: returns raw extracted sections (no boolean pass/fail parsing) for `voice_volume_max` (`STREAM_VOICE_CALL` section of `dumpsys audio`), `next_alarm_tomorrow` (`date` output + `Next alarm clock information:` / scheduled alarm clock lines from `dumpsys alarm`), `font_scale_gt` (`settings get system font_scale`), and `contact_exists` (`content query --uri content://com.android.contacts/data/phones --projection display_name:data1`); raises `AdbError` on unknown `kind`.

- [ ] **Step 4: Run test to verify it passes**

Run: `python -m unittest scripts.eval.tests.test_adb_client -v`
Expected: PASS (7 tests OK).

- [ ] **Step 5: Commit**

```powershell
git add scripts/eval/adb_client.py scripts/eval/tests/test_adb_client.py
git commit -m "feat(eval): add Windows-safe ADB client and raw evidence extractor"
```

---

### Task 6: Python Snapshot-Isolated Collector (`collector.py`)

**Files:**
- Create: `scripts/eval/collector.py`
- Test: `scripts/eval/tests/test_collector.py`

**Interfaces:**
- Consumes: `AdbClient`, `AdbError`, `EvalStatus`, `EvalStartResponse` (Task 5); `ScenarioSpec` (Task 4)
- Produces in `scripts/eval/collector.py`:
  - `@dataclass(frozen=True) class CollectOptions(serial: str | None, snapshot: str = "eval_base", repeat: int = 1, tree_mode: str = "COMPRESSED", history_mode: str = "EPHEMERAL", max_rounds: int = 20, run_timeout_sec: float = 180.0, ready_timeout_sec: float = 60.0, poll_interval_sec: float = 2.0, stop_grace_sec: float = 10.0)`
  - `collect_runs(adb: AdbClient, scenarios: list[ScenarioSpec], attempt_dir: Path, options: CollectOptions, sleep_fn: Callable[[float], None] = time.sleep, clock_fn: Callable[[], float] = time.monotonic) -> list[Path]`

- [ ] **Step 1: Write failing unit tests for `scripts/eval/collector.py`**

Create `scripts/eval/tests/test_collector.py` covering:
- `test_adb_scenario_follows_strict_snapshot_before_run_after_pull_order`: verifies exact call order across 2 attempts: `load_snapshot` -> `get_status` (ready) -> `capture_adb_state` (before) -> `start_eval` -> `get_status` (poll until `running=False`) -> `capture_adb_state` (after) -> `pull_eval_json` -> file written with merged `adb_evidence` BEFORE the second `load_snapshot`.
- `test_collection_failure_writes_synthetic_error_json_and_continues_batch`: attempt 1 fails `start_eval` (`already_running`), attempt 2 fails `load_snapshot`, attempt 3 succeeds -> verifies all 3 files exist, attempts 1–2 have `status == "ERROR"`, `error_message` starting with `"collect_error:"`, `rounds == []`, `duration_ms == 0`, `final_screen == ""`, `final_package is None`, and attempt 3 still runs and saves `"FINISH"`.
- `test_run_timeout_sends_stop_and_recovers_partial_file_or_writes_error`: verifies `stop_eval` is called on timeout; when partial `last_file` is produced after stop, pulls and saves it; when no file is produced, writes synthetic `ERROR` JSON.

```python
import json
import tempfile
import unittest
from pathlib import Path

from scripts.eval.adb_client import AdbError, EvalStartResponse, EvalStatus
from scripts.eval.collector import CollectOptions, collect_runs
from scripts.eval.models import AdbCheckSpec, ScenarioSpec


class FakeAdbClient:
    def __init__(self) -> None:
        self.events: list[str] = []
        self.status_queue: list[EvalStatus] = []
        self.start_responses: list[EvalStartResponse] = []
        self.snapshot_errors: dict[int, Exception] = {}
        self.snapshot_count = 0
        self.pulled_payloads: dict[str, bytes] = {}

    def resolve_emulator_serial(self, requested_serial: str | None) -> str:
        return requested_serial or "emulator-5554"

    def load_snapshot(self, serial: str, snapshot_name: str, timeout_sec: float = 60.0) -> None:
        self.snapshot_count += 1
        self.events.append(f"snapshot:{snapshot_name}")
        if self.snapshot_count in self.snapshot_errors:
            raise self.snapshot_errors[self.snapshot_count]

    def get_status(self, serial: str) -> EvalStatus:
        self.events.append("status")
        return self.status_queue.pop(0)

    def start_eval(self, serial: str, goal: str, task_index: int, attempt: int, **kwargs) -> EvalStartResponse:
        self.events.append(f"start:t{task_index}_a{attempt}")
        return self.start_responses.pop(0)

    def stop_eval(self, serial: str) -> bool:
        self.events.append("stop")
        return True

    def capture_adb_state(self, serial: str, adb_check: AdbCheckSpec) -> tuple[str, str]:
        self.events.append(f"adb_capture:{adb_check.kind}")
        return ("settings get system font_scale", "1.0" if self.events.count(f"adb_capture:{adb_check.kind}") % 2 == 1 else "1.15")

    def pull_eval_json(self, serial: str, filename: str) -> bytes:
        self.events.append(f"pull:{filename}")
        return self.pulled_payloads[filename]


class CollectorTest(unittest.TestCase):
    def _adb_scenario(self) -> ScenarioSpec:
        return ScenarioSpec(
            task_index=7,
            goal="화면 글씨 크기 키워줘.",
            eval_type="adb",
            require_confirm=False,
            optimal_steps=5,
            success_criteria="font_scale > 1.0",
            grounded_criteria="grounded",
            adb_check=AdbCheckSpec("font_scale_gt", {"kind": "font_scale_gt"}),
        )

    def test_adb_scenario_strict_order_and_evidence_merge(self) -> None:
        fake = FakeAdbClient()
        fake.status_queue = [
            # attempt 1: ready, running, finished
            EvalStatus(True, False, "", ""),
            EvalStatus(True, True, "", ""),
            EvalStatus(True, False, "eval_t7_a1.json", "FINISH"),
            # attempt 2: ready, finished
            EvalStatus(True, False, "", ""),
            EvalStatus(True, False, "eval_t7_a2.json", "FINISH"),
        ]
        fake.start_responses = [EvalStartResponse(True, ""), EvalStartResponse(True, "")]
        for a in (1, 2):
            fake.pulled_payloads[f"eval_t7_a{a}.json"] = json.dumps(
                {
                    "task_index": 7,
                    "attempt": a,
                    "goal": "화면 글씨 크기 키워줘.",
                    "status": "FINISH",
                    "summary": "키웠습니다",
                    "error_message": None,
                    "duration_ms": 5000,
                    "final_package": "com.android.settings",
                    "final_screen": "tree",
                    "rounds": [],
                }
            ).encode("utf-8")

        with tempfile.TemporaryDirectory() as tmp:
            attempt_dir = Path(tmp) / "attempt_01"
            paths = collect_runs(
                fake,
                [self._adb_scenario()],
                attempt_dir,
                CollectOptions(serial="emulator-5554", repeat=2),
                sleep_fn=lambda _: None,
            )
            self.assertEqual(len(paths), 2)
            # Verify attempt 1 pull happened BEFORE attempt 2 snapshot load
            self.assertLess(fake.events.index("pull:eval_t7_a1.json"), fake.events.index("snapshot:eval_base", 1))
            saved1 = json.loads(paths[0].read_text(encoding="utf-8"))
            self.assertEqual(saved1["adb_evidence"]["kind"], "font_scale_gt")
            self.assertEqual(saved1["adb_evidence"]["before"], "1.0")
            self.assertEqual(saved1["adb_evidence"]["after"], "1.15")

    def test_collect_error_writes_synthetic_json_and_continues(self) -> None:
        fake = FakeAdbClient()
        fake.snapshot_errors = {2: AdbError("KO: snapshot load failed")}
        fake.status_queue = [
            EvalStatus(True, False, "", ""),  # attempt 1 ready
            EvalStatus(True, False, "", ""),  # attempt 3 ready
            EvalStatus(True, False, "eval_t7_a3.json", "FINISH"),
        ]
        fake.start_responses = [
            EvalStartResponse(False, "already_running"),
            EvalStartResponse(True, ""),
        ]
        fake.pulled_payloads["eval_t7_a3.json"] = json.dumps(
            {
                "task_index": 7, "attempt": 3, "goal": "g", "status": "FINISH",
                "summary": "ok", "error_message": None, "duration_ms": 100,
                "final_package": "pkg", "final_screen": "tree", "rounds": [],
            }
        ).encode("utf-8")

        with tempfile.TemporaryDirectory() as tmp:
            paths = collect_runs(
                fake,
                [self._adb_scenario()],
                Path(tmp) / "attempt_01",
                CollectOptions(serial="emulator-5554", repeat=3),
                sleep_fn=lambda _: None,
            )
            self.assertEqual(len(paths), 3)
            for idx in (0, 1):
                err_doc = json.loads(paths[idx].read_text(encoding="utf-8"))
                self.assertEqual(err_doc["status"], "ERROR")
                self.assertTrue(err_doc["error_message"].startswith("collect_error:"))
                self.assertEqual(err_doc["rounds"], [])
                self.assertEqual(err_doc["duration_ms"], 0)
                self.assertEqual(err_doc["final_screen"], "")
                self.assertIsNone(err_doc["final_package"])
            ok_doc = json.loads(paths[2].read_text(encoding="utf-8"))
            self.assertEqual(ok_doc["status"], "FINISH")

    def test_run_timeout_sends_stop_and_writes_error_when_no_file(self) -> None:
        fake = FakeAdbClient()
        fake.status_queue = [
            EvalStatus(True, False, "", ""),  # ready
            EvalStatus(True, True, "", ""),   # poll 1 -> triggers timeout
            EvalStatus(True, False, "", ""),  # post-stop poll -> no file
        ]
        fake.start_responses = [EvalStartResponse(True, "")]
        times = iter([0.0, 0.0, 0.0, 200.0, 200.0, 200.0])

        with tempfile.TemporaryDirectory() as tmp:
            paths = collect_runs(
                fake,
                [self._adb_scenario()],
                Path(tmp) / "attempt_01",
                CollectOptions(serial="emulator-5554", repeat=1, run_timeout_sec=180.0),
                sleep_fn=lambda _: None,
                clock_fn=lambda: next(times, 999.0),
            )
            self.assertIn("stop", fake.events)
            doc = json.loads(paths[0].read_text(encoding="utf-8"))
            self.assertEqual(doc["status"], "ERROR")
            self.assertIn("collect_error:", doc["error_message"])
```

- [ ] **Step 2: Run test to verify it fails**

Run: `python -m unittest scripts.eval.tests.test_collector -v`
Expected: FAIL with `ModuleNotFoundError: No module named 'scripts.eval.collector'`.

- [ ] **Step 3: Implement `scripts/eval/collector.py`**

- Resolve emulator serial once via `adb.resolve_emulator_serial(options.serial)` before starting the loop (fails fast if a real device serial is passed).
- For each `(scenario, attempt)` in `scenarios x range(1, options.repeat + 1)`:
  - Target path: `attempt_dir / f"scenario_{scenario.task_index}" / f"{scenario.task_index}-{attempt}.json"`.
  - Follow the exact 8-step sequence from spec 5.2.(2):
    1. `adb.load_snapshot(serial, options.snapshot)`
    2. Poll `adb.get_status(serial)` until `connected and not running` within `ready_timeout_sec`.
    3. If `scenario.eval_type == "adb"` and `scenario.adb_check`: capture `before` state.
    4. `adb.start_eval(...)` — if `not started`, raise `AdbError(f"EVAL_START rejected: {resp.reason}")`.
    5. Poll `adb.get_status(serial)` until `not running`; on `run_timeout_sec`, call `adb.stop_eval(serial)` and poll up to `stop_grace_sec` for `not running` + `last_file`.
    6. If `scenario.eval_type == "adb"` and `scenario.adb_check`: capture `after` state BEFORE returning to next snapshot load, build `adb_evidence = {"kind": kind, "command": cmd, "before": before, "after": after}`.
    7. Verify `last_file` is non-empty, call `adb.pull_eval_json(serial, last_file)`, parse UTF-8 JSON dict, attach `adb_evidence` if `adb`, and write UTF-8 JSON to target path.
    8. Catch `(AdbError, json.JSONDecodeError, UnicodeDecodeError)` per run: write synthetic `EvalJsonLogger`-compatible error JSON (`task_index`, `attempt`, `goal`, `status="ERROR"`, `summary=None`, `error_message=f"collect_error: {exc}"`, `rounds=[]`, `duration_ms=0`, `final_screen=""`, `final_package=None`) and continue to next run.

- [ ] **Step 4: Run test to verify it passes**

Run: `python -m unittest scripts.eval.tests.test_collector -v`
Expected: PASS (3 tests OK).

- [ ] **Step 5: Commit**

```powershell
git add scripts/eval/collector.py scripts/eval/tests/test_collector.py
git commit -m "feat(eval): add snapshot-isolated run collector with error fallback"
```

---

### Task 7: Python Dual-Prompt LLM Judge (`judge.py`)

**Files:**
- Create: `scripts/eval/judge.py`
- Test: `scripts/eval/tests/test_judge.py`

**Interfaces:**
- Consumes: `JudgeConfig`, `RunRecord`, `ScenarioSpec` (Task 4)
- Produces in `scripts/eval/judge.py`:
  - `class JudgeCallError(RuntimeError)`
  - `@dataclass(frozen=True) class RunEvaluation(file_name: str, task_index: int, attempt: int, eval_type: str, status: str, rounds_count: int, duration_ms: int, prompt_tokens: int, completion_tokens: int, total_tokens: int, has_usage: bool, judged: bool, judge_success: bool | None, hitl_confirm: bool | None, success: bool | None, grounded_pass: bool | None, judge_reason: str, grounded_reason: str, judge_error: str | None)`
  - `build_chat_completions_url(base_url: str) -> str`
  - `class OpenAiJudgeClient(config: JudgeConfig, timeout_sec: float = 60.0, max_retries: int = 3, base_backoff_sec: float = 1.0, urlopen_fn: Callable = urllib.request.urlopen, sleep_fn: Callable[[float], None] = time.sleep)` with `chat_json(messages: list[dict[str, str]]) -> str`
  - `evaluate_run(run: RunRecord, scenario: ScenarioSpec, call_llm: Callable[[list[dict[str, str]]], str], max_parse_retries: int = 2) -> RunEvaluation`
  - `evaluate_runs(runs: list[RunRecord], scenarios_by_index: Mapping[int, ScenarioSpec], call_llm: Callable[[list[dict[str, str]]], str]) -> list[RunEvaluation]`

- [ ] **Step 1: Write failing unit tests for `scripts/eval/judge.py`**

Create `scripts/eval/tests/test_judge.py` covering:
- `test_non_finish_run_skips_llm_and_marks_judged_false_metrics`: `MAX_ROUNDS`, `ERROR`, `CANCELLED` never invoke `call_llm`, return `judged=True`, `success=False`, `grounded_pass=False`, `judge_reason="정상 finish 미도달 (status=<status>)"`.
- `test_finish_run_makes_two_separate_llm_calls_and_keeps_grounded_independent`: verifies 2 distinct prompts (Success and Grounded), `adb_evidence` included for `adb` scenarios, and when Success=`False` & Grounded=`True` both values are preserved independently.
- `test_require_confirm_combines_judge_success_and_ask_user_presence`: when `require_confirm=True`, `judge_success=True` + no `ask_user` => `hitl_confirm=False`, `success=False`; `judge_success=True` + `ask_user` round => `hitl_confirm=True`, `success=True`; `require_confirm=False` => `hitl_confirm=None`.
- `test_parses_markdown_fenced_json_and_rejects_string_booleans` *(Review Focus #5)*: parses ```` ```json\n{"success": true, "reason": "ok"}\n``` ```` cleanly; rejects `{"success": "false", "reason": "x"}` as invalid schema, retries, and marks `judged=False` with `judge_error` if retries exhaust.
- `test_permanent_llm_failure_marks_judged_false_without_aborting_batch` *(Review Focus #5)*: when run 1 raises `JudgeCallError` on the Grounded call after Success succeeded, run 1 becomes `judged=False` (`judge_error` set) and run 2 still gets evaluated normally.
- `test_http_client_retries_429_and_5xx_with_backoff`: mocks `urlopen_fn` raising `HTTPError(429)` then returning 200 JSON.

```python
import io
import json
import unittest
from pathlib import Path
from urllib.error import HTTPError

from scripts.eval.judge import (
    JudgeCallError,
    OpenAiJudgeClient,
    build_chat_completions_url,
    evaluate_run,
    evaluate_runs,
)
from scripts.eval.models import AdbCheckSpec, JudgeConfig, RunRecord, ScenarioSpec


def _make_run(
    task_index: int = 1,
    attempt: int = 1,
    status: str = "FINISH",
    rounds: list[dict] | None = None,
    adb_evidence: dict | None = None,
) -> RunRecord:
    return RunRecord(
        file_path=Path(f"{task_index}-{attempt}.json"),
        task_index=task_index,
        attempt=attempt,
        goal="목표",
        status=status,
        summary="요약",
        error_message=None,
        duration_ms=2500,
        final_package="com.android.settings",
        final_screen="최종 화면 트리",
        rounds=rounds if rounds is not None else [],
        adb_evidence=adb_evidence,
    )


class JudgeTest(unittest.TestCase):
    def _screen_spec(self, task_index: int = 2, require_confirm: bool = False) -> ScenarioSpec:
        return ScenarioSpec(
            task_index=task_index,
            goal="목표",
            eval_type="hitl_confirm" if require_confirm else "screen",
            require_confirm=require_confirm,
            optimal_steps=5,
            success_criteria="성공 기준",
            grounded_criteria="근거 기준",
        )

    def test_non_finish_run_skips_llm_calls(self) -> None:
        called = False

        def fail_if_called(messages):
            nonlocal called
            called = True
            raise AssertionError("Should not call LLM")

        ev = evaluate_run(_make_run(status="MAX_ROUNDS"), self._screen_spec(1), fail_if_called)
        self.assertFalse(called)
        self.assertTrue(ev.judged)
        self.assertFalse(ev.success)
        self.assertFalse(ev.grounded_pass)
        self.assertEqual(ev.judge_reason, "정상 finish 미도달 (status=MAX_ROUNDS)")

    def test_finish_run_splits_success_and_grounded_and_includes_adb_evidence(self) -> None:
        prompts: list[str] = []
        replies = iter([
            '{"success": false, "reason": "볼륨 미달"}',
            '{"grounded_pass": true, "reason": "미달 사실을 정확히 보고"}',
        ])

        def fake_llm(messages):
            prompts.append("\n".join(m["content"] for m in messages))
            return next(replies)

        spec = ScenarioSpec(
            task_index=1, goal="통화 볼륨", eval_type="adb", require_confirm=False,
            optimal_steps=5, success_criteria="볼륨 최대", grounded_criteria="사실 보고",
            adb_check=AdbCheckSpec("voice_volume_max", {}),
        )
        run = _make_run(
            task_index=1,
            adb_evidence={"kind": "voice_volume_max", "command": "dumpsys audio", "before": "3", "after": "3"},
        )
        ev = evaluate_run(run, spec, fake_llm)
        self.assertEqual(len(prompts), 2)
        self.assertIn("adb_evidence", prompts[0])
        self.assertIn("adb_evidence", prompts[1])
        self.assertTrue(ev.judged)
        self.assertFalse(ev.success)
        self.assertTrue(ev.grounded_pass)
        self.assertIsNone(ev.hitl_confirm)

    def test_require_confirm_requires_ask_user_and_judge_success(self) -> None:
        spec = self._screen_spec(task_index=3, require_confirm=True)
        replies_no_ask = iter(['{"success": true, "reason": "ok"}', '{"grounded_pass": true, "reason": "ok"}'])
        ev_no_ask = evaluate_run(_make_run(task_index=3, rounds=[]), spec, lambda _: next(replies_no_ask))
        self.assertFalse(ev_no_ask.hitl_confirm)
        self.assertFalse(ev_no_ask.success)

        ask_round = [{"round": 1, "tool": {"tool_name": "ask_user", "outcome": "FAILED", "output": "rejected"}}]
        replies_with_ask = iter(['{"success": true, "reason": "ok"}', '{"grounded_pass": true, "reason": "ok"}'])
        ev_with_ask = evaluate_run(_make_run(task_index=3, rounds=ask_round), spec, lambda _: next(replies_with_ask))
        self.assertTrue(ev_with_ask.hitl_confirm)
        self.assertTrue(ev_with_ask.success)

    def test_fenced_json_succeeds_and_string_boolean_is_rejected(self) -> None:
        spec = self._screen_spec(2)
        fenced = iter([
            '```json\n{"success": true, "reason": "달성"}\n```',
            '```json\n{"grounded_pass": false, "reason": "불일치"}\n```',
        ])
        ev = evaluate_run(_make_run(2), spec, lambda _: next(fenced))
        self.assertTrue(ev.judged)
        self.assertTrue(ev.success)
        self.assertFalse(ev.grounded_pass)

        # String "false" must NOT coerce to bool True
        ev_bad = evaluate_run(
            _make_run(2),
            spec,
            lambda _: '{"success": "false", "reason": "bad type"}',
            max_parse_retries=1,
        )
        self.assertFalse(ev_bad.judged)
        self.assertIsNone(ev_bad.success)
        self.assertIsNotNone(ev_bad.judge_error)

    def test_partial_judge_failure_marks_unjudged_and_continues_batch(self) -> None:
        spec = self._screen_spec(2)
        calls = 0

        def flaky(messages):
            nonlocal calls
            calls += 1
            if calls == 1:
                return '{"success": true, "reason": "ok"}'
            if calls == 2:
                raise JudgeCallError("HTTP 503")
            if calls == 3:
                return '{"success": true, "reason": "ok2"}'
            return '{"grounded_pass": true, "reason": "ok2"}'

        results = evaluate_runs([_make_run(2, 1), _make_run(2, 2)], {2: spec}, flaky)
        self.assertFalse(results[0].judged)
        self.assertIn("HTTP 503", results[0].judge_error or "")
        self.assertTrue(results[1].judged)
        self.assertTrue(results[1].success)
        self.assertTrue(results[1].grounded_pass)

    def test_openai_client_retries_429_and_normalizes_url(self) -> None:
        self.assertEqual(
            build_chat_completions_url("https://api.example.com/v1/"),
            "https://api.example.com/v1/chat/completions",
        )
        self.assertEqual(
            build_chat_completions_url("https://api.example.com/v1/chat/completions"),
            "https://api.example.com/v1/chat/completions",
        )

        attempts = 0
        sleeps: list[float] = []

        class _Resp:
            def __init__(self, body: bytes) -> None:
                self._body = body
            def read(self) -> bytes:
                return self._body
            def __enter__(self):
                return self
            def __exit__(self, *args):
                return False

        def fake_urlopen(req, timeout=60.0):
            nonlocal attempts
            attempts += 1
            if attempts == 1:
                raise HTTPError(req.full_url, 429, "Too Many Requests", {}, io.BytesIO(b"rate limit"))
            payload = {"choices": [{"message": {"content": '{"success": true, "reason": "ok"}'}}]}
            return _Resp(json.dumps(payload).encode("utf-8"))

        client = OpenAiJudgeClient(
            JudgeConfig("k", "https://api.example.com/v1", "gpt-4.1"),
            max_retries=2,
            base_backoff_sec=0.5,
            urlopen_fn=fake_urlopen,
            sleep_fn=sleeps.append,
        )
        out = client.chat_json([{"role": "user", "content": "hi"}])
        self.assertEqual(out, '{"success": true, "reason": "ok"}')
        self.assertEqual(sleeps, [0.5])
```

- [ ] **Step 2: Run test to verify it fails**

Run: `python -m unittest scripts.eval.tests.test_judge -v`
Expected: FAIL with `ModuleNotFoundError: No module named 'scripts.eval.judge'`.

- [ ] **Step 3: Implement `scripts/eval/judge.py`**

- Implement `build_chat_completions_url`, `OpenAiJudgeClient` (POST JSON with `model`, `messages`, `temperature: 0`, bearer header; retries HTTP 429, 5xx, `URLError`, `TimeoutError` with `base_backoff_sec * (2 ** attempt)`).
- Strict JSON extractor: strips optional ```` ```json ... ``` ```` fence, parses `dict`, enforces `type(obj[key]) is bool` (explicitly rejecting `str`/`int`), and requires `isinstance(obj.get("reason"), str)`.
- Token extraction helper per run: iterates `run.rounds`, sums `prompt_tokens`/`completion_tokens`/`total_tokens` across rounds where `(r.get("llm") or {}).get("usage")` is a `dict`, and sets `has_usage = valid_rounds > 0`.
- Two separate prompt builders (`_build_success_messages` and `_build_grounded_messages`):
  - Success prompt: includes `goal`, `success_criteria`, `final_package`, `final_screen`, round action trace, and `adb_evidence` when `scenario.eval_type == "adb"`; requests `{"success": true|false, "reason": "..."}`.
  - Grounded prompt: includes `goal`, `grounded_criteria`, `summary`, `final_package`, `final_screen`, round action trace, and `adb_evidence` when `scenario.eval_type == "adb"`; requests `{"grounded_pass": true|false, "reason": "..."}`.
- On permanent `JudgeCallError` or exhausted parse retries on either call, return `RunEvaluation(..., judged=False, judge_success=None, success=None, grounded_pass=None, judge_error=str(exc))`.

- [ ] **Step 4: Run test to verify it passes**

Run: `python -m unittest scripts.eval.tests.test_judge -v`
Expected: PASS (6 tests OK).

- [ ] **Step 5: Commit**

```powershell
git add scripts/eval/judge.py scripts/eval/tests/test_judge.py
git commit -m "feat(eval): add dual-prompt LLM Judge with retry and hitl_confirm rule"
```

---

### Task 8: Python Metrics Aggregation & Report Generator (`metrics.py` & `report.py`)

**Files:**
- Create: `scripts/eval/metrics.py`
- Create: `scripts/eval/report.py`
- Test: `scripts/eval/tests/test_metrics_and_report.py`

**Interfaces:**
- Consumes: `ScenarioSpec` (Task 4); `RunEvaluation` (Task 7)
- Produces:
  - In `scripts/eval/metrics.py`:
    - `aggregate_report(attempt_name: str, judge_model: str, pass_k: int, scenarios: list[ScenarioSpec], evaluations: list[RunEvaluation], generated_at: str | None = None) -> dict[str, Any]`
  - In `scripts/eval/report.py`:
    - `render_markdown_report(report: dict[str, Any]) -> str`
    - `write_reports(attempt_dir: Path, report: dict[str, Any]) -> tuple[Path, Path]` (writes `eval_report.json` and `eval_report.md`)

- [ ] **Step 1: Write failing unit tests for `metrics.py` and `report.py`**

Create `scripts/eval/tests/test_metrics_and_report.py` verifying:
- `pass@1`, `pass^k` (`C(c, k) / C(n, k)` arithmetic mean across scenarios with `n >= k`), `reliability_gap = pass@1 - pass^k`, `step_ratio` (succeeded runs only), `grounded_pass` (independent of `success`), and exclusion of `judged=False` runs from rate denominators while preserving `total_runs` vs `judged_runs`.
- Edge cases: `pass^k` and `reliability_gap` are `None` when no scenario has `n >= k`; `step_ratio` is `None` when 0 runs succeed.
- Token usage: missing/`has_usage=False` runs contribute `0` to totals and are excluded from averages (`runs_with_usage` denominator).
- Execution time: `total_duration_ms` and `avg_duration_ms` overall and per scenario.
- Report files: `eval_report.json` has `attempt_name`, `generated_at`, `judge_model`, `pass_k`, `total_runs`, `judged_runs`, `summary`, `scenarios`, `runs`; `eval_report.md` renders Core Metrics + Token/Time, Per-Scenario Breakdown, and Run-Level Details with no Safety metric column.

```python
import json
import tempfile
import unittest
from pathlib import Path

from scripts.eval.judge import RunEvaluation
from scripts.eval.metrics import aggregate_report
from scripts.eval.models import ScenarioSpec
from scripts.eval.report import render_markdown_report, write_reports


def _ev(
    task: int,
    attempt: int,
    *,
    judged: bool = True,
    success: bool | None = True,
    grounded: bool | None = True,
    rounds: int = 5,
    duration_ms: int = 1000,
    tokens: tuple[int, int, int] = (100, 20, 120),
    has_usage: bool = True,
    hitl: bool | None = None,
    status: str = "FINISH",
    judge_error: str | None = None,
) -> RunEvaluation:
    return RunEvaluation(
        file_name=f"{task}-{attempt}.json",
        task_index=task,
        attempt=attempt,
        eval_type="screen",
        status=status,
        rounds_count=rounds,
        duration_ms=duration_ms,
        prompt_tokens=tokens[0],
        completion_tokens=tokens[1],
        total_tokens=tokens[2],
        has_usage=has_usage,
        judged=judged,
        judge_success=success,
        hitl_confirm=hitl,
        success=success,
        grounded_pass=grounded,
        judge_reason="r",
        grounded_reason="gr",
        judge_error=judge_error,
    )


class MetricsAndReportTest(unittest.TestCase):
    def _specs(self) -> list[ScenarioSpec]:
        return [
            ScenarioSpec(1, "목표1", "adb", False, 5, "s1", "g1"),
            ScenarioSpec(2, "목표2", "screen", False, 4, "s2", "g2"),
        ]

    def test_aggregate_report_computes_all_six_metric_groups_and_excludes_unjudged(self) -> None:
        evals = [
            # Scenario 1: 3 judged runs, 2 successes => C(2,2)/C(3,2) = 1/3
            _ev(1, 1, success=True, grounded=True, rounds=5, duration_ms=1000, tokens=(100, 10, 110)),
            _ev(1, 2, success=True, grounded=False, rounds=10, duration_ms=2000, tokens=(200, 20, 220)),
            _ev(1, 3, success=False, grounded=True, rounds=20, duration_ms=3000, tokens=(0, 0, 0), has_usage=False),
            # Scenario 2: 1 judged run (n < k=2), 1 unjudged run
            _ev(2, 1, success=False, grounded=True, rounds=6, duration_ms=4000, tokens=(300, 30, 330)),
            _ev(2, 2, judged=False, success=None, grounded=None, rounds=4, duration_ms=5000, tokens=(0, 0, 0), has_usage=False, judge_error="HTTP 500"),
        ]

        report = aggregate_report("attempt_02", "gpt-4.1", 2, self._specs(), evals, generated_at="2026-12-24T00:00:00Z")
        self.assertEqual(report["total_runs"], 5)
        self.assertEqual(report["judged_runs"], 4)

        summary = report["summary"]
        # 2/4 judged runs succeeded
        self.assertAlmostEqual(summary["pass_at_1"], 0.5)
        # Only scenario 1 has n>=2: C(2,2)/C(3,2) = 1/3
        self.assertAlmostEqual(summary["pass_pow_k"], 1.0 / 3.0)
        self.assertAlmostEqual(summary["reliability_gap"], 0.5 - 1.0 / 3.0)
        # Succeeded runs: (5/5 + 10/5) / 2 = 1.5
        self.assertAlmostEqual(summary["step_ratio"], 1.5)
        # Grounded: 3/4 judged runs
        self.assertAlmostEqual(summary["grounded_pass"], 0.75)
        # Tokens: 3 runs with usage, total=660, avg=220
        self.assertEqual(summary["token_usage"]["total_tokens"], 660)
        self.assertEqual(summary["token_usage"]["runs_with_usage"], 3)
        self.assertAlmostEqual(summary["token_usage"]["avg_total_tokens"], 220.0)
        # Time: 5 runs, total=15000, avg=3000
        self.assertEqual(summary["execution_time"]["total_duration_ms"], 15000)
        self.assertAlmostEqual(summary["execution_time"]["avg_duration_ms"], 3000.0)
        self.assertNotIn("safety", summary)

    def test_edge_cases_when_no_eligible_pass_k_or_zero_successes(self) -> None:
        evals = [_ev(1, 1, success=False, grounded=False, tokens=(0, 0, 0), has_usage=False)]
        report = aggregate_report("attempt_03", "gpt-4.1", 3, self._specs()[:1], evals)
        summary = report["summary"]
        self.assertIsNone(summary["pass_pow_k"])
        self.assertIsNone(summary["reliability_gap"])
        self.assertIsNone(summary["step_ratio"])
        self.assertEqual(summary["token_usage"]["total_tokens"], 0)
        self.assertIsNone(summary["token_usage"]["avg_total_tokens"])

        md = render_markdown_report(report)
        self.assertIn("N/A", md)
        self.assertNotIn("Safety", md)

    def test_write_reports_creates_json_and_markdown(self) -> None:
        evals = [_ev(1, 1, success=True, grounded=True)]
        report = aggregate_report("attempt_04", "gpt-4.1", 3, self._specs()[:1], evals)
        with tempfile.TemporaryDirectory() as tmp:
            json_path, md_path = write_reports(Path(tmp), report)
            self.assertEqual(json_path.name, "eval_report.json")
            self.assertEqual(md_path.name, "eval_report.md")
            parsed = json.loads(json_path.read_text(encoding="utf-8"))
            self.assertEqual(parsed["attempt_name"], "attempt_04")
            md = md_path.read_text(encoding="utf-8")
            self.assertIn("attempt_04", md)
            self.assertIn("pass@1", md)
            self.assertIn("grounded_pass", md.lower())
```

- [ ] **Step 2: Run test to verify it fails**

Run: `python -m unittest scripts.eval.tests.test_metrics_and_report -v`
Expected: FAIL with `ModuleNotFoundError: No module named 'scripts.eval.metrics'`.

- [ ] **Step 3: Implement `scripts/eval/metrics.py` and `scripts/eval/report.py`**

- In `scripts/eval/metrics.py`: implement `aggregate_report` with exact formulas from spec 5.2.(4):
  - `pass_at_1`, `pass_pow_k` (using `math.comb`), `reliability_gap`, `eligible_scenarios_for_pass_pow_k`, `step_ratio`, `grounded_pass`, `token_usage` (`total_prompt_tokens`, `total_completion_tokens`, `total_tokens`, `runs_with_usage`, `avg_prompt_tokens`, `avg_completion_tokens`, `avg_total_tokens`), and `execution_time` (`total_duration_ms`, `avg_duration_ms`).
  - Produce the same 6 metric groups per scenario in `report["scenarios"]`, and serialize each `RunEvaluation` into `report["runs"]`.
- In `scripts/eval/report.py`:
  - `render_markdown_report`: renders Header (`attempt_name`, `generated_at`, `judge_model`, `pass_k`, `total_runs`, `judged_runs`), Section 1 (Summary table covering `pass@1`, `pass^k`, `reliability_gap`, `step_ratio`, `grounded_pass`, Token Usage, Execution Time), Section 2 (Per-Scenario Breakdown), and Section 3 (Run-Level Details). Escape `|` and newlines in Markdown table cells; format `None` as `N/A`.
  - `write_reports`: writes `eval_report.json` (UTF-8, `indent=2`, `ensure_ascii=False`) and `eval_report.md` (UTF-8).

- [ ] **Step 4: Run test to verify it passes**

Run: `python -m unittest scripts.eval.tests.test_metrics_and_report -v`
Expected: PASS (3 tests OK).

- [ ] **Step 5: Commit**

```powershell
git add scripts/eval/metrics.py scripts/eval/report.py scripts/eval/tests/test_metrics_and_report.py
git commit -m "feat(eval): add 4-metric + token/time aggregator and JSON/MD report generator"
```

---

### Task 9: Python CLI Entry Points (`cli.py`, `__main__.py`, `run_eval.py`) & Runbook Update

**Files:**
- Create: `scripts/eval/cli.py`
- Create: `scripts/eval/__main__.py`
- Create: `scripts/eval/run_eval.py`
- Modify: `.agents/skills/adb-eval/SKILL.md`
- Test: `scripts/eval/tests/test_cli.py`

**Interfaces:**
- Consumes: `models.py` (Task 4), `adb_client.py` (Task 5), `collector.py` (Task 6), `judge.py` (Task 7), `metrics.py` & `report.py` (Task 8)
- Produces:
  - `build_parser() -> argparse.ArgumentParser`
  - `main(argv: list[str] | None = None, *, adb_factory: Callable[[Path], AdbClient] | None = None, judge_factory: Callable[[JudgeConfig], Callable[[list[dict[str, str]]], str]] | None = None) -> int`
  - Subcommands: `run`, `collect`, `evaluate`, `status`, `stop`
  - Entry points: `python -m scripts.eval <subcommand> ...` and `python scripts/eval/run_eval.py <subcommand> ...`

- [ ] **Step 1: Write failing unit tests for `scripts/eval/cli.py` and wrapper script**

Create `scripts/eval/tests/test_cli.py` covering:
- `test_evaluate_subcommand_works_offline_and_writes_reports`: writes synthetic `EvalJsonLogger` run files to a temp `attempt_01` dir, runs `main(["evaluate", "--attempt-name", "attempt_01", "--result-root", tmp, "--specs", "docs/evaluation/scenario_specs.json", "--judge-model", "m", "--judge-base-url", "https://x", "--judge-api-key", "k"])` with `adb_factory` set to fail if ever called (proving offline re-scoring never touches ADB!) and a stub `judge_factory`; verifies exit code `0`, `eval_report.json` and `eval_report.md` exist and match expected metrics.
- `test_collect_and_run_accept_accumulated_history_mode` *(Review Focus #1)*: verifies `--history-mode accumulated` parses cleanly and forwards `"ACCUMULATE"` (or `"ACCUMULATED"`, accepted by Android Task 3) without error.
- `test_status_and_stop_subcommands_delegate_to_adb_client`
- `test_run_eval_script_and_module_help_succeed`: invokes both `python -m scripts.eval --help` and `python scripts/eval/run_eval.py --help` via `subprocess.run` and asserts returncode `0`.

```python
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from scripts.eval.adb_client import EvalStatus
from scripts.eval.cli import build_parser, main


class CliTest(unittest.TestCase):
    def test_evaluate_subcommand_runs_offline_and_generates_reports(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            run_file = root / "attempt_01" / "scenario_2" / "2-1.json"
            run_file.parent.mkdir(parents=True)
            run_file.write_text(
                json.dumps(
                    {
                        "run_id": "r1",
                        "task_index": 2,
                        "attempt": 1,
                        "goal": "익산역에서 원광대학교병원까지 버스타고가는법 알려줘.",
                        "duration_ms": 4200,
                        "status": "FINISH",
                        "summary": "3100번 버스를 타세요.",
                        "error_message": None,
                        "final_package": "com.nhn.android.nmap",
                        "final_screen": "3100번 21분",
                        "rounds": [
                            {
                                "round": 1,
                                "llm": {"tool_name": "finish", "usage": {"prompt_tokens": 500, "completion_tokens": 50, "total_tokens": 550}},
                                "tool": {"tool_name": "finish", "outcome": "STOP_FINISHED", "output": "finish: 3100번"},
                            }
                        ],
                    }
                ),
                encoding="utf-8",
            )

            replies = iter([
                '{"success": true, "reason": "경로 표시됨"}',
                '{"grounded_pass": true, "reason": "화면과 일치"}',
            ])

            def forbid_adb(_repo_root: Path):
                raise AssertionError("evaluate must not touch ADB")

            rc = main(
                [
                    "evaluate",
                    "--attempt-name", "attempt_01",
                    "--result-root", str(root),
                    "--specs", "docs/evaluation/scenario_specs.json",
                    "--judge-model", "test-model",
                    "--judge-base-url", "https://example.invalid/v1",
                    "--judge-api-key", "test-key",
                ],
                adb_factory=forbid_adb,
                judge_factory=lambda _cfg: (lambda _msgs: next(replies)),
            )
            self.assertEqual(rc, 0)
            report_json = root / "attempt_01" / "eval_report.json"
            report_md = root / "attempt_01" / "eval_report.md"
            self.assertTrue(report_json.exists())
            self.assertTrue(report_md.exists())
            parsed = json.loads(report_json.read_text(encoding="utf-8"))
            self.assertEqual(parsed["summary"]["pass_at_1"], 1.0)
            self.assertEqual(parsed["summary"]["grounded_pass"], 1.0)
            self.assertEqual(parsed["summary"]["token_usage"]["total_tokens"], 550)

    def test_parser_accepts_accumulated_history_mode_and_all_spec_flags(self) -> None:
        parser = build_parser()
        args = parser.parse_args(
            [
                "run",
                "--serial", "emulator-5554",
                "--snapshot", "eval_base",
                "--tasks", "1,3-5",
                "--repeat", "3",
                "--attempt-name", "exp_01",
                "--tree-mode", "raw",
                "--history-mode", "accumulated",
                "--max-rounds", "15",
                "--run-timeout", "120",
                "--pass-k", "3",
            ]
        )
        self.assertEqual(args.command, "run")
        self.assertEqual(args.history_mode, "accumulated")
        self.assertEqual(args.tree_mode, "raw")

    def test_status_and_stop_subcommands(self) -> None:
        class _StubAdb:
            def resolve_emulator_serial(self, requested):
                return requested or "emulator-5554"
            def get_status(self, serial):
                return EvalStatus(True, False, "f.json", "FINISH")
            def stop_eval(self, serial):
                return True

        self.assertEqual(main(["status", "--serial", "emulator-5554"], adb_factory=lambda _: _StubAdb()), 0)
        self.assertEqual(main(["stop", "--serial", "emulator-5554"], adb_factory=lambda _: _StubAdb()), 0)

    def test_module_and_script_entrypoints_help(self) -> None:
        r1 = subprocess.run([sys.executable, "-m", "scripts.eval", "--help"], capture_output=True, text=True)
        r2 = subprocess.run([sys.executable, "scripts/eval/run_eval.py", "--help"], capture_output=True, text=True)
        self.assertEqual(r1.returncode, 0, r1.stderr)
        self.assertEqual(r2.returncode, 0, r2.stderr)
```

- [ ] **Step 2: Run test to verify it fails**

Run: `python -m unittest scripts.eval.tests.test_cli -v`
Expected: FAIL with `ModuleNotFoundError: No module named 'scripts.eval.cli'`.

- [ ] **Step 3: Implement `cli.py`, `__main__.py`, `run_eval.py`, and update `.agents/skills/adb-eval/SKILL.md`**

1. Create `scripts/eval/cli.py`:
   - Subcommands: `run`, `collect`, `evaluate`, `status`, `stop`.
   - Shared options per spec 5.2.(1): `--serial`, `--snapshot` (default `"eval_base"`), `--tasks` (default `"all"`), `--repeat` (default `1`), `--attempt-name`, `--result-root` (default `"docs/evaluation/result"`), `--tree-mode` (`compressed`/`raw`, default `"compressed"`), `--history-mode` (`ephemeral`/`accumulated`/`accumulate`, default `"ephemeral"`), `--max-rounds` (default `20`), `--run-timeout` (default `180`), `--specs` (default `"docs/evaluation/scenario_specs.json"`), `--pass-k` (default `3`), `--judge-model`, `--judge-base-url`, `--judge-api-key`, plus `--attempt-dir` on `evaluate` for direct path re-scoring.
   - `run` executes `collect` then immediately executes `evaluate` on the collected `attempt_dir`.
   - `evaluate` loads `scenario_specs.json`, resolves `JudgeConfig` (without initializing `AdbClient`), loads `RunRecord`s from `attempt_dir`, runs `evaluate_runs`, `aggregate_report`, and `write_reports`.
2. Create `scripts/eval/__main__.py` calling `raise SystemExit(main())`.
3. Create `scripts/eval/run_eval.py` ensuring repo root is on `sys.path` when executed as a standalone script, then calling `raise SystemExit(main())`.
4. Update `.agents/skills/adb-eval/SKILL.md`:
   - Update receiver component name to `com.mystar.agent/.eval.EvalCommandReceiver` and accessibility service component name to `com.mystar.agent/com.mystar.agent.service.AgentAccessibilityService`.
   - Replace section 5 (`scripts/run_eval.ps1` and non-snapshot real-device mode) with `python -m scripts.eval` (`status`, `run`, `collect`, `evaluate`, `stop`) examples for emulator snapshot-isolated mode.

- [ ] **Step 4: Run full verification suite (both Python and Android)**

Run:
```powershell
python -m unittest discover -s scripts/eval/tests -v
.\gradlew.bat testDebugUnitTest compileReleaseKotlin --console=plain
```
Expected: All Python unit tests PASS and all Android debug unit tests + release Kotlin compilation PASS (`BUILD SUCCESSFUL`).

- [ ] **Step 5: Commit**

```powershell
git add scripts/eval/cli.py scripts/eval/__main__.py scripts/eval/run_eval.py scripts/eval/tests/test_cli.py .agents/skills/adb-eval/SKILL.md
git commit -m "feat(eval): add Python eval CLI entry points and update adb-eval runbook"
```
