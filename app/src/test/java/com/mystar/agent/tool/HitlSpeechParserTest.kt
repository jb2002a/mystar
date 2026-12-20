package com.mystar.agent.tool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HitlSpeechParserTest {

    @Test
    fun parse_rejectionTakesPriorityOverApproveKeyword() {
        val phrases = listOf(
            "안 보내",
            "안보내줘",
            "보내지 마",
            "보내지마",
            "아니 보내지 마",
            "응 취소",
            "네 거절할게",
            "no please",
            "CANCEL",
        )
        for (phrase in phrases) {
            val result = HitlSpeechParser.parse(phrase)
            assertEquals(
                "expected REJECTED for '$phrase'",
                AskUserAnswer.Failed(HitlFailReason.REJECTED),
                result,
            )
        }
    }

    @Test
    fun parse_approvePhrasesReturnSuccess() {
        val phrases = listOf("보내", "보내줘", "예", "응", "네", "승인", "확인", "좋아", "ok", "Okay", "YES")
        for (phrase in phrases) {
            val result = HitlSpeechParser.parse(phrase)
            assertTrue("expected Success for '$phrase', got $result", result is AskUserAnswer.Success)
        }
    }

    @Test
    fun parse_blankOrAmbiguousReturnsNull() {
        assertNull(HitlSpeechParser.parse(""))
        assertNull(HitlSpeechParser.parse("   "))
        assertNull(HitlSpeechParser.parse("잠깐만 생각해볼게"))
    }
}
