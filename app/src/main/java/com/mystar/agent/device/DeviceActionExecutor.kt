package com.mystar.agent.device

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ScreenNodeStore의 좌표·스크롤 참조와 AccessibilityService 제스처 API를 사용해 기기 조작을 실행한다.
 * 전역 싱글톤에 직접 의존하지 않도록 로그 전달은 생성자 콜백(onLog)과 Logcat으로만 수행한다.
 */
class DeviceActionExecutor(
    private val nodeStore: ScreenNodeStore,
    private val onLog: (String) -> Unit = {},
) {

    /**
     * 마지막 스냅샷의 nodeId 중심 좌표를 100ms 제스처로 탭한다.
     */
    fun tapNode(service: AccessibilityService, nodeId: String): Boolean {
        val id = nodeStore.normalizeId(nodeId)
        if (id.isEmpty()) {
            logWarn("tapNode: node id가 비어 있음", "tapNode: empty node id")
            return false
        }
        val named = nodeStore.describeNode(id)
        val point = nodeStore.getCoordinates(id)
        if (point == null) {
            logWarn("Node $named 없음. 먼저 덤프하세요", "tapNode: node $named not found")
            return false
        }
        val ok = performTap(service, point.x, point.y)
        if (ok) {
            logInfo("tapNode: $named at (${point.x},${point.y}) OK", "tapNode: $named at (${point.x},${point.y}) OK")
        } else {
            logWarn("tapNode: $named at (${point.x},${point.y}) 실패", "tapNode: $named at (${point.x},${point.y}) failed")
        }
        return ok
    }

    /**
     * nodeId로 입력 필드를 탭해 포커스를 맞춘 뒤 editable 노드가 확인되면 ACTION_SET_TEXT로 입력한다.
     * 포커스된 editable 노드가 없으면 오입력을 막기 위해 다른 필드를 추측하지 않고 false를 반환한다.
     */
    fun inputText(service: AccessibilityService, text: String, nodeId: String): Boolean {
        val id = nodeStore.normalizeId(nodeId)
        if (id.isEmpty()) {
            logWarn("inputText: node id가 비어 있음", "inputText: empty node id")
            return false
        }
        val point = nodeStore.getCoordinates(id)
        if (point == null) {
            logWarn("Node $id 없음. 먼저 덤프하세요", "inputText: node $id not found")
            return false
        }

        if (!performTap(service, point.x, point.y)) {
            logWarn("inputText: $id 탭 실패", "inputText: tap $id failed")
            return false
        }
        onLog("inputText: $id 탭 후 포커스 대기")
        try {
            Thread.sleep(FOCUS_WAIT_MS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }

        val target = waitForFocusedEditable(service)
        if (target == null) {
            logWarn("inputText: $id 탭 후에도 입력 필드 없음", "inputText: no editable field after tapping $id")
            return false
        }
        return try {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            val ok = trySetText(target, text)
            if (ok) {
                logInfo("inputText: $id OK (\"${sanitizeForLog(text)}\")", "inputText: $id OK")
            } else {
                logWarn("inputText: $id ACTION_SET_TEXT 실패", "inputText: ACTION_SET_TEXT failed for $id")
            }
            ok
        } finally {
            target.recycle()
        }
    }

    /**
     * scroll 마크가 있는 nodeId에 스크롤 액션을 시도하고, 실패하면 중심 기준 스와이프 제스처로 폴백한다.
     */
    fun scrollNode(service: AccessibilityService, nodeId: String, direction: String): Boolean {
        val id = nodeStore.normalizeId(nodeId)
        if (id.isEmpty()) {
            logWarn("scrollNode: node id가 비어 있음", "scrollNode: empty node id")
            return false
        }
        val dir = direction.trim().lowercase()
        if (dir != "up" && dir != "down") {
            logWarn("scrollNode: direction은 up/down만 가능 ($direction)", "scrollNode: invalid direction $direction")
            return false
        }
        val scrollNode = nodeStore.getScrollRef(id)
        if (scrollNode == null) {
            logWarn("scrollNode: $id 없음 또는 scroll 불가. 먼저 덤프하세요", "scrollNode: node $id not scrollable")
            return false
        }
        val point = nodeStore.getCoordinates(id)
        if (point == null) {
            logWarn("scrollNode: $id 좌표 없음", "scrollNode: no coords for $id")
            return false
        }

        val scrollAction = if (dir == "down") {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        var ok = scrollNode.performAction(scrollAction)
        var method = "action"
        if (!ok) {
            method = "gesture"
            ok = performScrollSwipe(service, point.x, point.y, dir)
        }
        if (ok) {
            logInfo("scrollNode: $id $dir ($method) OK", "scrollNode: $id $dir ($method) OK")
        } else {
            logWarn("scrollNode: $id $dir 실패", "scrollNode: $id $dir failed")
        }
        return ok
    }

    fun performBack(service: AccessibilityService): Boolean =
        performGlobal(service, AccessibilityService.GLOBAL_ACTION_BACK, "back", "performBack")

    fun performHome(service: AccessibilityService): Boolean =
        performGlobal(service, AccessibilityService.GLOBAL_ACTION_HOME, "home", "performHome")

    fun performRecents(service: AccessibilityService): Boolean =
        performGlobal(service, AccessibilityService.GLOBAL_ACTION_RECENTS, "recents", "performRecents")

    /**
     * 패키지명으로 런처 인텐트를 조회해 새 태스크로 앱을 실행한다.
     */
    fun openApp(context: Context, packageName: String): Result<Unit> {
        return try {
            val intent = context.packageManager.getLaunchIntentForPackage(packageName)
                ?: return Result.failure(IllegalStateException("앱을 찾을 수 없음: $packageName"))
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun performGlobal(
        service: AccessibilityService,
        action: Int,
        uiLabel: String,
        logTagLabel: String,
    ): Boolean {
        val ok = service.performGlobalAction(action)
        if (ok) {
            logInfo("$uiLabel: OK", "$logTagLabel: OK")
        } else {
            logWarn("$uiLabel: 실패", "$logTagLabel: failed")
        }
        return ok
    }

    private fun waitForFocusedEditable(service: AccessibilityService): AccessibilityNodeInfo? {
        repeat(EDITABLE_RETRY_COUNT) { attempt ->
            val root = service.rootInActiveWindow
            if (root != null) {
                try {
                    val focused = findFocusedEditText(root)
                    if (focused != null) return focused
                } finally {
                    root.recycle()
                }
            }
            if (attempt < EDITABLE_RETRY_COUNT - 1 && !sleepShort()) return null
        }
        return null
    }

    private fun findFocusedEditText(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
        if (focused.isEditable) return focused
        if (focused !== root) focused.recycle()
        return null
    }

    private fun trySetText(node: AccessibilityNodeInfo, text: String): Boolean {
        repeat(SET_TEXT_RETRY_COUNT) { attempt ->
            val args = Bundle()
            args.putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text,
            )
            if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true
            if (attempt < SET_TEXT_RETRY_COUNT - 1) {
                if (!sleepShort()) return false
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
        }
        return false
    }

    private fun sleepShort(): Boolean {
        return try {
            Thread.sleep(RETRY_SLEEP_MS)
            true
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun performTap(
        service: AccessibilityService,
        x: Int,
        y: Int,
        durationMs: Long = TAP_DURATION_MS,
    ): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureSync(service, gesture)
    }

    private fun performScrollSwipe(
        service: AccessibilityService,
        cx: Int,
        cy: Int,
        direction: String,
    ): Boolean {
        val delta = SCROLL_SWIPE_DELTA_PX
        val (startY, endY) = if (direction == "down") {
            cy + delta to cy - delta
        } else {
            cy - delta to cy + delta
        }
        val path = Path().apply {
            moveTo(cx.toFloat(), startY.toFloat())
            lineTo(cx.toFloat(), endY.toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, SCROLL_SWIPE_DURATION_MS)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureSync(service, gesture)
    }

    private fun dispatchGestureSync(
        service: AccessibilityService,
        gesture: GestureDescription,
    ): Boolean {
        val latch = CountDownLatch(1)
        val result = AtomicBoolean(false)
        val dispatched = service.dispatchGesture(
            gesture,
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    result.set(true)
                    latch.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    result.set(false)
                    latch.countDown()
                }
            },
            null,
        )
        if (!dispatched) {
            logWarn(
                "dispatchGesture: 거부됨 (권한/서비스 상태 확인)",
                "dispatchGesture returned false",
            )
            return false
        }
        return try {
            latch.await(GESTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            result.get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Log.w(TAG, "dispatchGestureSync interrupted", e)
            false
        }
    }

    private fun logInfo(uiMessage: String, logcatMessage: String) {
        onLog(uiMessage)
        Log.i(TAG, logcatMessage)
    }

    private fun logWarn(uiMessage: String, logcatMessage: String) {
        onLog(uiMessage)
        Log.w(TAG, logcatMessage)
    }

    private fun sanitizeForLog(raw: String): String =
        raw.replace('\n', ' ').replace('\r', ' ').replace('"', '\'')

    companion object {
        private const val TAG = "AgentA11y"
        private const val TAP_DURATION_MS = 100L
        private const val GESTURE_TIMEOUT_MS = 2000L
        private const val FOCUS_WAIT_MS = 300L
        private const val EDITABLE_RETRY_COUNT = 5
        private const val SET_TEXT_RETRY_COUNT = 3
        private const val RETRY_SLEEP_MS = 200L
        private const val SCROLL_SWIPE_DELTA_PX = 150
        private const val SCROLL_SWIPE_DURATION_MS = 250L
    }
}
