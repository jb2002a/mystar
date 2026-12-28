package com.mystar.agent.llm

/**
 * 영구 대화 히스토리(`[System, Goal(User), Assistant/ToolResult...]`)와
 * 요청 시점의 일회성 컨텍스트(1라운드 앱 카탈로그, EPHEMERAL 화면 트리)를 관리한다.
 * 
 * 영구 대화 히스토리 : system, goal
 * 누적 히스토리 : llm_response(tool select), tool_execute_result
 * 선택적 누적 : app_catal(1st_only), current_tree(ephemeral), every_tree(accumulate)
 */
class ConversationHistory(
    goal: String,
    val mode: ScreenHistoryMode = ScreenHistoryMode.EPHEMERAL,
    private val initialAppCatalog: String? = null,
) {
    private val permanent = mutableListOf<ChatMessage>(
        SystemPrompt.systemMessage(),
        SystemPrompt.goalMessage(goal),
    )

    private var appCatalogInjected = false

    /**
     * 현재 라운드 LLM 요청용 메시지 목록을 구성한다.
     * - 앱 카탈로그는 첫 호출에서만 1회성으로 추가되고 영구 히스토리에는 남지 않는다.
     * - EPHEMERAL: 매 호출 끝에 `latestScreen`을 임시 System 메시지로 추가한다.
     * - ACCUMULATE: 첫 라운드(ToolResult 누적 전)에만 초기 화면을 임시 추가하고,
     *   이후 라운드는 직전 ToolResult 안에 저장된 화면을 그대로 사용한다.
     */
    fun buildRequestMessages(latestScreen: String): List<ChatMessage> {
        val request = ArrayList<ChatMessage>(permanent.size + 2)
        request.addAll(permanent)

        if (!appCatalogInjected) {
            appCatalogInjected = true
            if (!initialAppCatalog.isNullOrBlank()) {
                request.add(SystemPrompt.appCatalogMessage(initialAppCatalog))
            }
        }

        val shouldAppendTransientScreen = when (mode) {
            ScreenHistoryMode.EPHEMERAL -> true
            ScreenHistoryMode.ACCUMULATE -> permanent.none { it is ChatMessage.ToolResult }
        }
        if (shouldAppendTransientScreen) {
            request.add(SystemPrompt.currentScreenMessage(latestScreen))
        }

        return request
    }

    /**
     * 한 라운드의 LLM 응답과 도구 실행 결과를 영구 히스토리에 기록한다.
     * ACCUMULATE 모드에서는 `screenAfterAction`을 ToolResult 본문에 함께 저장한다.
     */
    fun appendTurn(
        response: LlmToolResponse,
        toolOutput: String,
        screenAfterAction: String,
    ) {
        val call = response.toolCall
        permanent.add(
            ChatMessage.Assistant(
                content = response.assistantContent,
                toolCallId = call.id,
                toolName = call.name,
                argumentsJson = call.argumentsJson,
                reasoningItem = response.reasoningItem,
            ),
        )
        val resultContent = when (mode) {
            ScreenHistoryMode.EPHEMERAL -> toolOutput
            ScreenHistoryMode.ACCUMULATE ->
                "$toolOutput\n\n${SystemPrompt.currentScreenBlock(screenAfterAction)}"
        }
        permanent.add(
            ChatMessage.ToolResult(
                toolCallId = call.id,
                name = call.name,
                content = resultContent,
            ),
        )
    }

    /** 현재까지 저장된 영구 히스토리의 읽기 전용 스냅샷. */
    fun permanentMessages(): List<ChatMessage> = permanent.toList()
}
