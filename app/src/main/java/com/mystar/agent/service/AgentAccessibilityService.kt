package com.mystar.agent.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.round
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Android AccessibilityService 수명주기와 저수준 OS 접근(트리 루트, 제스처, 글로벌 액션,
 * 앱 실행, 텍스트 입력, 오버레이 WindowManager)만 담당하는 얇은 브리지.
 * 트리 압축, 노드 ID 맵, 도구 디스패치, ReAct 로직은 포함하지 않는다.
 */
class AgentAccessibilityService : AccessibilityService() {

    private val _lastUiEventElapsedMs = MutableStateFlow(0L)
    val lastUiEventElapsedMs: StateFlow<Long> = _lastUiEventElapsedMs.asStateFlow()

    val displayMetrics: DisplayMetrics
        get() = resources.displayMetrics

    val overlayWindowManager: WindowManager
        get() = getSystemService(WINDOW_SERVICE) as WindowManager

    override fun onServiceConnected() {
        super.onServiceConnected()
        _lastUiEventElapsedMs.value = SystemClock.elapsedRealtime()
        connectionOrNull()?.attach(this)
        Log.i(TAG, "onServiceConnected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        _lastUiEventElapsedMs.value = SystemClock.elapsedRealtime()
    }

    override fun onInterrupt() {
        Log.w(TAG, "onInterrupt")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        connectionOrNull()?.detach(this)
        Log.i(TAG, "onUnbind")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        connectionOrNull()?.detach(this)
        Log.i(TAG, "onDestroy")
        super.onDestroy()
    }

    fun activeRoot(): AccessibilityNodeInfo? = rootInActiveWindow

    fun activePackageName(): String? {
        val root = rootInActiveWindow ?: return null
        return try {
            root.packageName?.toString()
        } finally {
            root.recycle()
        }
    }

    fun dispatchTap(x: Int, y: Int, durationMs: Long = DEFAULT_TAP_DURATION_MS): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureSync(gesture)
    }

    fun dispatchSwipe(
        startX: Int,
        startY: Int,
        endX: Int,
        endY: Int,
        durationMs: Long = DEFAULT_SWIPE_DURATION_MS,
    ): Boolean {
        val path = Path().apply {
            moveTo(startX.toFloat(), startY.toFloat())
            lineTo(endX.toFloat(), endY.toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureSync(gesture)
    }

    fun performBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun performHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun launchApp(packageName: String): Boolean {
        return try {
            val intent = packageManager.getLaunchIntentForPackage(packageName) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            true
        } catch (e: Exception) {
            Log.w(TAG, "launchApp($packageName) failed: ${e.message}")
            false
        }
    }

    /**
     * 지정 좌표를 탭해 입력 포커스를 준 뒤, 현재 FOCUS_INPUT editable 노드에 ACTION_SET_TEXT를 수행한다.
     * 포커스된 editable 노드가 없으면 다른 노드를 추측하지 않고 false를 반환한다.
     */
    fun inputTextAt(x: Int, y: Int, text: String): Boolean {
        if (!dispatchTap(x, y)) return false
        if (!sleepQuietly(FOCUS_WAIT_MS)) return false

        val target = waitForFocusedEditable() ?: return false
        return try {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            trySetText(target, text)
        } finally {
            target.recycle()
        }
    }

    /**
     * 지정 bounds와 일치하는 슬라이더 노드(또는 이를 감싸는 부모 슬라이더)에 ACTION_SET_PROGRESS를 수행한다.
     */
    fun setSliderProgress(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        percent: Float,
        preferredValue: Float? = null,
    ): Boolean {
        val root = rootInActiveWindow ?: return false
        val clampedPercent = percent.coerceIn(0f, 100f)
        return try {
            val found = findSliderActionNode(root, left, top, right, bottom, depth = 0)
            val actionNode = found.actionNode ?: return false
            try {
                performSetProgress(actionNode, clampedPercent, preferredValue)
            } finally {
                if (actionNode !== root) actionNode.recycle()
            }
        } finally {
            root.recycle()
        }
    }

    private data class SliderSearchResult(
        val actionNode: AccessibilityNodeInfo?,
        val matchedBounds: Boolean,
    )

    private fun findSliderActionNode(
        node: AccessibilityNodeInfo,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        depth: Int,
    ): SliderSearchResult {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val isExactBounds = rect.left == left && rect.top == top && rect.right == right && rect.bottom == bottom
        if (isExactBounds && supportsSetProgress(node)) {
            return SliderSearchResult(actionNode = node, matchedBounds = true)
        }

        var childMatchedBounds = isExactBounds
        if (depth < MAX_SLIDER_SEARCH_DEPTH) {
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val childResult = findSliderActionNode(child, left, top, right, bottom, depth + 1)
                if (childResult.actionNode != null) {
                    if (childResult.actionNode !== child) child.recycle()
                    return childResult
                }
                child.recycle()
                if (childResult.matchedBounds) {
                    childMatchedBounds = true
                    break
                }
            }
        }

        if (childMatchedBounds && supportsSetProgress(node)) {
            return SliderSearchResult(actionNode = node, matchedBounds = true)
        }
        return SliderSearchResult(actionNode = null, matchedBounds = childMatchedBounds)
    }

    private fun supportsSetProgress(node: AccessibilityNodeInfo): Boolean =
        node.actionList.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id }

    private fun performSetProgress(
        node: AccessibilityNodeInfo,
        clampedPercent: Float,
        preferredValue: Float?,
    ): Boolean {
        val range = node.rangeInfo
        val targetValue = when {
            range != null && range.max > range.min -> {
                val raw = range.min + (range.max - range.min) * (clampedPercent / 100f)
                if (range.type == AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT) {
                    round(raw)
                } else {
                    raw
                }
            }
            preferredValue != null -> preferredValue
            else -> clampedPercent
        }
        val args = Bundle().apply {
            putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, targetValue)
        }
        return node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args)
    }

    private fun connectionOrNull(): AccessibilityConnection<AgentAccessibilityService>? {
        return (applicationContext as? AccessibilityConnectionOwner)?.accessibilityConnection
    }

    private fun waitForFocusedEditable(): AccessibilityNodeInfo? {
        repeat(EDITABLE_RETRY_COUNT) { attempt ->
            val root = rootInActiveWindow
            if (root != null) {
                try {
                    val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    if (focused != null) {
                        if (focused.isEditable) return focused
                        if (focused !== root) focused.recycle()
                    }
                } finally {
                    root.recycle()
                }
            }
            if (attempt < EDITABLE_RETRY_COUNT - 1 && !sleepQuietly(RETRY_SLEEP_MS)) return null
        }
        return null
    }

    private fun trySetText(node: AccessibilityNodeInfo, text: String): Boolean {
        repeat(SET_TEXT_RETRY_COUNT) { attempt ->
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true
            if (attempt < SET_TEXT_RETRY_COUNT - 1) {
                if (!sleepQuietly(RETRY_SLEEP_MS)) return false
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
        }
        return false
    }

    private fun dispatchGestureSync(gesture: GestureDescription): Boolean {
        val latch = CountDownLatch(1)
        val completed = AtomicBoolean(false)
        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    completed.set(true)
                    latch.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    completed.set(false)
                    latch.countDown()
                }
            },
            null,
        )
        if (!dispatched) {
            Log.w(TAG, "dispatchGesture returned false")
            return false
        }
        return try {
            val finished = latch.await(GESTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            finished && completed.get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun sleepQuietly(ms: Long): Boolean {
        return try {
            Thread.sleep(ms)
            true
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    companion object {
        private const val TAG = "AgentA11y"
        private const val DEFAULT_TAP_DURATION_MS = 100L
        private const val DEFAULT_SWIPE_DURATION_MS = 250L
        private const val GESTURE_TIMEOUT_MS = 2_000L
        private const val FOCUS_WAIT_MS = 300L
        private const val EDITABLE_RETRY_COUNT = 5
        private const val SET_TEXT_RETRY_COUNT = 3
        private const val RETRY_SLEEP_MS = 200L
        private const val MAX_SLIDER_SEARCH_DEPTH = 64
    }
}
