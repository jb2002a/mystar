package com.mystar.agent.ui

import com.mystar.agent.tool.AskUserAnswer
import com.mystar.agent.tool.HitlFailReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OverlayHitlPrompterTest {

    private class FakeOverlay(
        private val events: MutableList<String>,
        private val responder: suspend (String) -> AskUserAnswer,
    ) : HitlOverlay {
        var lastQuestion: String? = null

        override suspend fun prompt(question: String): AskUserAnswer {
            lastQuestion = question
            events.add("prompt")
            return responder(question)
        }

        override fun dismiss() {
            events.add("dismiss")
        }
    }

    private class FakeOverlayVisibility(
        private val events: MutableList<String>,
    ) : OverlayVisibilityController {
        override fun setTemporarilyHidden(hidden: Boolean) {
            events.add(if (hidden) "hide" else "show")
        }
    }

    @Test
    fun approved_returnsSuccessAndFollowsHidePromptDismissShowOrder() = runTest {
        val events = mutableListOf<String>()
        val overlay = FakeOverlay(events) { AskUserAnswer.Success("approved") }
        val visibility = FakeOverlayVisibility(events)
        val prompter = OverlayHitlPrompter(overlay, visibility)

        val answer = prompter.ask("메시지를 보낼까요?")

        assertEquals(AskUserAnswer.Success("approved"), answer)
        assertEquals("메시지를 보낼까요?", overlay.lastQuestion)
        assertEquals(listOf("hide", "prompt", "dismiss", "show"), events)
    }

    @Test
    fun rejected_returnsFailedRejectedAndRestoresOverlay() = runTest {
        val events = mutableListOf<String>()
        val overlay = FakeOverlay(events) { AskUserAnswer.Failed(HitlFailReason.REJECTED) }
        val visibility = FakeOverlayVisibility(events)
        val prompter = OverlayHitlPrompter(overlay, visibility)

        val answer = prompter.ask("결제할까요?")

        assertEquals(AskUserAnswer.Failed(HitlFailReason.REJECTED), answer)
        assertEquals(listOf("hide", "prompt", "dismiss", "show"), events)
    }

    @Test
    fun timeout_afterDefault15Seconds_returnsTimeoutAndRestoresOverlay() = runTest {
        val events = mutableListOf<String>()
        val overlay = FakeOverlay(events) { awaitCancellation() }
        val visibility = FakeOverlayVisibility(events)
        val prompter = OverlayHitlPrompter(overlay, visibility)

        val deferred = async { prompter.ask("진행할까요?") }
        runCurrent()
        assertEquals(listOf("hide", "prompt"), events)

        advanceTimeBy(OverlayHitlPrompter.DEFAULT_TIMEOUT_MS)
        runCurrent()

        assertEquals(AskUserAnswer.Failed(HitlFailReason.TIMEOUT), deferred.await())
        assertEquals(listOf("hide", "prompt", "dismiss", "show"), events)
    }

    @Test
    fun cancellation_returnsCancelledAndRestoresOverlay() = runTest {
        val events = mutableListOf<String>()
        val started = CompletableDeferred<Unit>()
        var capturedAnswer: AskUserAnswer? = null
        val overlay = FakeOverlay(events) {
            started.complete(Unit)
            awaitCancellation()
        }
        val visibility = FakeOverlayVisibility(events)
        val prompter = OverlayHitlPrompter(overlay, visibility)

        val job = async {
            capturedAnswer = prompter.ask("계속할까요?")
            capturedAnswer
        }
        started.await()
        job.cancel()
        runCurrent()

        assertEquals(AskUserAnswer.Failed(HitlFailReason.CANCELLED), capturedAnswer)
        assertEquals(listOf("hide", "prompt", "dismiss", "show"), events)
    }
}
