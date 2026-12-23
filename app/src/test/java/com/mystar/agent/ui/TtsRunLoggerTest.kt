package com.mystar.agent.ui

import com.mystar.agent.core.RunStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsRunLoggerTest {

    private class FakeTtsSpeaker : TtsSpeaker {
        val spoken = mutableListOf<String>()
        var stopCount = 0

        override fun speak(text: String) {
            spoken.add(text)
        }

        override suspend fun speakAwaitingDone(text: String) {
            spoken.add(text)
        }

        override fun stop() {
            stopCount++
        }
    }

    @Test
    fun finishWithSummary_speaksTrimmedTextOnce() {
        val speaker = FakeTtsSpeaker()
        val logger = TtsRunLogger(speaker)

        logger.onRunFinished(RunStatus.FINISH, "  알림을 확인했습니다.  ", null)

        assertEquals(listOf("알림을 확인했습니다."), speaker.spoken)
    }

    @Test
    fun finishWithNullOrBlankSummary_doesNotSpeak() {
        val speaker = FakeTtsSpeaker()
        val logger = TtsRunLogger(speaker)

        logger.onRunFinished(RunStatus.FINISH, null, null)
        logger.onRunFinished(RunStatus.FINISH, "   \n  ", null)

        assertTrue(speaker.spoken.isEmpty())
    }

    @Test
    fun nonFinishStatuses_doNotSpeakEvenWithSummary() {
        val speaker = FakeTtsSpeaker()
        val logger = TtsRunLogger(speaker)
        val nonFinishStatuses = listOf(
            RunStatus.MAX_ROUNDS,
            RunStatus.LLM_FAILURE,
            RunStatus.ASK_USER_ABORT,
            RunStatus.CANCELLED,
            RunStatus.ERROR,
        )

        for (status in nonFinishStatuses) {
            logger.onRunFinished(status, "요약 텍스트", "오류")
        }

        assertTrue(speaker.spoken.isEmpty())
    }
}

