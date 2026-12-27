package com.mystar.agent.llm

import com.mystar.agent.tool.ToolSchemas
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiCodecTest {

    private fun validConfig(
        apiKey: String = "sk-test",
        baseUrl: String = "https://api.openai.com/v1",
        model: String = "gpt-test",
        reasoningEffort: String? = null,
        temperature: Double = 0.0,
    ): LlmConfig = LlmConfig(
        apiKey = apiKey,
        baseUrl = baseUrl,
        model = model,
        reasoningEffort = reasoningEffort,
        temperature = temperature,
    )

    private fun fakeHttpClient(
        code: Int,
        body: String,
        onRequest: ((okhttp3.Request) -> Unit)? = null,
    ): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(
            Interceptor { chain ->
                val request = chain.request()
                onRequest?.invoke(request)
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code in 200..299) "OK" else "Error")
                    .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            },
        )
        .build()

    private fun assertThrowsLlmException(block: () -> Unit): LlmException {
        try {
            block()
        } catch (e: LlmException) {
            return e
        }
        throw AssertionError("Expected LlmException to be thrown")
    }

    @Test
    fun encodeRequestJson_serializesAllFourChatMessageVariants() {
        val messages = listOf(
            ChatMessage.System("시스템 지침"),
            ChatMessage.User("목표: 설정 열기"),
            ChatMessage.Assistant(
                content = "설정을 열겠습니다.",
                toolCallId = "call_1",
                toolName = "open_app",
                argumentsJson = """{"package":"com.android.settings","reason":"설정 열기"}""",
            ),
            ChatMessage.ToolResult(
                toolCallId = "call_1",
                name = "open_app",
                content = "open_app OK",
            ),
            ChatMessage.Assistant(
                content = null,
                toolCallId = "call_2",
                toolName = "back",
                argumentsJson = """{"reason":"뒤로"}""",
            ),
        )

        val root = OpenAiCodec.encodeRequestJson(validConfig(), messages)
        val encodedMessages = root["messages"]!!.jsonArray
        assertEquals(5, encodedMessages.size)

        val systemMsg = encodedMessages[0].jsonObject
        assertEquals("system", systemMsg["role"]!!.jsonPrimitive.content)
        assertEquals("시스템 지침", systemMsg["content"]!!.jsonPrimitive.content)

        val userMsg = encodedMessages[1].jsonObject
        assertEquals("user", userMsg["role"]!!.jsonPrimitive.content)
        assertEquals("목표: 설정 열기", userMsg["content"]!!.jsonPrimitive.content)

        val assistantWithText = encodedMessages[2].jsonObject
        assertEquals("assistant", assistantWithText["role"]!!.jsonPrimitive.content)
        assertEquals("설정을 열겠습니다.", assistantWithText["content"]!!.jsonPrimitive.content)
        val toolCall1 = assistantWithText["tool_calls"]!!.jsonArray[0].jsonObject
        assertEquals("call_1", toolCall1["id"]!!.jsonPrimitive.content)
        assertEquals("function", toolCall1["type"]!!.jsonPrimitive.content)
        assertEquals("open_app", toolCall1["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals(
            """{"package":"com.android.settings","reason":"설정 열기"}""",
            toolCall1["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content,
        )

        val toolResult = encodedMessages[3].jsonObject
        assertEquals("tool", toolResult["role"]!!.jsonPrimitive.content)
        assertEquals("call_1", toolResult["tool_call_id"]!!.jsonPrimitive.content)
        assertEquals("open_app", toolResult["name"]!!.jsonPrimitive.content)
        assertEquals("open_app OK", toolResult["content"]!!.jsonPrimitive.content)

        val assistantNullText = encodedMessages[4].jsonObject
        assertTrue(assistantNullText["content"] is JsonNull)
    }

    @Test
    fun encodeRequestJson_includesAllNineToolsAndToolChoiceRequired() {
        val root = OpenAiCodec.encodeRequestJson(
            config = validConfig(temperature = 0.2),
            messages = listOf(ChatMessage.User("테스트")),
            tools = ToolSchemas.definitions,
        )

        assertEquals("gpt-test", root["model"]!!.jsonPrimitive.content)
        assertEquals("required", root["tool_choice"]!!.jsonPrimitive.content)
        assertEquals(0.2, root["temperature"]!!.jsonPrimitive.double, 0.0001)

        val tools = root["tools"]!!.jsonArray
        assertEquals(9, tools.size)
        val names = tools.map { it.jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content }
        assertEquals(
            listOf("open_app", "tap_node", "input_text", "back", "scroll", "set_slider", "wait", "ask_user", "finish"),
            names,
        )
        assertTrue(tools.all { it.jsonObject["type"]!!.jsonPrimitive.content == "function" })

        val byName = tools.associateBy {
            it.jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content
        }
        val openAppParams = byName["open_app"]!!.jsonObject["function"]!!.jsonObject["parameters"]!!.jsonObject
        assertEquals("object", openAppParams["type"]!!.jsonPrimitive.content)
        assertEquals("false", openAppParams["additionalProperties"]!!.jsonPrimitive.content)
        assertTrue("package" in openAppParams["properties"]!!.jsonObject)
        assertEquals(
            listOf("package", "reason"),
            openAppParams["required"]!!.jsonArray.map { it.jsonPrimitive.content },
        )

        val scrollParams = byName["scroll"]!!.jsonObject["function"]!!.jsonObject["parameters"]!!.jsonObject
        assertEquals("object", scrollParams["type"]!!.jsonPrimitive.content)
        assertEquals("false", scrollParams["additionalProperties"]!!.jsonPrimitive.content)
        val scrollProps = scrollParams["properties"]!!.jsonObject
        assertTrue("node_id" in scrollProps)
        assertEquals(
            listOf("up", "down", "left", "right"),
            scrollProps["direction"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            listOf("direction", "reason"),
            scrollParams["required"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun encodeRequestJson_handlesReasoningEffortPresence() {
        val withEffort = OpenAiCodec.encodeRequestJson(
            config = validConfig(reasoningEffort = "  medium  "),
            messages = emptyList(),
        )
        assertEquals("medium", withEffort["reasoning_effort"]!!.jsonPrimitive.content)

        val withNull = OpenAiCodec.encodeRequestJson(
            config = validConfig(reasoningEffort = null),
            messages = emptyList(),
        )
        assertFalse(withNull.containsKey("reasoning_effort"))

        val withBlank = OpenAiCodec.encodeRequestJson(
            config = validConfig(reasoningEffort = "   "),
            messages = emptyList(),
        )
        assertFalse(withBlank.containsKey("reasoning_effort"))
    }

    @Test
    fun decodeResponse_parsesValidToolCallContentAndUsageVariants() {
        val bodyWithPromptTokens = """
            {
              "choices": [{
                "message": {
                  "role": "assistant",
                  "content": "버튼을 누릅니다",
                  "tool_calls": [{
                    "id": "call_abc",
                    "type": "function",
                    "function": {
                      "name": "tap_node",
                      "arguments": "{\"node_id\":\"n3\",\"reason\":\"확인 탭\"}"
                    }
                  }]
                }
              }],
              "usage": {
                "prompt_tokens": 120,
                "completion_tokens": 30,
                "total_tokens": 150
              }
            }
        """.trimIndent()

        val parsed = OpenAiCodec.decodeResponse(bodyWithPromptTokens)
        assertEquals("call_abc", parsed.toolCall.id)
        assertEquals("tap_node", parsed.toolCall.name)
        assertEquals("""{"node_id":"n3","reason":"확인 탭"}""", parsed.toolCall.argumentsJson)
        assertEquals("버튼을 누릅니다", parsed.assistantContent)
        assertEquals(TokenUsage(120, 30, 150), parsed.usage)

        val bodyWithInputOutputTokensAndObjectArgs = """
            {
              "choices": [{
                "message": {
                  "role": "assistant",
                  "content": null,
                  "tool_calls": [{
                    "id": "call_obj",
                    "type": "function",
                    "function": {
                      "name": "back",
                      "arguments": {"reason": "이전 화면"}
                    }
                  }]
                }
              }],
              "usage": {
                "input_tokens": 40,
                "output_tokens": 10
              }
            }
        """.trimIndent()

        val parsedObj = OpenAiCodec.decodeResponse(bodyWithInputOutputTokensAndObjectArgs)
        assertNull(parsedObj.assistantContent)
        assertEquals("""{"reason":"이전 화면"}""", parsedObj.toolCall.argumentsJson)
        assertEquals(TokenUsage(40, 10, 50), parsedObj.usage)

        val bodyWithEmptyArgsAndNoUsage = """
            {
              "choices": [{
                "message": {
                  "role": "assistant",
                  "tool_calls": [{
                    "id": "call_empty",
                    "type": "function",
                    "function": {
                      "name": "back",
                      "arguments": "   "
                    }
                  }]
                }
              }]
            }
        """.trimIndent()

        val parsedEmpty = OpenAiCodec.decodeResponse(bodyWithEmptyArgsAndNoUsage)
        assertEquals("{}", parsedEmpty.toolCall.argumentsJson)
        assertNull(parsedEmpty.usage)
    }

    @Test
    fun decodeResponse_throwsLlmExceptionOnInvalidPayloads() {
        val cases = listOf(
            "not json",
            "[1,2,3]",
            """{}""",
            """{"choices":[]}""",
            """{"choices":[{"message":{"role":"assistant","content":"완료했습니다"}}]}""",
            """{"choices":[{"message":{"role":"assistant","tool_calls":[]}}]}""",
            """{"choices":[{"message":{"tool_calls":[{"id":" ","function":{"name":"back","arguments":"{}"}}]}}]}""",
            """{"choices":[{"message":{"tool_calls":[{"id":"c1"}]}}]}""",
            """{"choices":[{"message":{"tool_calls":[{"id":"c1","function":{"name":" ","arguments":"{}"}}]}}]}""",
            """{"choices":[{"message":{"tool_calls":[{"id":"c1","function":{"name":"back","arguments":"{invalid"}}]}}]}""",
            """{"choices":[{"message":{"tool_calls":[{"id":"c1","function":{"name":"back","arguments":"[1,2]"}}]}}]}""",
            """{"choices":[{"message":{"tool_calls":[{"id":"c1","function":{"name":"back","arguments":123}}]}}]}""",
        )

        for (payload in cases) {
            assertThrowsLlmException { OpenAiCodec.decodeResponse(payload) }
        }
    }

    @Test
    fun buildChatCompletionsUrl_normalizesAndRejectsBlank() {
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            OpenAiCodec.buildChatCompletionsUrl("https://api.openai.com/v1"),
        )
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            OpenAiCodec.buildChatCompletionsUrl("https://api.openai.com/v1///"),
        )
        assertEquals(
            "https://example.com/custom/chat/completions",
            OpenAiCodec.buildChatCompletionsUrl("  https://example.com/custom/chat/completions/  "),
        )
        assertThrowsLlmException { OpenAiCodec.buildChatCompletionsUrl("   ") }
    }

    @Test
    fun validateConfig_andOpenAiClient_rejectMissingFields() = runTest {
        assertThrowsLlmException { OpenAiCodec.validateConfig(validConfig(apiKey = "")) }
        assertThrowsLlmException { OpenAiCodec.validateConfig(validConfig(baseUrl = "  ")) }
        assertThrowsLlmException { OpenAiCodec.validateConfig(validConfig(model = "")) }

        val client = OpenAiClient(
            config = validConfig(apiKey = ""),
            httpClient = fakeHttpClient(200, "{}"),
        )
        var thrown: LlmException? = null
        try {
            client.send(listOf(ChatMessage.User("hello")))
        } catch (e: LlmException) {
            thrown = e
        }
        assertTrue(thrown != null)
    }

    @Test
    fun openAiClient_send_handlesSuccessHttpErrorAndInvalidUrl() = runTest {
        val responseJson = """
            {
              "choices": [{
                "message": {
                  "role": "assistant",
                  "content": null,
                  "tool_calls": [{
                    "id": "call_ok",
                    "type": "function",
                    "function": {
                      "name": "finish",
                      "arguments": "{\"summary\":\"완료\",\"reason\":\"끝\"}"
                    }
                  }]
                }
              }],
              "usage": {"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15}
            }
        """.trimIndent()

        var capturedAuth: String? = null
        var capturedUrl: String? = null
        val successClient = OpenAiClient(
            config = validConfig(baseUrl = "https://api.openai.com/v1/"),
            httpClient = fakeHttpClient(200, responseJson) { req ->
                capturedAuth = req.header("Authorization")
                capturedUrl = req.url.toString()
            },
        )
        val result = successClient.send(listOf(ChatMessage.User("끝내줘")))
        assertEquals("Bearer sk-test", capturedAuth)
        assertEquals("https://api.openai.com/v1/chat/completions", capturedUrl)
        assertEquals("finish", result.toolCall.name)
        assertEquals(TokenUsage(10, 5, 15), result.usage)

        val errorClient = OpenAiClient(
            config = validConfig(),
            httpClient = fakeHttpClient(500, "internal server error"),
        )
        var httpError: LlmException? = null
        try {
            errorClient.send(listOf(ChatMessage.User("실패 테스트")))
        } catch (e: LlmException) {
            httpError = e
        }
        assertTrue(httpError?.message?.contains("HTTP 500") == true)

        val invalidUrlClient = OpenAiClient(
            config = validConfig(baseUrl = "not-a-valid-url"),
            httpClient = fakeHttpClient(200, responseJson),
        )
        var urlError: LlmException? = null
        try {
            invalidUrlClient.send(listOf(ChatMessage.User("URL 테스트")))
        } catch (e: LlmException) {
            urlError = e
        }
        assertTrue(urlError != null)
    }
}
