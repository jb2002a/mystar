package com.mystar.agent.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationHistoryTest {

    private fun fakeResponse(
        id: String,
        name: String = "tap_node",
        args: String = """{"node_id":"n1","reason":"test"}""",
        assistantContent: String? = null,
    ): LlmToolResponse = LlmToolResponse(
        toolCall = LlmToolCall(id = id, name = name, argumentsJson = args),
        assistantContent = assistantContent,
        usage = TokenUsage(promptTokens = 10, completionTokens = 5, totalTokens = 15),
    )

    @Test
    fun appCatalog_injectedOnlyOnFirstRequest_notStoredPermanently() {
        val history = ConversationHistory(
            goal = "카카오톡 열어줘",
            mode = ScreenHistoryMode.EPHEMERAL,
            initialAppCatalog = "카카오톡 | com.kakao.talk\n네이버 | com.nhn.android.search",
        )

        val round1 = history.buildRequestMessages("[n1] \"홈\" tap")
        assertEquals(4, round1.size)
        val catalogMsg = round1[2] as ChatMessage.System
        assertTrue(catalogMsg.content.contains("<installed_apps>"))
        assertTrue(catalogMsg.content.contains("com.kakao.talk"))

        history.appendTurn(fakeResponse("call_1"), "tap_node(n1) OK", "[n2] \"채팅\" tap")

        val round2 = history.buildRequestMessages("[n2] \"채팅\" tap")
        assertTrue(round2.none { it is ChatMessage.System && it.content.contains("<installed_apps>") })
        assertTrue(history.permanentMessages().none { it is ChatMessage.System && it.content.contains("<installed_apps>") })
    }

    @Test
    fun blankAppCatalog_isOmittedEvenOnFirstRequest() {
        val history = ConversationHistory(
            goal = "뒤로 가기",
            mode = ScreenHistoryMode.EPHEMERAL,
            initialAppCatalog = "   ",
        )

        val round1 = history.buildRequestMessages("[n1] \"확인\" tap")
        assertEquals(3, round1.size)
        assertTrue(round1[0] is ChatMessage.System)
        assertEquals("목표: 뒤로 가기", (round1[1] as ChatMessage.User).content)
        assertTrue((round1[2] as ChatMessage.System).content.contains("<current_screen>"))
    }

    @Test
    fun ephemeralMode_appendsLatestScreenOnlyToRequest_notToToolResult() {
        val history = ConversationHistory(
            goal = "설정 열어줘",
            mode = ScreenHistoryMode.EPHEMERAL,
        )

        val round1 = history.buildRequestMessages("[n1] \"화면1\" tap")
        assertTrue((round1.last() as ChatMessage.System).content.contains("화면1"))

        history.appendTurn(fakeResponse("call_1"), "tap_node(n1) OK", "[n2] \"화면2\" tap")

        val round2 = history.buildRequestMessages("[n2] \"화면2\" tap")
        assertEquals(5, round2.size)
        val toolResult = round2[3] as ChatMessage.ToolResult
        assertEquals("tap_node(n1) OK", toolResult.content)
        assertFalse(toolResult.content.contains("<current_screen>"))
        val trailingScreen = round2[4] as ChatMessage.System
        assertTrue(trailingScreen.content.contains("화면2"))
        assertFalse(trailingScreen.content.contains("화면1"))

        assertEquals(4, history.permanentMessages().size)
    }

    @Test
    fun accumulateMode_storesScreenInsideToolResult_andDoesNotDuplicateTrailingMessage() {
        val history = ConversationHistory(
            goal = "검색해줘",
            mode = ScreenHistoryMode.ACCUMULATE,
            initialAppCatalog = "네이버 | com.nhn.android.search",
        )

        val round1 = history.buildRequestMessages("[n1] \"초기화면\" tap")
        assertEquals(4, round1.size)
        assertTrue((round1[2] as ChatMessage.System).content.contains("<installed_apps>"))
        assertTrue((round1[3] as ChatMessage.System).content.contains("초기화면"))

        history.appendTurn(fakeResponse("call_1"), "tap_node(n1) OK", "[n2] \"검색결과1\" tap")

        val round2 = history.buildRequestMessages("[n2] \"검색결과1\" tap")
        assertEquals(4, round2.size)
        assertTrue(round2[2] is ChatMessage.Assistant)
        val toolResult1 = round2[3] as ChatMessage.ToolResult
        assertTrue(toolResult1.content.startsWith("tap_node(n1) OK"))
        assertTrue(toolResult1.content.contains("<current_screen>"))
        assertTrue(toolResult1.content.contains("검색결과1"))

        history.appendTurn(fakeResponse("call_2"), "scroll(screen, down) OK", "[n3] \"검색결과2\" tap")

        val round3 = history.buildRequestMessages("[n3] \"검색결과2\" tap")
        assertEquals(6, round3.size)
        assertTrue((round3[3] as ChatMessage.ToolResult).content.contains("검색결과1"))
        assertTrue((round3[5] as ChatMessage.ToolResult).content.contains("검색결과2"))
    }

    @Test
    fun emptyScreen_usesPlaceholderInBothModes() {
        val ephemeral = ConversationHistory(goal = "테스트", mode = ScreenHistoryMode.EPHEMERAL)
        val ephemeralReq = ephemeral.buildRequestMessages("   ")
        assertTrue((ephemeralReq.last() as ChatMessage.System).content.contains(SystemPrompt.EMPTY_SCREEN_PLACEHOLDER))

        val accumulate = ConversationHistory(goal = "테스트", mode = ScreenHistoryMode.ACCUMULATE)
        accumulate.appendTurn(fakeResponse("call_1"), "back OK", "")
        val toolResult = accumulate.permanentMessages().last() as ChatMessage.ToolResult
        assertTrue(toolResult.content.contains(SystemPrompt.EMPTY_SCREEN_PLACEHOLDER))
    }

    @Test
    fun appendTurn_preservesReasoningItemInAssistantMessage() {
        val history = ConversationHistory(goal = "카카오톡 사진 보내기", mode = ScreenHistoryMode.EPHEMERAL)
        val reasoning = ReasoningItem(id = "rs_99", encryptedContent = "enc_blob")
        val response = LlmToolResponse(
            toolCall = LlmToolCall(id = "call_1", name = "open_app", argumentsJson = """{"package":"com.kakao.talk","reason":"열기"}"""),
            assistantContent = null,
            usage = TokenUsage(promptTokens = 100, completionTokens = 40, totalTokens = 140, reasoningTokens = 20),
            reasoningItem = reasoning,
        )

        history.appendTurn(response, "open_app OK", "[n1] \"친구\" tap")

        val assistant = history.permanentMessages()[2] as ChatMessage.Assistant
        assertEquals(reasoning, assistant.reasoningItem)
    }

    @Test
    fun systemPromptSha_isEightHexChars() {
        val sha = SystemPrompt.systemPromptSha
        assertEquals(8, sha.length)
        assertTrue(sha.all { it in '0'..'9' || it in 'a'..'f' })
    }
}
