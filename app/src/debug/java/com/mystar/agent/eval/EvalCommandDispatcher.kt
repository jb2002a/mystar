package com.mystar.agent.eval

import com.mystar.agent.core.AgentRunConfig
import com.mystar.agent.llm.ScreenHistoryMode
import com.mystar.agent.tree.TreeMode
import java.util.Locale

/**
 * 디버그 전용 ADB 브로드캐스트 액션 상수 정의.
 */
object EvalBroadcastActions {
    const val ACTION_STATUS = "com.mystar.agent.EVAL_STATUS"
    const val ACTION_START = "com.mystar.agent.EVAL_START"
    const val ACTION_STOP = "com.mystar.agent.EVAL_STOP"
}

/**
 * ADB 브로드캐스트 인텐트에서 추출한 eval 제어 파라미터 묶음.
 */
data class EvalCommandExtras(
    val goal: String? = null,
    val goalB64: String? = null,
    val taskIndex: Int? = null,
    val attempt: Int? = null,
    val treeMode: String? = null,
    val historyMode: String? = null,
    val maxRounds: Int? = null,
    val reasoningEffort: String? = null,
)

/**
 * API 24(`minSdk = 24`) 환경에서 안전하게 동작하는 순수 Kotlin RFC 4648 Base64 디코더.
 */
object EvalBase64Decoder {

    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val DECODE_TABLE = IntArray(128) { -1 }.apply {
        ALPHABET.forEachIndexed { index, ch -> this[ch.code] = index }
    }

    /**
     * 표준 RFC 4648 Base64 문자열에서 ASCII 공백을 제거한 뒤 UTF-8 문자열로 디코딩한다.
     * 길이나 패딩, 문자가 올바르지 않으면 [IllegalArgumentException]을 던진다.
     */
    fun decodeUtf8(encoded: String): String {
        val cleaned = buildString(encoded.length) {
            for (ch in encoded) {
                if (ch != ' ' && ch != '\t' && ch != '\r' && ch != '\n') {
                    append(ch)
                }
            }
        }
        if (cleaned.isEmpty()) return ""
        if (cleaned.length % 4 != 0) {
            throw IllegalArgumentException("Base64 길이는 4의 배수여야 합니다: ${cleaned.length}")
        }

        val blockCount = cleaned.length / 4
        val paddingCount = when {
            cleaned.endsWith("==") -> 2
            cleaned.endsWith("=") -> 1
            else -> 0
        }
        val out = ByteArray(blockCount * 3 - paddingCount)
        var outIndex = 0

        for (blockIdx in 0 until blockCount) {
            val offset = blockIdx * 4
            val c0 = decodeChar(cleaned[offset])
            val c1 = decodeChar(cleaned[offset + 1])
            val ch2 = cleaned[offset + 2]
            val ch3 = cleaned[offset + 3]
            val isLastBlock = blockIdx == blockCount - 1

            if (ch2 == '=') {
                if (!isLastBlock || ch3 != '=') {
                    throw IllegalArgumentException("잘못된 Base64 패딩 위치입니다.")
                }
                val combined = (c0 shl 18) or (c1 shl 12)
                out[outIndex++] = (combined ushr 16).toByte()
            } else if (ch3 == '=') {
                if (!isLastBlock) {
                    throw IllegalArgumentException("중간 블록에 Base64 패딩이 포함되었습니다.")
                }
                val c2 = decodeChar(ch2)
                val combined = (c0 shl 18) or (c1 shl 12) or (c2 shl 6)
                out[outIndex++] = (combined ushr 16).toByte()
                out[outIndex++] = ((combined ushr 8) and 0xFF).toByte()
            } else {
                val c2 = decodeChar(ch2)
                val c3 = decodeChar(ch3)
                val combined = (c0 shl 18) or (c1 shl 12) or (c2 shl 6) or c3
                out[outIndex++] = (combined ushr 16).toByte()
                out[outIndex++] = ((combined ushr 8) and 0xFF).toByte()
                out[outIndex++] = (combined and 0xFF).toByte()
            }
        }

        return out.toString(Charsets.UTF_8)
    }

    private fun decodeChar(ch: Char): Int {
        val code = ch.code
        val value = if (code < DECODE_TABLE.size) DECODE_TABLE[code] else -1
        if (value < 0) {
            throw IllegalArgumentException("유효하지 않은 Base64 문자입니다: '$ch'")
        }
        return value
    }
}

/**
 * ADB 브로드캐스트 액션과 extra를 검증·정규화해 [EvalRunController]에 위임하는 순수 Kotlin 디스패처.
 */
class EvalCommandDispatcher(
    private val controller: EvalRunController,
) {
    /**
     * 전달된 브로드캐스트 액션에 대응하는 제어 명령을 실행하고 `resultData` 문자열을 반환한다.
     */
    fun handle(action: String?, extras: EvalCommandExtras = EvalCommandExtras()): String {
        return when (action) {
            EvalBroadcastActions.ACTION_STATUS -> {
                val s = controller.status()
                "connected=${s.connected};running=${s.running};last_file=${s.lastFile};last_status=${s.lastStatus}"
            }
            EvalBroadcastActions.ACTION_STOP -> "stopped=${controller.stop()}"
            EvalBroadcastActions.ACTION_START -> handleStart(extras)
            else -> "error=unknown_action"
        }
    }

    private fun handleStart(extras: EvalCommandExtras): String {
        val goal = if (!extras.goalB64.isNullOrEmpty()) {
            try {
                EvalBase64Decoder.decodeUtf8(extras.goalB64)
            } catch (_: IllegalArgumentException) {
                return "started=false;reason=invalid_config"
            }
        } else {
            extras.goal.orEmpty()
        }

        if (goal.isBlank()) {
            return "started=false;reason=empty_goal"
        }

        val taskIndex = extras.taskIndex
        val attempt = extras.attempt
        val maxRounds = extras.maxRounds ?: DEFAULT_MAX_ROUNDS
        if (taskIndex == null || taskIndex < 1 || attempt == null || attempt < 1 || maxRounds < 1) {
            return "started=false;reason=invalid_config"
        }

        val treeMode = parseTreeMode(extras.treeMode)
            ?: return "started=false;reason=invalid_config"
        val historyMode = parseHistoryMode(extras.historyMode)
            ?: return "started=false;reason=invalid_config"
        val reasoningEffort = if (extras.reasoningEffort == null) {
            null
        } else {
            parseReasoningEffort(extras.reasoningEffort)
                ?: return "started=false;reason=invalid_config"
        }

        val config = AgentRunConfig(
            treeMode = treeMode,
            screenHistoryMode = historyMode,
            maxRounds = maxRounds,
            reasoningEffort = reasoningEffort,
        )
        return when (val result = controller.start(goal, taskIndex, attempt, config)) {
            EvalStartResult.Started -> "started=true"
            is EvalStartResult.Rejected -> "started=false;reason=${result.reason}"
        }
    }

    private fun parseTreeMode(raw: String?): TreeMode? {
        if (raw == null) return TreeMode.COMPRESSED
        return when (raw.trim().uppercase(Locale.ROOT)) {
            "COMPRESSED" -> TreeMode.COMPRESSED
            "RAW" -> TreeMode.RAW
            else -> null
        }
    }

    private fun parseHistoryMode(raw: String?): ScreenHistoryMode? {
        if (raw == null) return ScreenHistoryMode.EPHEMERAL
        return when (raw.trim().uppercase(Locale.ROOT)) {
            "EPHEMERAL" -> ScreenHistoryMode.EPHEMERAL
            "ACCUMULATE", "ACCUMULATED" -> ScreenHistoryMode.ACCUMULATE
            else -> null
        }
    }

    private fun parseReasoningEffort(raw: String): String? {
        val normalized = raw.trim().lowercase(Locale.ROOT)
        return normalized.takeIf { it in VALID_REASONING_EFFORTS }
    }

    private companion object {
        const val DEFAULT_MAX_ROUNDS = 20
        val VALID_REASONING_EFFORTS = setOf("none", "low", "medium", "high")
    }
}
