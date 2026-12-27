package com.mystar.agent.tool

import com.mystar.agent.service.AccessibilityConnection
import com.mystar.agent.service.AgentAccessibilityService
import com.mystar.agent.tree.NodeBounds
import com.mystar.agent.tree.NodeTarget
import com.mystar.agent.tree.ScreenSnapshot
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject

data class SwipePoints(
    val startX: Int,
    val startY: Int,
    val endX: Int,
    val endY: Int,
)

/**
 * 도구를 실행하는 stateless ToolRunner 구현체.
 * 노드 좌표 조회는 core가 매 라운드 넘겨주는 최신 ScreenSnapshot에서만 수행한다.
 * 접근성 서비스 끊김(AccessibilityDisconnectedException)은 삼키지 않고 core로 전파한다.
 */
class DeviceToolRunner(
    private val connection: AccessibilityConnection<AgentAccessibilityService>,
    private val hitlPrompter: HitlPrompter,
    private val waitDurationMs: Long = DEFAULT_WAIT_DURATION_MS,
) : ToolRunner {

    init {
        require(waitDurationMs >= 0L) { "waitDurationMs는 0 이상이어야 합니다: $waitDurationMs" }
    }

    override suspend fun execute(
        name: String,
        argumentsJson: String,
        snapshot: ScreenSnapshot,
    ): ToolResult {
        if (ToolSchemas.findByName(name) == null) {
            return ToolResult.Failed("알 수 없는 도구: $name")
        }
        val args = when (val parsed = ToolArgParser.parseObject(argumentsJson)) {
            is ArgsParseResult.Ok -> parsed.args
            is ArgsParseResult.Error -> return ToolResult.Failed(parsed.message)
        }
        return when (name) {
            "open_app" -> executeOpenApp(args)
            "tap_node" -> executeTapNode(args, snapshot)
            "input_text" -> executeInputText(args, snapshot)
            "back" -> executeBack()
            "scroll" -> executeScroll(args, snapshot)
            "set_slider" -> executeSetSlider(args, snapshot)
            "wait" -> executeWait()
            "ask_user" -> executeAskUser(args)
            "finish" -> executeFinish(args)
            else -> ToolResult.Failed("알 수 없는 도구: $name")
        }
    }

    private fun executeOpenApp(args: JsonObject): ToolResult {
        val packageName = ToolArgParser.requireString(args, "package")
            ?: return ToolResult.Failed("package 인자 필요")
        val service = connection.requireService()
        return if (service.launchApp(packageName)) {
            ToolResult.Success("앱 실행: $packageName", expectedPackage = packageName)
        } else {
            ToolResult.Failed("앱 실행 실패: $packageName")
        }
    }

    private fun executeTapNode(args: JsonObject, snapshot: ScreenSnapshot): ToolResult {
        val rawId = ToolArgParser.requireString(args, "node_id")
            ?: return ToolResult.Failed("node_id 인자 필요")
        val id = ToolArgParser.parseNodeId(rawId)
            ?: return ToolResult.Failed("유효하지 않은 node_id: $rawId")
        val target = snapshot.nodes[id]
            ?: return ToolResult.Failed("tap_node(n$id) 실패: 현재 스냅샷에 존재하지 않는 노드")
        val service = connection.requireService()
        val described = describeNode(target)
        return if (service.dispatchTap(target.bounds.centerX, target.bounds.centerY)) {
            ToolResult.Success("tap_node($described) OK")
        } else {
            ToolResult.Failed("tap_node($described) 실패 (제스처 실패)")
        }
    }

    private fun executeInputText(args: JsonObject, snapshot: ScreenSnapshot): ToolResult {
        val text = ToolArgParser.requireString(args, "text")
            ?: return ToolResult.Failed("text 인자 필요")
        val rawId = ToolArgParser.requireString(args, "node_id")
            ?: return ToolResult.Failed("node_id 인자 필요")
        val id = ToolArgParser.parseNodeId(rawId)
            ?: return ToolResult.Failed("유효하지 않은 node_id: $rawId")
        val target = snapshot.nodes[id]
            ?: return ToolResult.Failed("input_text(n$id) 실패: 현재 스냅샷에 존재하지 않는 노드")
        val service = connection.requireService()
        return if (service.inputTextAt(target.bounds.centerX, target.bounds.centerY, text)) {
            ToolResult.Success("input_text(n$id) OK")
        } else {
            ToolResult.Failed("input_text(n$id) 실패")
        }
    }

    private fun executeBack(): ToolResult {
        val service = connection.requireService()
        return if (service.performBack()) {
            ToolResult.Success("back OK")
        } else {
            ToolResult.Failed("back 실패")
        }
    }

    private fun executeScroll(args: JsonObject, snapshot: ScreenSnapshot): ToolResult {
        val direction = ToolArgParser.requireString(args, "direction")?.lowercase()
            ?: return ToolResult.Failed("direction 인자 필요")
        if (direction !in ToolSchemas.validDirections) {
            return ToolResult.Failed("direction은 up/down/left/right만 가능: $direction")
        }

        val rawId = ToolArgParser.optionalString(args, "node_id")
        val targetBounds: NodeBounds
        val label: String
        if (rawId != null) {
            val id = ToolArgParser.parseNodeId(rawId)
                ?: return ToolResult.Failed("유효하지 않은 node_id: $rawId")
            val target = snapshot.nodes[id]
                ?: return ToolResult.Failed("scroll(n$id, $direction) 실패: 현재 스냅샷에 존재하지 않는 노드")
            targetBounds = target.bounds
            label = "n$id"
        } else {
            val dm = connection.requireService().displayMetrics
            targetBounds = NodeBounds(0, 0, dm.widthPixels, dm.heightPixels)
            label = "screen"
        }

        val service = connection.requireService()
        val swipe = computeSwipePoints(targetBounds, direction)
        return if (service.dispatchSwipe(swipe.startX, swipe.startY, swipe.endX, swipe.endY)) {
            ToolResult.Success("scroll($label, $direction) OK")
        } else {
            ToolResult.Failed("scroll($label, $direction) 실패")
        }
    }

    private fun executeSetSlider(args: JsonObject, snapshot: ScreenSnapshot): ToolResult {
        val rawId = ToolArgParser.requireString(args, "node_id")
            ?: return ToolResult.Failed("node_id 인자 필요")
        val id = ToolArgParser.parseNodeId(rawId)
            ?: return ToolResult.Failed("유효하지 않은 node_id: $rawId")
        val percent = ToolArgParser.requireFloat(args, "percent")
            ?: return ToolResult.Failed("percent 인자 필요 (0~100 숫자)")
        if (percent !in 0f..100f) {
            return ToolResult.Failed("percent는 0~100 범위만 가능: $percent")
        }
        val target = snapshot.nodes[id]
            ?: return ToolResult.Failed("set_slider(n$id) 실패: 현재 스냅샷에 존재하지 않는 노드")
        val preferredValue = target.rangeInfo?.let { info ->
            info.min + (info.max - info.min) * (percent / 100f)
        }
        val service = connection.requireService()
        val described = describeNode(target)
        val ok = service.setSliderProgress(
            left = target.bounds.left,
            top = target.bounds.top,
            right = target.bounds.right,
            bottom = target.bounds.bottom,
            percent = percent,
            preferredValue = preferredValue,
        )
        return if (ok) {
            ToolResult.Success("set_slider($described, ${percent.toInt()}%) OK")
        } else {
            ToolResult.Failed("set_slider($described, ${percent.toInt()}%) 실패 (ACTION_SET_PROGRESS 불가)")
        }
    }

    private suspend fun executeWait(): ToolResult {
        delay(waitDurationMs)
        return ToolResult.Success("wait(${waitDurationMs}ms) OK")
    }

    private suspend fun executeAskUser(args: JsonObject): ToolResult {
        val question = ToolArgParser.requireString(args, "question")
            ?: return ToolResult.Failed("question 인자 필요")
        return when (val answer = hitlPrompter.ask(question)) {
            is AskUserAnswer.Success -> ToolResult.Success(
                output = "ask_user answer=${answer.reason}",
            )
            is AskUserAnswer.Failed -> when (answer.reason) {
                HitlFailReason.REJECTED -> ToolResult.Failed(
                    "ask_user answer=rejected: 사용자가 승인하지 않았습니다. tap_node하지 말고 finish로 종료하라.",
                )
                HitlFailReason.TIMEOUT -> ToolResult.Failed(
                    "ask_user 실패: 응답 시간이 초과되었습니다. finish로 알리거나 안전하게 중단하라.",
                )
                HitlFailReason.CANCELLED -> ToolResult.Stop(
                    output = "ask_user 실패: 사용자가 작업을 중단했습니다.",
                    reason = StopReason.Aborted("ask_user cancelled"),
                )
            }
        }
    }

    private fun executeFinish(args: JsonObject): ToolResult {
        val summary = ToolArgParser.optionalString(args, "summary") ?: DEFAULT_FINISH_SUMMARY
        return ToolResult.Stop(
            output = "finish: $summary",
            reason = StopReason.Finished(summary),
        )
    }

    private fun describeNode(target: NodeTarget): String =
        if (target.label.isEmpty()) "n${target.id}" else "n${target.id} \"${target.label}\""

    companion object {
        const val DEFAULT_FINISH_SUMMARY = "작업을 마쳤습니다."
        const val DEFAULT_WAIT_DURATION_MS = 3_000L
        private const val SWIPE_HALF_FRACTION = 0.30

        fun computeSwipePoints(bounds: NodeBounds, direction: String): SwipePoints {
            val cx = bounds.centerX
            val cy = bounds.centerY
            val dx = (bounds.width * SWIPE_HALF_FRACTION).toInt().coerceAtLeast(1)
            val dy = (bounds.height * SWIPE_HALF_FRACTION).toInt().coerceAtLeast(1)
            return when (direction) {
                "down" -> SwipePoints(cx, cy + dy, cx, cy - dy)
                "up" -> SwipePoints(cx, cy - dy, cx, cy + dy)
                "right" -> SwipePoints(cx + dx, cy, cx - dx, cy)
                "left" -> SwipePoints(cx - dx, cy, cx + dx, cy)
                else -> throw IllegalArgumentException("지원하지 않는 스크롤 방향: $direction")
            }
        }
    }
}
