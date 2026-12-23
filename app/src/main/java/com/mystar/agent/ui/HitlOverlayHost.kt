package com.mystar.agent.ui

import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.mystar.agent.service.AccessibilityConnection
import com.mystar.agent.service.AgentAccessibilityService
import com.mystar.agent.tool.AskUserAnswer
import com.mystar.agent.tool.HitlFailReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 다른 앱 위에 접근성 오버레이 패널을 띄우고 승인/거절 버튼 및 TTS 완료 후 자동 음성 인식으로 응답을 받는다.
 */
class HitlOverlayHost(
    private val connection: AccessibilityConnection<AgentAccessibilityService>,
    private val ttsSpeaker: TtsSpeaker,
    private val speechRecognizer: HitlSpeechRecognizer,
    private val onLog: (String) -> Unit = {},
    private val postTtsDelayMs: Long = DEFAULT_POST_TTS_DELAY_MS,
) : HitlOverlay {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var attachedService: AgentAccessibilityService? = null
    private var panelRoot: LinearLayout? = null
    private var statusView: TextView? = null

    override suspend fun prompt(question: String): AskUserAnswer =
        withContext(Dispatchers.Main.immediate) {
            val service = connection.requireService()
            val result = CompletableDeferred<AskUserAnswer>()
            var listenJob: Job? = null

            coroutineScope {
                val micButton = showPanel(
                    service = service,
                    question = question,
                    onApprove = { result.complete(AskUserAnswer.Success()) },
                    onReject = { result.complete(AskUserAnswer.Failed(HitlFailReason.REJECTED)) },
                )

                onLog("HITL: 승인 요청 — $question")

                fun launchSpeech(speakFirst: Boolean) {
                    listenJob?.cancel()
                    ttsSpeaker.stop()
                    speechRecognizer.cancel()
                    listenJob = launch {
                        if (speakFirst) {
                            ttsSpeaker.speakAwaitingDone(question)
                            delay(postTtsDelayMs)
                        }
                        val answer = speechRecognizer.recognize(
                            prompt = question,
                            onStatus = ::updateStatus,
                        )
                        if (answer != null) {
                            updateStatus("")
                            result.complete(answer)
                        }
                    }
                }

                micButton.setOnClickListener {
                    launchSpeech(speakFirst = false)
                }

                launchSpeech(speakFirst = true)

                try {
                    result.await()
                } finally {
                    listenJob?.cancel()
                    ttsSpeaker.stop()
                    speechRecognizer.cancel()
                    dismissPanel()
                }
            }
        }

    override fun dismiss() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dismissPanel()
        } else {
            mainHandler.post { dismissPanel() }
        }
    }

    private fun updateStatus(text: String) {
        val apply = Runnable {
            statusView?.text = text
            statusView?.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            apply.run()
        } else {
            mainHandler.post(apply)
        }
    }

    private fun showPanel(
        service: AgentAccessibilityService,
        question: String,
        onApprove: () -> Unit,
        onReject: () -> Unit,
    ): Button {
        dismissPanel()

        val wm = service.overlayWindowManager
        val dm = service.displayMetrics
        val pad = (16 * dm.density).toInt()

        val root = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#EE1E1E2E"))
            setPadding(pad, pad, pad, pad)
            elevation = 12f
        }

        val title = TextView(service).apply {
            text = "확인"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
        }
        root.addView(title)

        val questionView = TextView(service).apply {
            text = question
            setTextColor(Color.parseColor("#E0E0E0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(0, pad / 2, 0, pad)
        }
        root.addView(questionView)

        val status = TextView(service).apply {
            setTextColor(Color.parseColor("#FFB74D"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            visibility = View.GONE
        }
        root.addView(status)
        statusView = status

        val buttonRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }

        val micBtn = makeButton(service, "🎤") {}
        val rejectBtn = makeButton(service, "거절", onReject)
        val approveBtn = makeButton(service, "승인", onApprove)
        buttonRow.addView(micBtn)
        buttonRow.addView(rejectBtn)
        buttonRow.addView(approveBtn)
        root.addView(buttonRow)

        val params = WindowManager.LayoutParams(
            (dm.widthPixels * 0.88f).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.CENTER
        }

        wm.addView(root, params)
        attachedService = service
        panelRoot = root
        return micBtn
    }

    private fun makeButton(
        service: AgentAccessibilityService,
        label: String,
        onClick: () -> Unit,
    ): Button {
        val pad = (12 * service.displayMetrics.density).toInt()
        return Button(service).apply {
            text = label
            textSize = 14f
            setPadding(pad, pad / 2, pad, pad / 2)
            setOnClickListener { onClick() }
        }
    }

    private fun dismissPanel() {
        statusView = null
        val view = panelRoot
        val service = attachedService
        panelRoot = null
        attachedService = null
        if (view != null && service != null) {
            try {
                service.overlayWindowManager.removeView(view)
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        const val DEFAULT_POST_TTS_DELAY_MS = 400L
    }
}

