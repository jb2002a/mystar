package com.mystar.agent.ui

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.mystar.agent.core.AgentRunLogger
import com.mystar.agent.core.RunStatus
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/** UI/테스트 경계를 위한 최소 TTS 계약. */
interface TtsSpeaker {
    fun speak(text: String)
    suspend fun speakAwaitingDone(text: String)
    fun stop()
}

/**
 * finish 요약 및 HITL 질문을 한국어 TTS로 낭독한다.
 * 수명은 AppContainer가 소유한다(전역 싱글톤 없음).
 */
class TtsHelper(
    context: Context,
    private val onLog: (String) -> Unit = {},
) : TtsSpeaker, TextToSpeech.OnInitListener {
    private val appContext = context.applicationContext
    private val lock = Any()
    private var tts: TextToSpeech? = null
    private var ready = false
    private val pending = mutableListOf<String>()
    private val awaitContinuation = AtomicReference<Continuation<Unit>?>(null)
    private val awaitUtteranceId = AtomicReference<String?>(null)

    fun init() {
        synchronized(lock) {
            if (tts != null) return
            tts = TextToSpeech(appContext, this)
        }
    }

    fun shutdown() {
        clearAwaitContinuation()
        val engine = synchronized(lock) {
            val current = tts
            tts = null
            ready = false
            pending.clear()
            current
        }
        engine?.stop()
        engine?.shutdown()
    }

    override fun stop() {
        val engine = synchronized(lock) { tts }
        engine?.stop()
        clearAwaitContinuation()
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            Log.w(TAG, "TTS init failed: status=$status")
            onLog("TTS: 초기화 실패 (status=$status)")
            return
        }
        val engine = synchronized(lock) { tts } ?: return
        val langResult = engine.setLanguage(Locale.KOREA)
        val isReady = langResult != TextToSpeech.LANG_MISSING_DATA &&
            langResult != TextToSpeech.LANG_NOT_SUPPORTED
        if (!isReady) {
            synchronized(lock) { ready = false }
            Log.w(TAG, "TTS language not supported: $langResult")
            onLog("TTS: 한국어 미지원")
            return
        }
        ensureUtteranceListener(engine)
        val queued = synchronized(lock) {
            ready = true
            pending.toList().also { pending.clear() }
        }
        for (text in queued) {
            speakInternal(text)
        }
    }

    override fun speak(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val canSpeakNow = synchronized(lock) {
            if (!ready) {
                pending.add(trimmed)
                false
            } else {
                true
            }
        }
        if (canSpeakNow) {
            speakInternal(trimmed)
        }
    }

    override suspend fun speakAwaitingDone(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val engine = synchronized(lock) {
            if (!ready) null else tts
        }
        if (engine == null) {
            onLog("TTS: 미초기화 — HITL 질문 낭독 생략")
            return
        }
        suspendCancellableCoroutine { cont ->
            val utteranceId = "hitl_${System.nanoTime()}"
            awaitUtteranceId.set(utteranceId)
            awaitContinuation.set(cont)
            cont.invokeOnCancellation {
                if (awaitUtteranceId.compareAndSet(utteranceId, null)) {
                    awaitContinuation.compareAndSet(cont, null)
                    engine.stop()
                }
            }
            ensureUtteranceListener(engine)
            val result = engine.speak(trimmed, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            if (result == TextToSpeech.ERROR) {
                Log.w(TAG, "TTS speak failed")
                onLog("TTS: 낭독 실패")
                finishAwait(utteranceId)
            } else {
                onLog("TTS: $trimmed")
            }
        }
    }

    private fun speakInternal(text: String) {
        val engine = synchronized(lock) {
            if (!ready || tts == null) {
                pending.add(text)
                null
            } else {
                tts
            }
        } ?: return

        val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, FINISH_UTTERANCE_ID)
        if (result == TextToSpeech.ERROR) {
            Log.w(TAG, "TTS speak failed")
            onLog("TTS: 낭독 실패")
        } else {
            onLog("TTS: $text")
        }
    }

    private fun ensureUtteranceListener(engine: TextToSpeech) {
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) {
                finishAwait(utteranceId)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                finishAwait(utteranceId)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                finishAwait(utteranceId)
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                finishAwait(utteranceId)
            }
        })
    }

    private fun finishAwait(utteranceId: String?) {
        if (utteranceId == null || utteranceId != awaitUtteranceId.get()) return
        clearAwaitContinuation()
    }

    private fun clearAwaitContinuation() {
        awaitUtteranceId.set(null)
        awaitContinuation.getAndSet(null)?.resume(Unit)
    }

    companion object {
        private const val TAG = "AgentTts"
        private const val FINISH_UTTERANCE_ID = "finish_summary"
    }
}

/** [RunStatus.FINISH] 종료 시 비어 있지 않은 요약만 TTS로 낭독하는 [AgentRunLogger]. */
class TtsRunLogger(
    private val speaker: TtsSpeaker,
) : AgentRunLogger {
    override fun onRunFinished(status: RunStatus, summary: String?, errorMessage: String?) {
        if (status != RunStatus.FINISH) return
        val text = summary?.trim().orEmpty()
        if (text.isEmpty()) return
        speaker.speak(text)
    }
}

