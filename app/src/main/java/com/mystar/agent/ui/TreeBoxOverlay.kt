package com.mystar.agent.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import com.mystar.agent.core.AgentRunLogger
import com.mystar.agent.service.AccessibilityConnection
import com.mystar.agent.service.AgentAccessibilityService
import com.mystar.agent.tree.NodeKind
import com.mystar.agent.tree.NodeTarget
import com.mystar.agent.tree.ScreenSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 디버그 오버레이: [ScreenSnapshot.nodes] 바운딩 박스와 플로팅 `덤프` / `Finish` 버튼을 표시한다.
 * HITL 오버레이 표시 중에는 [setTemporarilyHidden]으로 3개 뷰를 함께 숨기고 복원한다.
 */
class TreeBoxOverlay(
    context: Context,
    private val connection: AccessibilityConnection<AgentAccessibilityService>,
    scope: CoroutineScope,
    private val onDumpClick: () -> Unit,
    private val onFinishClick: () -> Unit,
    private val onLog: (String) -> Unit = {},
) : AgentRunLogger, OverlayVisibilityController {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _enabled = MutableStateFlow(prefs.getBoolean(KEY_OVERLAY_ENABLED, false))
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    @Volatile
    private var temporarilyHidden = false

    @Volatile
    private var latestSnapshot: ScreenSnapshot? = null

    private var attachedService: AgentAccessibilityService? = null
    private var overlayView: OverlayView? = null
    private var dumpButton: Button? = null
    private var finishButton: Button? = null

    init {
        scope.launch {
            connection.service.collect { service ->
                runOnMain {
                    syncWithState(service)
                }
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        if (_enabled.value == enabled) return
        _enabled.value = enabled
        prefs.edit().putBoolean(KEY_OVERLAY_ENABLED, enabled).apply()
        runOnMain {
            syncWithState(connection.currentOrNull())
        }
        onLog(if (enabled) "오버레이 표시됨 (덤프 / Finish / 박스)" else "오버레이 숨김")
    }

    fun updateSnapshot(snapshot: ScreenSnapshot) {
        latestSnapshot = snapshot
        runOnMain {
            overlayView?.setNodes(snapshot.nodes.values)
        }
    }

    override fun onScreenRefreshed(round: Int, snapshot: ScreenSnapshot) {
        updateSnapshot(snapshot)
    }

    override fun setTemporarilyHidden(hidden: Boolean) {
        temporarilyHidden = hidden
        runOnMain {
            applyVisibility()
        }
    }

    private fun syncWithState(service: AgentAccessibilityService?) {
        if (service == null || !_enabled.value) {
            removeViews()
            return
        }
        if (attachedService !== service) {
            removeViews()
            attachViews(service)
        } else {
            applyVisibility()
            latestSnapshot?.let { overlayView?.setNodes(it.nodes.values) }
        }
    }

    private fun attachViews(service: AgentAccessibilityService) {
        val wm = service.overlayWindowManager
        val dm = service.displayMetrics

        val boxView = OverlayView(service).apply {
            latestSnapshot?.let { setNodes(it.nodes.values) }
        }
        val boxParams = WindowManager.LayoutParams(
            dm.widthPixels,
            dm.heightPixels,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        val dumpBtn = Button(service).apply {
            text = "덤프"
            textSize = 12f
            setPadding(24, 12, 24, 12)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnClickListener { onDumpClick() }
        }
        val dumpParams = floatingButtonParams(yOffset = 120)

        val finishBtn = Button(service).apply {
            text = "Finish"
            textSize = 12f
            setPadding(24, 12, 24, 12)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnClickListener { onFinishClick() }
        }
        val finishParams = floatingButtonParams(yOffset = 240)

        try {
            wm.addView(boxView, boxParams)
            wm.addView(dumpBtn, dumpParams)
            wm.addView(finishBtn, finishParams)
            attachedService = service
            overlayView = boxView
            dumpButton = dumpBtn
            finishButton = finishBtn
            applyVisibility()
            Log.i(TAG, "overlay shown")
        } catch (e: Exception) {
            safeRemoveView(wm, boxView)
            safeRemoveView(wm, dumpBtn)
            safeRemoveView(wm, finishBtn)
            attachedService = null
            overlayView = null
            dumpButton = null
            finishButton = null
            onLog("오버레이 실패: ${e.message}")
            Log.e(TAG, "failed to show overlay", e)
        }
    }

    private fun removeViews() {
        val service = attachedService
        val wm = service?.overlayWindowManager
        if (wm != null) {
            safeRemoveView(wm, overlayView)
            safeRemoveView(wm, dumpButton)
            safeRemoveView(wm, finishButton)
        }
        attachedService = null
        overlayView = null
        dumpButton = null
        finishButton = null
    }

    private fun applyVisibility() {
        val visibility = if (temporarilyHidden) View.GONE else View.VISIBLE
        overlayView?.visibility = visibility
        dumpButton?.visibility = visibility
        finishButton?.visibility = visibility
    }

    private fun floatingButtonParams(yOffset: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 16
            y = yOffset
        }

    private fun safeRemoveView(wm: WindowManager, view: View?) {
        if (view == null) return
        try {
            wm.removeView(view)
        } catch (e: Exception) {
            Log.w(TAG, "failed to remove overlay view: ${e.message}")
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private class OverlayView(context: Context) : View(context) {
        private var targets: List<NodeTarget> = emptyList()
        private val reusableRect = Rect()

        private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2f)
        }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = dp(11f)
            typeface = Typeface.DEFAULT_BOLD
        }
        private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        init {
            setWillNotDraw(false)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        fun setNodes(nodes: Collection<NodeTarget>) {
            targets = nodes.sortedWith(
                compareBy<NodeTarget> { it.bounds.width * it.bounds.height }
                    .thenBy { it.id },
            )
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            for (target in targets) {
                drawTarget(canvas, target)
            }
        }

        private fun drawTarget(canvas: Canvas, target: NodeTarget) {
            val b = target.bounds
            reusableRect.set(b.left, b.top, b.right, b.bottom)
            val color = colorForKind(target.kind)
            boxPaint.color = color
            canvas.drawRect(reusableRect, boxPaint)

            val tag = "n${target.id}"
            val textWidth = labelPaint.measureText(tag)
            val pad = dp(3f)
            val textHeight = labelPaint.textSize
            val bgLeft = b.left.toFloat()
            val bgTop = (b.top - textHeight - pad * 2).coerceAtLeast(0f)
            val bgRight = bgLeft + textWidth + pad * 2
            val bgBottom = bgTop + textHeight + pad * 2

            labelBgPaint.color = Color.argb(200, Color.red(color), Color.green(color), Color.blue(color))
            canvas.drawRect(bgLeft, bgTop, bgRight, bgBottom, labelBgPaint)
            canvas.drawText(tag, bgLeft + pad, bgBottom - pad, labelPaint)
        }

        private fun colorForKind(kind: NodeKind): Int = when (kind) {
            NodeKind.TAP -> Color.parseColor("#4CAF50")
            NodeKind.EDIT -> Color.parseColor("#2196F3")
            NodeKind.SCROLL -> Color.parseColor("#FF9800")
            NodeKind.CHECK -> Color.parseColor("#9C27B0")
            NodeKind.SLIDER -> Color.parseColor("#00BCD4")
            NodeKind.GENERIC -> Color.parseColor("#B0BEC5")
        }

        private fun dp(value: Float): Float =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)
    }

    companion object {
        private const val TAG = "TreeBoxOverlay"
        private const val PREFS_NAME = "mystar_prefs"
        private const val KEY_OVERLAY_ENABLED = "overlay_enabled"
    }
}

