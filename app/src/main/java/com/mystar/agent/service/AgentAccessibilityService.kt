package com.mystar.agent.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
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
    }
}
