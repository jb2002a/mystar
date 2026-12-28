package com.mystar.agent.eval

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.mystar.agent.MyStarApplication

/**
 * 디버그 빌드 전용 ADB 브로드캐스트 수신기.
 * `EVAL_STATUS`, `EVAL_START`, `EVAL_STOP` 액션을 받아 [EvalRunCoordinator]에 위임하고
 * `am broadcast` 호출자가 읽을 수 있도록 `resultData`를 설정한다.
 */
class EvalCommandReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val app = context?.applicationContext as? MyStarApplication
        if (app == null) {
            resultCode = Activity.RESULT_OK
            resultData = "error=missing_application"
            return
        }

        val coordinator = EvalRunCoordinator.forContainer(app.container, app)
        val extras = extractExtras(intent)
        resultCode = Activity.RESULT_OK
        resultData = EvalCommandDispatcher(coordinator).handle(intent?.action, extras)
    }

    private fun extractExtras(intent: Intent?): EvalCommandExtras {
        if (intent == null) return EvalCommandExtras()
        return EvalCommandExtras(
            goal = intent.getStringExtra(EXTRA_GOAL),
            goalB64 = intent.getStringExtra(EXTRA_GOAL_B64),
            taskIndex = if (intent.hasExtra(EXTRA_TASK_INDEX)) intent.getIntExtra(EXTRA_TASK_INDEX, -1) else null,
            attempt = if (intent.hasExtra(EXTRA_ATTEMPT)) intent.getIntExtra(EXTRA_ATTEMPT, -1) else null,
            treeMode = intent.getStringExtra(EXTRA_TREE_MODE),
            historyMode = intent.getStringExtra(EXTRA_HISTORY_MODE),
            maxRounds = if (intent.hasExtra(EXTRA_MAX_ROUNDS)) intent.getIntExtra(EXTRA_MAX_ROUNDS, -1) else null,
            reasoningEffort = intent.getStringExtra(EXTRA_REASONING_EFFORT),
        )
    }

    private companion object {
        const val EXTRA_GOAL = "goal"
        const val EXTRA_GOAL_B64 = "goal_b64"
        const val EXTRA_TASK_INDEX = "task_index"
        const val EXTRA_ATTEMPT = "attempt"
        const val EXTRA_TREE_MODE = "tree_mode"
        const val EXTRA_HISTORY_MODE = "history_mode"
        const val EXTRA_MAX_ROUNDS = "max_rounds"
        const val EXTRA_REASONING_EFFORT = "reasoning_effort"
    }
}
