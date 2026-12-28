package com.mystar.agent.llm

import com.mystar.agent.tool.ToolSchemas
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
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
    fun encodeRequestJson_serializesAllFourChatMessageVariantsAndReasoningItem() {
        val messages = listOf(
            ChatMessage.System("시스템 지침"),
            ChatMessage.User("목표: 설정 열기"),
            ChatMessage.Assistant(
                content = "설정을 열겠습니다.",
                toolCallId = "call_1",
                toolName = "open_app",
                argumentsJson = """{"package":"com.android.settings","reason":"설정 열기"}""",
                reasoningItem = ReasoningItem(
                    id = "rs_123",
                    encryptedContent = "enc_payload_abc",
                ),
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
                reasoningItem = null,
            ),
        )

        val root = OpenAiCodec.encodeRequestJson(validConfig(), messages)
        assertFalse(root.containsKey("messages"))
        val encodedInput = root["input"]!!.jsonArray
        assertEquals(7, encodedInput.size)

        val systemMsg = encodedInput[0].jsonObject
        assertEquals("system", systemMsg["role"]!!.jsonPrimitive.content)
        assertEquals("시스템 지침", systemMsg["content"]!!.jsonPrimitive.content)

        val userMsg = encodedInput[1].jsonObject
        assertEquals("user", userMsg["role"]!!.jsonPrimitive.content)
        assertEquals("목표: 설정 열기", userMsg["content"]!!.jsonPrimitive.content)

        val reasoningItem = encodedInput[2].jsonObject
        assertEquals("reasoning", reasoningItem["type"]!!.jsonPrimitive.content)
        assertEquals("rs_123", reasoningItem["id"]!!.jsonPrimitive.content)
        assertEquals(0, reasoningItem["summary"]!!.jsonArray.size)
        assertEquals("enc_payload_abc", reasoningItem["encrypted_content"]!!.jsonPrimitive.content)

        val assistantText = encodedInput[3].jsonObject
        assertEquals("assistant", assistantText["role"]!!.jsonPrimitive.content)
        assertEquals("설정을 열겠습니다.", assistantText["content"]!!.jsonPrimitive.content)

        val toolCall1 = encodedInput[4].jsonObject
        assertEquals("function_call", toolCall1["type"]!!.jsonPrimitive.content)
        assertEquals("call_1", toolCall1["call_id"]!!.jsonPrimitive.content)
        assertEquals("open_app", toolCall1["name"]!!.jsonPrimitive.content)
        assertEquals(
            """{"package":"com.android.settings","reason":"설정 열기"}""",
            toolCall1["arguments"]!!.jsonPrimitive.content,
        )

        val toolResult = encodedInput[5].jsonObject
        assertEquals("function_call_output", toolResult["type"]!!.jsonPrimitive.content)
        assertEquals("call_1", toolResult["call_id"]!!.jsonPrimitive.content)
        assertEquals("open_app OK", toolResult["output"]!!.jsonPrimitive.content)

        val toolCall2 = encodedInput[6].jsonObject
        assertEquals("function_call", toolCall2["type"]!!.jsonPrimitive.content)
        assertEquals("call_2", toolCall2["call_id"]!!.jsonPrimitive.content)
        assertEquals("back", toolCall2["name"]!!.jsonPrimitive.content)
        assertEquals("""{"reason":"뒤로"}""", toolCall2["arguments"]!!.jsonPrimitive.content)
    }

    @Test
    fun encodeRequestJson_includesAllNineFlattenedToolsAndResponsesDefaults() {
        val root = OpenAiCodec.encodeRequestJson(
            config = validConfig(reasoningEffort = "none", temperature = 0.2),
            messages = listOf(ChatMessage.User("테스트")),
            tools = ToolSchemas.definitions,
        )

        assertEquals("gpt-test", root["model"]!!.jsonPrimitive.content)
        assertEquals("required", root["tool_choice"]!!.jsonPrimitive.content)
        assertFalse(root["parallel_tool_calls"]!!.jsonPrimitive.boolean)
        assertFalse(root["store"]!!.jsonPrimitive.boolean)
        assertEquals("none", root["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertEquals(0.2, root["temperature"]!!.jsonPrimitive.double, 0.0001)
        assertFalse(root.containsKey("include"))
        assertFalse(root.containsKey("reasoning_effort"))

        val tools = root["tools"]!!.jsonArray
        assertEquals(9, tools.size)
        val names = tools.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertEquals(
            listOf("open_app", "tap_node", "input_text", "back", "scroll", "set_slider", "wait", "ask_user", "finish"),
            names,
        )
        assertTrue(tools.all { it.jsonObject["type"]!!.jsonPrimitive.content == "function" })
        assertTrue(tools.all { !it.jsonObject["strict"]!!.jsonPrimitive.boolean })
        assertTrue(tools.none { it.jsonObject.containsKey("function") })

        val byName = tools.associateBy {
            it.jsonObject["name"]!!.jsonPrimitive.content
        }
        for ((toolName, toolElement) in byName) {
            val params = toolElement.jsonObject["parameters"]!!.jsonObject
            assertEquals(
                "도구 $toolName properties 마지막 키는 reason이어야 함",
                "reason",
                params["properties"]!!.jsonObject.keys.last(),
            )
            assertEquals(
                "도구 $toolName required 마지막 키는 reason이어야 함",
                "reason",
                params["required"]!!.jsonArray.last().jsonPrimitive.content,
            )
        }

        val openAppParams = byName["open_app"]!!.jsonObject["parameters"]!!.jsonObject
        assertEquals("object", openAppParams["type"]!!.jsonPrimitive.content)
        assertEquals("false", openAppParams["additionalProperties"]!!.jsonPrimitive.content)
        assertTrue("package" in openAppParams["properties"]!!.jsonObject)
        assertEquals(
            listOf("package", "reason"),
            openAppParams["required"]!!.jsonArray.map { it.jsonPrimitive.content },
        )

        val scrollParams = byName["scroll"]!!.jsonObject["parameters"]!!.jsonObject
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
    fun encodeRequestJson_handlesReasoningEffortTemperatureAndIncludeRules() {
        val withNone = OpenAiCodec.encodeRequestJson(
            config = validConfig(reasoningEffort = "  NONE  ", temperature = 0.0),
            messages = emptyList(),
        )
        assertEquals("none", withNone["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertEquals(0.0, withNone["temperature"]!!.jsonPrimitive.double, 0.0001)
        assertFalse(withNone.containsKey("include"))

        val withLow = OpenAiCodec.encodeRequestJson(
            config = validConfig(reasoningEffort = "low", temperature = 0.0),
            messages = emptyList(),
        )
        assertEquals("low", withLow["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertFalse(withLow.containsKey("temperature"))
        assertEquals(
            listOf("reasoning.encrypted_content"),
            withLow["include"]!!.jsonArray.map { it.jsonPrimitive.content },
        )

        val withMedium = OpenAiCodec.encodeRequestJson(
            config = validConfig(reasoningEffort = "  medium  ", temperature = 0.2),
            messages = emptyList(),
        )
        assertEquals("medium", withMedium["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertFalse(withMedium.containsKey("temperature"))
        assertEquals(
            listOf("reasoning.encrypted_content"),
            withMedium["include"]!!.jsonArray.map { it.jsonPrimitive.content },
        )

        val withHigh = OpenAiCodec.encodeRequestJson(
            config = validConfig(reasoningEffort = "HIGH", temperature = 0.0),
            messages = emptyList(),
        )
        assertEquals("high", withHigh["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertFalse(withHigh.containsKey("temperature"))
        assertEquals(
            listOf("reasoning.encrypted_content"),
            withHigh["include"]!!.jsonArray.map { it.jsonPrimitive.content },
        )

        val withNull = OpenAiCodec.encodeRequestJson(
            config = validConfig(reasoningEffort = null, temperature = 0.0),
            messages = emptyList(),
        )
        assertFalse(withNull.containsKey("reasoning"))
        assertFalse(withNull.containsKey("temperature"))
        assertFalse(withNull.containsKey("include"))

        val withBlank = OpenAiCodec.encodeRequestJson(
            config = validConfig(reasoningEffort = "   ", temperature = 0.0),
            messages = emptyList(),
        )
        assertFalse(withBlank.containsKey("reasoning"))
        assertFalse(withBlank.containsKey("temperature"))
        assertFalse(withBlank.containsKey("include"))
    }

    @Test
    fun decodeResponse_parsesFunctionCallReasoningMessageAndUsageVariants() {
        val bodyWithReasoningAndMessage = """
            {
              "id": "resp_1",
              "status": "completed",
              "error": null,
              "output": [
                {
                  "type": "reasoning",
                  "id": "rs_001",
                  "summary": [],
                  "encrypted_content": "gAAAAAB_encrypted"
                },
                {
                  "type": "message",
                  "role": "assistant",
                  "content": [
                    {"type": "output_text", "text": "버튼을 누릅니다"}
                  ]
                },
                {
                  "type": "function_call",
                  "id": "fc_001",
                  "call_id": "call_abc",
                  "name": "tap_node",
                  "arguments": "{\"node_id\":\"n3\",\"reason\":\"확인 탭\"}"
                }
              ],
              "usage": {
                "input_tokens": 120,
                "output_tokens": 55,
                "output_tokens_details": {
                  "reasoning_tokens": 25
                },
                "total_tokens": 175
              }
            }
        """.trimIndent()

        val parsed = OpenAiCodec.decodeResponse(bodyWithReasoningAndMessage)
        assertEquals("call_abc", parsed.toolCall.id)
        assertEquals("tap_node", parsed.toolCall.name)
        assertEquals("""{"node_id":"n3","reason":"확인 탭"}""", parsed.toolCall.argumentsJson)
        assertEquals("버튼을 누릅니다", parsed.assistantContent)
        assertEquals(ReasoningItem(id = "rs_001", encryptedContent = "gAAAAAB_encrypted"), parsed.reasoningItem)
        assertEquals(TokenUsage(120, 55, 175, reasoningTokens = 25), parsed.usage)

        val bodyWithObjectArgsAndFallbackUsage = """
            {
              "status": "completed",
              "output": [
                {
                  "type": "function_call",
                  "call_id": "call_obj",
                  "name": "back",
                  "arguments": {"reason": "이전 화면"}
                }
              ],
              "usage": {
                "prompt_tokens": 40,
                "completion_tokens": 10
              }
            }
        """.trimIndent()

        val parsedObj = OpenAiCodec.decodeResponse(bodyWithObjectArgsAndFallbackUsage)
        assertNull(parsedObj.assistantContent)
        assertNull(parsedObj.reasoningItem)
        assertEquals("""{"reason":"이전 화면"}""", parsedObj.toolCall.argumentsJson)
        assertEquals(TokenUsage(40, 10, 50, reasoningTokens = null), parsedObj.usage)

        val bodyWithEmptyArgsAndNoUsage = """
            {
              "output": [
                {
                  "type": "function_call",
                  "call_id": "call_empty",
                  "name": "back",
                  "arguments": "   "
                }
              ]
            }
        """.trimIndent()

        val parsedEmpty = OpenAiCodec.decodeResponse(bodyWithEmptyArgsAndNoUsage)
        assertEquals("{}", parsedEmpty.toolCall.argumentsJson)
        assertNull(parsedEmpty.usage)
        assertNull(parsedEmpty.reasoningItem)
    }

    @Test
    fun decodeResponse_throwsLlmExceptionOnInvalidPayloads() {
        val cases = listOf(
            "not json",
            "[1,2,3]",
            """{}""",
            """{"error":{"message":"bad request"},"output":[]}""",
            """{"status":"failed","output":[]}""",
            """{"output":[]}""",
            """{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"output":[{"type":"reasoning","id":"rs_1"}]}""",
            """{"output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"완료했습니다"}]}]}""",
            """{"output":[{"type":"function_call","call_id":" ","name":"back","arguments":"{}"}]}""",
            """{"output":[{"type":"function_call","call_id":"c1","name":" ","arguments":"{}"}]}""",
            """{"output":[{"type":"function_call","call_id":"c1","name":"back","arguments":"{invalid"}]}""",
            """{"output":[{"type":"function_call","call_id":"c1","name":"back","arguments":"[1,2]"}]}""",
            """{"output":[{"type":"function_call","call_id":"c1","name":"back","arguments":123}]}""",
        )

        for (payload in cases) {
            assertThrowsLlmException { OpenAiCodec.decodeResponse(payload) }
        }
    }

    @Test
    fun buildResponsesUrl_normalizesAndRejectsBlank() {
        assertEquals(
            "https://api.openai.com/v1/responses",
            OpenAiCodec.buildResponsesUrl("https://api.openai.com/v1"),
        )
        assertEquals(
            "https://api.openai.com/v1/responses",
            OpenAiCodec.buildResponsesUrl("https://api.openai.com/v1///"),
        )
        assertEquals(
            "https://example.com/custom/responses",
            OpenAiCodec.buildResponsesUrl("  https://example.com/custom/responses/  "),
        )
        assertThrowsLlmException { OpenAiCodec.buildResponsesUrl("   ") }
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
              "id": "resp_ok",
              "status": "completed",
              "output": [
                {
                  "type": "function_call",
                  "call_id": "call_ok",
                  "name": "finish",
                  "arguments": "{\"summary\":\"완료\",\"reason\":\"끝\"}"
                }
              ],
              "usage": {
                "input_tokens": 10,
                "output_tokens": 5,
                "output_tokens_details": {"reasoning_tokens": 2},
                "total_tokens": 15
              }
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
        assertEquals("https://api.openai.com/v1/responses", capturedUrl)
        assertEquals("finish", result.toolCall.name)
        assertEquals(TokenUsage(10, 5, 15, reasoningTokens = 2), result.usage)

        val longErrorBody = "E".repeat(320) + "_TAIL_MARKER"
        val errorClient = OpenAiClient(
            config = validConfig(),
            httpClient = fakeHttpClient(500, longErrorBody),
        )
        var httpError: LlmException? = null
        try {
            errorClient.send(listOf(ChatMessage.User("실패 테스트")))
        } catch (e: LlmException) {
            httpError = e
        }
        assertTrue(httpError?.message?.contains("HTTP 500") == true)
        assertTrue(httpError?.message?.contains("_TAIL_MARKER") == true)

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

    @Test
    fun openAiClient_send_appliesReasoningEffortOverrideAndTemperatureRule() = runTest {
        val responseJson = """
            {
              "status": "completed",
              "output": [
                {
                  "type": "function_call",
                  "call_id": "call_ok",
                  "name": "finish",
                  "arguments": "{\"summary\":\"완료\",\"reason\":\"끝\"}"
                }
              ]
            }
        """.trimIndent()

        val bodies = mutableListOf<String>()
        val client = OpenAiClient(
            config = validConfig(reasoningEffort = "none", temperature = 0.0),
            httpClient = fakeHttpClient(200, responseJson) { req ->
                val buffer = okio.Buffer()
                req.body?.writeTo(buffer)
                bodies.add(buffer.readUtf8())
            },
        )

        client.send(listOf(ChatMessage.User("기본")))
        client.send(listOf(ChatMessage.User("추론")), reasoningEffortOverride = "medium")

        val defaultPayload = Json.parseToJsonElement(bodies[0]).jsonObject
        assertEquals("none", defaultPayload["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertTrue(defaultPayload.containsKey("temperature"))
        assertFalse(defaultPayload.containsKey("include"))

        val overridePayload = Json.parseToJsonElement(bodies[1]).jsonObject
        assertEquals("medium", overridePayload["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertFalse(overridePayload.containsKey("temperature"))
        assertEquals(
            listOf("reasoning.encrypted_content"),
            overridePayload["include"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }
}
