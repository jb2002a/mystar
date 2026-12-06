package com.mystar.agent

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import java.nio.charset.StandardCharsets

/**
 * 디버그 빌드 전용 ADB 평가 트리거.
 *
 * 사용 예시:
 *   adb shell am broadcast -a com.mystar.agent.EVAL_START -n com.mystar.agent/.EvalCommandReceiver \
 *     --es tasks "8" --ei repeat 1 --ei cooldown 3
 *   adb shell am broadcast -a com.mystar.agent.EVAL_START -n com.mystar.agent/.EvalCommandReceiver \
 *     --es tasks "1,3,8" --ei repeat 3 --ei cooldown 5
 *   adb shell am broadcast -a com.mystar.agent.EVAL_START -n com.mystar.agent/.EvalCommandReceiver \
 *     --es goals_b64 "<UTF-8 base64 newline-separated goals>" --ei repeat 1
 *   adb shell am broadcast -a com.mystar.agent.EVAL_STOP -n com.mystar.agent/.EvalCommandReceiver
 *   adb shell am broadcast -a com.mystar.agent.EVAL_STATUS -n com.mystar.agent/.EvalCommandReceiver
 */
class EvalCommandReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_START -> handleStart(context, intent)
            ACTION_STOP -> handleStop()
            ACTION_STATUS -> handleStatus()
            else -> {
                resultCode = Activity.RESULT_CANCELED
                resultData = "error=unknown_action:${intent.action}"
            }
        }
    }

    private fun handleStart(context: Context, intent: Intent) {
        val repeat = intent.getIntExtra(EXTRA_REPEAT, 1)
        val cooldown = intent.getIntExtra(EXTRA_COOLDOWN, 3)
        val skipReset = intent.getBooleanExtra(EXTRA_SKIP_RESET, false)
        val goalsB64 = intent.getStringExtra(EXTRA_GOALS_B64)?.trim().orEmpty()
        val singleGoal = intent.getStringExtra(EXTRA_GOAL)?.trim().orEmpty()
        val tasksSpec = intent.getStringExtra(EXTRA_TASKS)?.trim().orEmpty()
        val treeModeRaw = intent.getStringExtra(EXTRA_TREE_MODE)
        val historyModeRaw = intent.getStringExtra(EXTRA_HISTORY_MODE)
        val treeMode = TreeMode.fromApiName(treeModeRaw)
        if (treeMode == null) {
            replyError("invalid tree_mode: $treeModeRaw")
            return
        }
        val historyMode = ScreenHistoryMode.fromApiName(historyModeRaw)
        if (historyMode == null) {
            replyError("invalid history_mode: $historyModeRaw")
            return
        }
        EvalExperimentConfig.setTreeMode(treeMode)
        EvalExperimentConfig.setScreenHistoryMode(historyMode)

        val resolvedTasks: List<EvalQueueRunner.EvalTask> = when {
            goalsB64.isNotEmpty() -> {
                val decoded = try {
                    String(Base64.decode(goalsB64, Base64.DEFAULT), StandardCharsets.UTF_8)
                } catch (e: IllegalArgumentException) {
                    replyError("invalid goals_b64: ${e.message}")
                    return
                }
                decoded.lines()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .mapIndexed { i, goal -> EvalQueueRunner.EvalTask(index = i + 1, goal = goal) }
            }
            singleGoal.isNotEmpty() -> {
                listOf(EvalQueueRunner.EvalTask(index = 1, goal = singleGoal))
            }
            tasksSpec.isNotEmpty() -> {
                EvalQueueRunner.ensureLoaded(context.applicationContext)
                val golden = EvalQueueRunner.tasks.value
                if (golden.isEmpty()) {
                    replyError("golden set is empty")
                    return
                }
                if (tasksSpec.equals("all", ignoreCase = true)) {
                    golden.map { it.copy(checked = true) }
                } else {
                    val requested = tasksSpec.split(",")
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .mapNotNull { it.toIntOrNull() }
                    if (requested.isEmpty()) {
                        replyError("invalid tasks spec: $tasksSpec")
                        return
                    }
                    val byIndex = golden.associateBy { it.index }
                    val missing = requested.filter { it !in byIndex }
                    if (missing.isNotEmpty()) {
                        replyError("unknown task indices: ${missing.joinToString(",")}")
                        return
                    }
                    requested.map { idx -> byIndex.getValue(idx).copy(checked = true) }
                }
            }
            else -> {
                replyError("specify one of extras: tasks, goal, goals_b64")
                return
            }
        }

        val res = EvalQueueRunner.startWith(
            tasks = resolvedTasks,
            repeat = repeat,
            cooldownS = cooldown,
            skipReset = skipReset,
        )
        if (res.error != null) {
            replyError(res.error)
            return
        }

        Log.i(LOG_TAG, "EVAL_CMD_ACCEPTED queue_id=${res.queueId} total=${res.total}")
        resultCode = Activity.RESULT_OK
        resultData = "queue_id=${res.queueId};total=${res.total}"
    }

    private fun handleStop() {
        EvalQueueRunner.stop()
        Log.i(LOG_TAG, "EVAL_CMD_STOP")
        resultCode = Activity.RESULT_OK
        resultData = "stop_requested"
    }

    private fun handleStatus() {
        val s = EvalQueueRunner.state.value
        val connected = AgentAccessibilityService.instance != null
        resultCode = Activity.RESULT_OK
        resultData = "connected=$connected;running=${s.running};done=${s.done};total=${s.total};" +
            "task=${s.taskNo};attempt=${s.attempt};phase=${s.phase}"
    }

    private fun replyError(reason: String) {
        Log.w(LOG_TAG, "EVAL_CMD_REJECTED reason=$reason")
        resultCode = Activity.RESULT_CANCELED
        resultData = "error=$reason"
    }

    companion object {
        private const val LOG_TAG = "EvalQueue"
        const val ACTION_START = "com.mystar.agent.EVAL_START"
        const val ACTION_STOP = "com.mystar.agent.EVAL_STOP"
        const val ACTION_STATUS = "com.mystar.agent.EVAL_STATUS"
        const val EXTRA_TASKS = "tasks"
        const val EXTRA_GOAL = "goal"
        const val EXTRA_GOALS_B64 = "goals_b64"
        const val EXTRA_REPEAT = "repeat"
        const val EXTRA_COOLDOWN = "cooldown"
        const val EXTRA_TREE_MODE = "tree_mode"
        const val EXTRA_HISTORY_MODE = "history_mode"
        const val EXTRA_SKIP_RESET = "skip_reset"
    }
}
