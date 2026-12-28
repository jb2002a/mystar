package com.mystar.agent.tool

// 순수 Kotlin 툴 명세 (OpenAI JSON Schema 직렬화는 llm/OpenAiCodec에서 일괄 처리)
object ToolSchemas {

    val validDirections: List<String> = listOf("up", "down", "left", "right")

    val definitions: List<ToolDefinition> = listOf(
        ToolDefinition(
            name = "open_app",
            description = "앱을 실행한다. 다른 앱으로 전환할 때 back 대신 이 도구를 쓴다. package는 시작 시 주입된 앱 목록의 패키지명만 사용한다.",
            parameters = listOf(
                ToolParameter(
                    name = "package",
                    description = "실행할 앱의 패키지명 (앱 목록에서 선택)",
                ),
                reasonParam(),
            ),
        ),
        ToolDefinition(
            name = "tap_node",
            description = "최신 화면 트리에 있는 node id를 탭한다. 예: n3",
            parameters = listOf(
                ToolParameter(
                    name = "node_id",
                    description = "탭할 node id (예: n3)",
                ),
                reasonParam(),
            ),
        ),
        ToolDefinition(
            name = "input_text",
            description = "node id로 입력 필드를 포커스한 뒤 텍스트를 넣는다. text는 사용자가 말한 문구 그대로. 의역·이모지·마침표 추가 금지.",
            parameters = listOf(
                ToolParameter(
                    name = "text",
                    description = "입력할 텍스트",
                ),
                ToolParameter(
                    name = "node_id",
                    description = "입력 필드의 node id",
                ),
                reasonParam(),
            ),
        ),
        ToolDefinition(
            name = "back",
            description = "시스템 뒤로가기로 현재 앱 화면을 한 단계 되돌린다. 잘못된 하위 화면·다이얼로그에서만. 메인·탭·홈처럼 최상위면 back하지 않는다.",
            parameters = listOf(
                reasonParam(),
            ),
        ),
        ToolDefinition(
            name = "scroll",
            description = "화면 또는 scroll 마크가 있는 node id 영역을 한 칸 스크롤한다. node_id를 생략하면 화면 중앙을 스와이프한다. scroll 후 node id는 새로 발급된다.",
            parameters = listOf(
                ToolParameter(
                    name = "direction",
                    description = "스크롤 방향",
                    enumValues = validDirections,
                ),
                ToolParameter(
                    name = "node_id",
                    description = "스크롤할 대상 node id (선택)",
                    required = false,
                ),
                reasonParam(),
            ),
        ),
        ToolDefinition(
            name = "set_slider",
            description = "slider 마크가 있는 node id의 슬라이더 값을 설정한다. percent(0~100)로 목표 비율을 지정한다. 예: 최소=0, 절반=50, 최대=100",
            parameters = listOf(
                ToolParameter(
                    name = "node_id",
                    description = "조절할 슬라이더의 node id (예: n11)",
                ),
                ToolParameter(
                    name = "percent",
                    description = "목표 비율 (0~100 숫자. 최소=0, 최대=100)",
                ),
                reasonParam(),
            ),
        ),
        ToolDefinition(
            name = "wait",
            description = "앱 시작·스플래시·로딩 화면처럼 UI가 아직 준비되지 않았을 때 약 3초 기다린 뒤 화면을 다시 확인한다. 연속 3회까지만 사용할 수 있다.",
            parameters = listOf(
                reasonParam(),
            ),
        ),
        ToolDefinition(
            name = "ask_user",
            description = "저장·전송·결제·신청·삭제처럼 작업을 최종 확정하는 버튼 직전에만 루프를 멈추고 사용자에게 승인/거절을 받는다. " +
                "거절 시 tap_node하지 말고 finish로 종료. " +
                "확인 후 실제 탭은 tap_node가 한다. ask_user는 finish가 아니다.",
            parameters = listOf(
                ToolParameter(
                    name = "question",
                    description = "사용자에게 읽을 한두 문장 승인 질문. 트리 원문을 넣지 않는다",
                ),
                reasonParam(),
            ),
        ),
        ToolDefinition(
            name = "finish",
            description = "목표가 완료되었음을 선언하고 작업을 종료한다. summary는 사용자에게 읽을 1~2문장 한국어. 화면·검색 결과에 실제로 있는 내용만. 비우지 않는다.",
            parameters = listOf(
                ToolParameter(
                    name = "summary",
                    description = "완료 요약 (1~2문장 한국어)",
                    required = false,
                ),
                reasonParam(),
            ),
        ),
    )

    private val byName: Map<String, ToolDefinition> = definitions.associateBy { it.name }

    fun findByName(name: String): ToolDefinition? = byName[name]

    private fun reasonParam(): ToolParameter = ToolParameter(
        name = "reason",
        description = "툴 선택의 간단한 근거를 한 문장으로 작성한다.",
    )
}
