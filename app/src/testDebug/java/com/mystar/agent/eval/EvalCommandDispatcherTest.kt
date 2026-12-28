package com.mystar.agent.eval

import com.mystar.agent.core.AgentRunConfig
import com.mystar.agent.llm.ScreenHistoryMode
import com.mystar.agent.tree.TreeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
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
        // "통화 볼륨 최대로 키워줘."의 UTF-8 Base64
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
                reasoningEffort = "  MEDIUM ",
            ),
        )
        assertEquals("started=true", r1)
        assertEquals("통화 볼륨 최대로 키워줘.", ctrl.lastStart!!.goal)
        assertEquals(1, ctrl.lastStart!!.taskIndex)
        assertEquals(2, ctrl.lastStart!!.attempt)
        assertEquals(
            AgentRunConfig(TreeMode.RAW, ScreenHistoryMode.ACCUMULATE, 15, reasoningEffort = "medium"),
            ctrl.lastStart!!.config,
        )

        val r2 = dispatcher.handle(
            EvalBroadcastActions.ACTION_START,
            EvalCommandExtras(goal = "plain goal", taskIndex = 4, attempt = 1, historyMode = "accumulate"),
        )
        assertEquals("started=true", r2)
        assertEquals(ScreenHistoryMode.ACCUMULATE, ctrl.lastStart!!.config.screenHistoryMode)
    }

    @Test
    fun evalStart_usesDefaultsAndCaseInsensitiveModes() {
        val ctrl = FakeController()
        val dispatcher = EvalCommandDispatcher(ctrl)

        val result = dispatcher.handle(
            EvalBroadcastActions.ACTION_START,
            EvalCommandExtras(
                goal = "  볼륨 올려줘  ",
                taskIndex = 2,
                attempt = 1,
                treeMode = "compressed",
                historyMode = "ephemeral",
            ),
        )
        assertEquals("started=true", result)
        assertEquals(
            AgentRunConfig(TreeMode.COMPRESSED, ScreenHistoryMode.EPHEMERAL, 20),
            ctrl.lastStart!!.config,
        )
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
            "started=false;reason=empty_goal",
            dispatcher.handle(
                EvalBroadcastActions.ACTION_START,
                EvalCommandExtras(goal = null, goalB64 = null, taskIndex = 1, attempt = 1),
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
                EvalCommandExtras(goal = "ok", taskIndex = 0, attempt = 1),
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
                EvalCommandExtras(goal = "ok", taskIndex = 1, attempt = 1, historyMode = "UNKNOWN"),
            ),
        )
        assertEquals(
            "started=false;reason=invalid_config",
            dispatcher.handle(
                EvalBroadcastActions.ACTION_START,
                EvalCommandExtras(goal = "ok", taskIndex = 1, attempt = 1, maxRounds = 0),
            ),
        )
        assertEquals(
            "started=false;reason=invalid_config",
            dispatcher.handle(
                EvalBroadcastActions.ACTION_START,
                EvalCommandExtras(goal = "ok", taskIndex = 1, attempt = 1, reasoningEffort = "   "),
            ),
        )
        assertEquals(
            "started=false;reason=invalid_config",
            dispatcher.handle(
                EvalBroadcastActions.ACTION_START,
                EvalCommandExtras(goal = "ok", taskIndex = 1, attempt = 1, reasoningEffort = "minimal"),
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

    @Test
    fun base64Decoder_handlesPaddingWhitespaceAndInvalidInputs() {
        // "", "f", "fo", "foo", "foob", "fooba", "foobar" (RFC 4648 테스트 벡터)
        assertEquals("", EvalBase64Decoder.decodeUtf8(""))
        assertEquals("f", EvalBase64Decoder.decodeUtf8("Zg=="))
        assertEquals("fo", EvalBase64Decoder.decodeUtf8("Zm8="))
        assertEquals("foo", EvalBase64Decoder.decodeUtf8("Zm9v"))
        assertEquals("foob", EvalBase64Decoder.decodeUtf8("Zm9vYg=="))
        assertEquals("fooba", EvalBase64Decoder.decodeUtf8("Zm9vYmE="))
        assertEquals("foobar", EvalBase64Decoder.decodeUtf8(" Zm9v\nYmFy\r\t "))

        // 잘못된 길이, 잘못된 패딩, 잘못된 문자 거부
        assertThrows(IllegalArgumentException::class.java) {
            EvalBase64Decoder.decodeUtf8("Zg=")
        }
        assertThrows(IllegalArgumentException::class.java) {
            EvalBase64Decoder.decodeUtf8("Zg==Zm8=")
        }
        assertThrows(IllegalArgumentException::class.java) {
            EvalBase64Decoder.decodeUtf8("Z===")
        }
        assertThrows(IllegalArgumentException::class.java) {
            EvalBase64Decoder.decodeUtf8("Zm9*")
        }
        assertThrows(IllegalArgumentException::class.java) {
            EvalBase64Decoder.decodeUtf8("A")
        }
    }

    @Test
    fun unknownAction_returnsUnknownActionError() {
        val dispatcher = EvalCommandDispatcher(FakeController())
        assertEquals("error=unknown_action", dispatcher.handle("com.mystar.agent.UNKNOWN"))
        assertEquals("error=unknown_action", dispatcher.handle(null))
    }
}
