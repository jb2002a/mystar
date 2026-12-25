package com.mystar.agent.tool

import com.mystar.agent.tree.ScreenSnapshot

// 명세 DTO
data class ToolParameter(
    val name: String,
    val description: String,
    val required: Boolean = true,
    val enumValues: List<String>? = null,
)

data class ToolDefinition(
    val name: String,
    val description: String,
    // 채워야하는 파라미터(package, node id...)
    val parameters: List<ToolParameter>,
)

sealed interface ToolResult {
    val output: String
    data class Success(
        override val output: String,
        val expectedPackage: String? = null,
    ) : ToolResult
    data class Failed(override val output: String) : ToolResult
    data class Stop(override val output: String, val reason: StopReason) : ToolResult
}

sealed interface StopReason {
    data class Finished(val summary: String) : StopReason
    data class Aborted(val reason: String) : StopReason
}

interface ToolRunner {
    /** core가 최신 ScreenSnapshot을 보유하고 매번 인자로 전달 (ToolRunner는 stateless 유지). */
    suspend fun execute(name: String, argumentsJson: String, snapshot: ScreenSnapshot): ToolResult
}

/** 라운드 1 LLM 컨텍스트 1회 주입용 설치 앱 목록 계약. */
fun interface AppCatalog {
    fun buildCatalog(): String
}

enum class HitlFailReason { REJECTED, TIMEOUT, CANCELLED }

sealed interface AskUserAnswer {
    data class Success(val reason: String = "approved") : AskUserAnswer
    data class Failed(val reason: HitlFailReason) : AskUserAnswer
}


// 순환참조 방지를 위해, 인터페이스는 ui에 만들지 않고 tool에 정의됨.
interface HitlPrompter {
    /** 타임아웃은 구현체(OverlayHitlPrompter) 생성자 설정값으로 내부 관리. */
    suspend fun ask(question: String): AskUserAnswer
}
