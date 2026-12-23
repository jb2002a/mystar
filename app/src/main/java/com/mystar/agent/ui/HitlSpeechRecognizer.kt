package com.mystar.agent.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import com.mystar.agent.tool.AskUserAnswer
import com.mystar.agent.tool.HitlSpeechParser
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * HITL 오버레이용 인앱 [SpeechRecognizer] 인스턴스(전역 싱글톤 제거).
 * Activity 전환 없이 한국어 음성을 인식하고 [HitlSpeechParser]로 거절 우선 파싱한다.
 */
class HitlSpeechRecognizer(
    context: Context,
    private val onLog: (String) -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val inProgress = AtomicBoolean(false)
    private val activeRecognizer = AtomicReference<SpeechRecognizer?>(null)

    suspend fun recognize(
        prompt: String,
        onStatus: (String) -> Unit = {},
    ): AskUserAnswer? {
        if (!inProgress.compareAndSet(false, true)) {
            onLog("HITL 음성: 이미 인식 중")
            return null
        }
        try {
            if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                onLog("HITL 음성: RECORD_AUDIO 권한 없음")
                onStatus("마이크 권한 필요 — MyStar 앱에서 허용하세요")
                return null
            }
            if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                onLog("HITL 음성: 인식 제공자 없음")
                onStatus("인식 실패")
                return null
            }

            MicForegroundService.start(appContext)
            Log.i(TAG, "FGS start, listen timeout=${SPEECH_TIMEOUT_MS}ms")
            onStatus("듣는 중…")

            val spoken = withContext(Dispatchers.Main.immediate) {
                listenOnce(prompt)
            }
            Log.i(TAG, "listenOnce done spoken=${spoken?.take(40) ?: "null"}")

            if (spoken.isNullOrBlank()) {
                onLog("HITL 음성: 결과 없음")
                onStatus("인식 실패 — 다시 말하거나 버튼으로 답하세요")
                return null
            }

            onLog("HITL 음성: $spoken")
            val parsed = HitlSpeechParser.parse(spoken)
            if (parsed == null) {
                onLog("HITL: confirm 음성 불명확 — $spoken")
                onStatus("인식 실패 — \"승인\" / \"취소\"로 다시 말하세요")
                return null
            }
            onStatus("")
            return parsed
        } finally {
            cancel()
            MicForegroundService.stop(appContext)
            inProgress.set(false)
        }
    }

    fun cancel() {
        val recognizer = activeRecognizer.getAndSet(null) ?: return
        val cleanup = Runnable {
            destroyRecognizer(recognizer)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            cleanup.run()
        } else {
            mainHandler.post(cleanup)
        }
    }

    private fun destroyRecognizer(recognizer: SpeechRecognizer) {
        Log.i(TAG, "destroyRecognizer")
        try {
            recognizer.cancel()
        } catch (_: Exception) {
        }
        try {
            recognizer.destroy()
        } catch (_: Exception) {
        }
    }

    private suspend fun listenOnce(prompt: String): String? =
        suspendCancellableCoroutine { cont ->
            val recognizer = SpeechRecognizer.createSpeechRecognizer(appContext)
            activeRecognizer.set(recognizer)
            var lastPartial: String? = null

            fun firstRecognition(bundle: Bundle?): String? =
                bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.KOREA.toLanguageTag())
                putExtra(
                    RecognizerIntent.EXTRA_PROMPT,
                    prompt.ifEmpty { "답변을 말씀해 주세요" },
                )
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(
                    RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                    SPEECH_SILENCE_MS,
                )
                putExtra(
                    RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                    SPEECH_SILENCE_MS,
                )
            }

            lateinit var timeoutRunnable: Runnable

            fun finishInternal(text: String?) {
                if (!cont.isActive) return
                mainHandler.removeCallbacks(timeoutRunnable)
                activeRecognizer.compareAndSet(recognizer, null)
                destroyRecognizer(recognizer)
                cont.resume(text)
            }

            timeoutRunnable = Runnable {
                Log.i(TAG, "timeout ${SPEECH_TIMEOUT_MS}ms lastPartial=$lastPartial")
                finishInternal(lastPartial)
            }

            cont.invokeOnCancellation {
                mainHandler.removeCallbacks(timeoutRunnable)
                activeRecognizer.compareAndSet(recognizer, null)
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    destroyRecognizer(recognizer)
                } else {
                    mainHandler.post { destroyRecognizer(recognizer) }
                }
            }

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    Log.i(TAG, "onReadyForSpeech")
                }

                override fun onBeginningOfSpeech() {
                    Log.i(TAG, "onBeginningOfSpeech")
                }

                override fun onRmsChanged(rmsdB: Float) = Unit

                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() {
                    Log.i(TAG, "onEndOfSpeech lastPartial=$lastPartial")
                    if (lastPartial != null) {
                        finishInternal(lastPartial)
                    }
                }

                override fun onError(error: Int) {
                    val message = errorMessage(error)
                    Log.e(TAG, "onError $message ($error) lastPartial=$lastPartial")
                    if (lastPartial == null) {
                        onLog("HITL 음성: 오류 — $message ($error)")
                    }
                    finishInternal(lastPartial)
                }

                override fun onResults(results: Bundle?) {
                    val finalResult = firstRecognition(results)
                    val selected = finalResult ?: lastPartial
                    Log.i(TAG, "onResults final=$finalResult selected=$selected")
                    finishInternal(selected)
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = firstRecognition(partialResults) ?: return
                    lastPartial = partial
                    Log.i(TAG, "onPartialResults $partial")
                }

                override fun onEvent(eventType: Int, params: Bundle?) {
                    Log.i(TAG, "onEvent type=$eventType")
                }
            })

            Log.i(TAG, "startListening lang=${Locale.KOREA.toLanguageTag()}")
            mainHandler.postDelayed(timeoutRunnable, SPEECH_TIMEOUT_MS)
            recognizer.startListening(intent)
        }

    private fun errorMessage(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "오디오"
        SpeechRecognizer.ERROR_CLIENT -> "클라이언트"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "권한 부족"
        SpeechRecognizer.ERROR_NETWORK -> "네트워크"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "네트워크 타임아웃"
        SpeechRecognizer.ERROR_NO_MATCH -> "인식 없음"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "인식기 사용 중"
        SpeechRecognizer.ERROR_SERVER -> "서버"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "무음"
        else -> "알 수 없음"
    }

    companion object {
        private const val TAG = "HitlStt"
        private const val SPEECH_SILENCE_MS = 3_000
        private const val SPEECH_TIMEOUT_MS = 8_000L
    }
}

