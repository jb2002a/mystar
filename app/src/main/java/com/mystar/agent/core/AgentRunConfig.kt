package com.mystar.agent.core

import com.mystar.agent.llm.ScreenHistoryMode
import com.mystar.agent.tree.TreeMode

/** ReAct 실행 1회의 동작 옵션. */
data class AgentRunConfig(
    val treeMode: TreeMode = TreeMode.COMPRESSED,
    val screenHistoryMode: ScreenHistoryMode = ScreenHistoryMode.EPHEMERAL,
    val maxRounds: Int = 20,
) {
    init {
        require(maxRounds > 0) { "maxRounds는 1 이상이어야 합니다: $maxRounds" }
    }
}

enum class RunStatus {
    FINISH,
    MAX_ROUNDS,
    LLM_FAILURE,
    ASK_USER_ABORT,
    CANCELLED,
    ERROR,
}

data class AgentRunResult(
    val status: RunStatus,
    val summary: String? = null,
    val errorMessage: String? = null,
    val rounds: Int = 0,
)
