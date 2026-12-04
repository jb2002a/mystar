package com.mystar.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class TreeMode(val apiName: String) {
    COMPRESSED("compressed"),
    RAW("raw"),
    ;

    companion object {
        fun fromApiName(raw: String?): TreeMode? = when (raw?.trim()?.lowercase()) {
            null, "", "compressed" -> COMPRESSED
            "raw" -> RAW
            else -> null
        }
    }
}

enum class ScreenHistoryMode(val apiName: String) {
    EPHEMERAL("ephemeral"),
    ACCUMULATE("accumulate"),
    ;

    companion object {
        fun fromApiName(raw: String?): ScreenHistoryMode? = when (raw?.trim()?.lowercase()) {
            null, "", "ephemeral" -> EPHEMERAL
            "accumulate" -> ACCUMULATE
            else -> null
        }
    }
}

object EvalExperimentConfig {
    private val _treeMode = MutableStateFlow(TreeMode.COMPRESSED)
    val treeMode: StateFlow<TreeMode> = _treeMode.asStateFlow()

    private val _screenHistoryMode = MutableStateFlow(ScreenHistoryMode.EPHEMERAL)
    val screenHistoryMode: StateFlow<ScreenHistoryMode> = _screenHistoryMode.asStateFlow()

    fun setTreeMode(mode: TreeMode) {
        _treeMode.value = mode
    }

    fun setScreenHistoryMode(mode: ScreenHistoryMode) {
        _screenHistoryMode.value = mode
    }
}

