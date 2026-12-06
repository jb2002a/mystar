package com.mystar.agent

import android.content.Context
import android.util.Log
import com.mystar.agent.agent.AskUserAnswer
import com.mystar.agent.agent.AskUserKind
import com.mystar.agent.agent.AskUserPrompt
import com.mystar.agent.agent.ReactAgent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 골든셋 자동 연속 실행.
 * 목록 원본은 EvalSet(assets), 태스크별로 repeat회 연속 실행하고,
 * 런 사이에 최근 앱을 닫고 홈으로 되돌린다.
 * 실행이 실패해도 기록만 남기고 다음 런으로 넘어간다.
 *
 * MainActivity가 큐에 의해 함께 닫히므로 상태는 프로세스 싱글턴이 들고 있는다.
 */
object EvalQueueRunner {

    /** 골든셋 한 줄. [index]는 scenario_database.md 번호(1-based)로 고정. */
    data class EvalTask(
        val index: Int,
        val goal: String,
        val checked: Boolean = true,
    )

    data class QueueState(
        val running: Boolean = false,
        /** 끝난 런 수. */
        val done: Int = 0,
        val total: Int = 0,
        /** 1-based 태스크 번호. */
        val taskNo: Int = 0,
        val attempt: Int = 0,
        val repeat: Int = 0,
        val goal: String = "",
        val phase: String = "",
    )

    private const val LOG_TAG = "EvalQueue"

    /** 홈/최근 앱 전환 후 화면이 자리 잡을 때까지. */
    private const val NAV_SETTLE_MS = 1_200L
    private const val RECENTS_SETTLE_MS = 1_500L

    /** 최근 앱 화면의 전체 닫기 버튼 라벨 (기기·언어별 표기). */
    private val CLOSE_ALL_LABELS = listOf(
        "모두 닫기",
        "모두 지우기",
        "전체 닫기",
        "닫기 전체",
        "Close all",
        "Clear all",
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    private var stopRequested = false

    private val _state = MutableStateFlow(QueueState())
    val state: StateFlow<QueueState> = _state.asStateFlow()

    private val _tasks = MutableStateFlow<List<EvalTask>>(emptyList())
    val tasks: StateFlow<List<EvalTask>> = _tasks.asStateFlow()

    private val _repeatText = MutableStateFlow("3")
    val repeatText: StateFlow<String> = _repeatText.asStateFlow()

    private val _cooldownText = MutableStateFlow("5")
    val cooldownText: StateFlow<String> = _cooldownText.asStateFlow()

    fun setTaskChecked(index: Int, checked: Boolean) {
        _tasks.value = _tasks.value.map { task ->
            if (task.index == index) task.copy(checked = checked) else task
        }
    }

    fun uncheckAll() {
        _tasks.value = _tasks.value.map { it.copy(checked = false) }
    }

    /** 목록이 비어 있을 때만 원본을 채운다. 앱 시작 시 1회. */
    fun ensureLoaded(context: Context) {
        if (_tasks.value.isNotEmpty()) return
        loadFromAsset(context)
    }

    /** 체크 상태를 초기화하고 원본을 다시 읽는다. */
    fun loadFromAsset(context: Context) {
        val goals = EvalSet.load(context)
        _tasks.value = goals.mapIndexed { i, goal -> EvalTask(index = i + 1, goal = goal) }
        ServiceStatus.appendLog("큐: 골든셋 ${goals.size}개 불러옴 (${EvalSet.ASSET_PATH})")
    }

    fun setRepeatText(value: String) {
        _repeatText.value = value
    }

    fun setCooldownText(value: String) {
        _cooldownText.value = value
    }

    /** 현재 선택으로 만들어질 총 런 수. 입력이 잘못되면 0. */
    fun plannedTotal(): Int {
        val tasks = selectedTasks()
        val repeat = _repeatText.value.trim().toIntOrNull() ?: return 0
        if (repeat < 1) return 0
        return tasks.size * repeat
    }

    data class StartResult(
        val queueId: String? = null,
        val total: Int = 0,
        val error: String? = null,
    )

    /** @return 시작하지 못한 이유. 정상 시작이면 null. */
    fun start(): String? {
        val tasks = selectedTasks()
        val repeat = _repeatText.value.trim().toIntOrNull()
        if (repeat == null || repeat < 1) return "반복 횟수는 1 이상이어야 합니다"
        val cooldownS = _cooldownText.value.trim().toIntOrNull()
        if (cooldownS == null || cooldownS < 0) return "쿨다운(초)은 0 이상이어야 합니다"
        return startWith(tasks, repeat, cooldownS).error
    }

    /**
     * 외부 트리거(ADB 브로드캐스트 등) 또는 UI에서 지정한 태스크 목록으로 큐를 시작한다.
     * 성공 시 [StartResult.queueId]와 [StartResult.total]을 돌려준다.
     */
    fun startWith(
        tasks: List<EvalTask>,
        repeat: Int,
        cooldownS: Int,
        skipReset: Boolean = false,
    ): StartResult {
        if (_state.value.running) return StartResult(error = "큐가 이미 실행 중입니다")
        if (tasks.isEmpty()) return StartResult(error = "선택된 태스크가 없습니다")
        if (repeat < 1) return StartResult(error = "반복 횟수는 1 이상이어야 합니다")
        if (cooldownS < 0) return StartResult(error = "쿨다운(초)은 0 이상이어야 합니다")
        if (AgentAccessibilityService.instance == null) {
            return StartResult(error = "접근성 서비스가 연결되지 않았습니다")
        }

        val queueId = queueIdFormat().format(Date())
        val total = tasks.size * repeat
        stopRequested = false
        _state.value = QueueState(
            running = true,
            total = total,
            repeat = repeat,
            phase = "시작",
        )
        scope.launch { runQueue(queueId, tasks, repeat, cooldownS * 1000L, skipReset) }
        return StartResult(queueId = queueId, total = total)
    }

    /** 현재 런을 끊고 큐를 멈춘다. 진행 중이던 런의 평가 JSON은 그대로 저장된다. */
    fun stop() {
        if (!_state.value.running) return
        stopRequested = true
        ReactAgent.shared.requestStop()
        ServiceStatus.appendLog("큐: 중단 요청 — 현재 런을 정리한 뒤 멈춥니다")
    }

    private fun selectedTasks(): List<EvalTask> = _tasks.value.filter { it.checked }

    private suspend fun runQueue(
        queueId: String,
        tasks: List<EvalTask>,
        repeat: Int,
        cooldownMs: Long,
        skipReset: Boolean,
    ) {
        val total = tasks.size * repeat
        var done = 0
        var succeeded = 0
        var status = "completed"
        val taskIndices = tasks.joinToString(",") { it.index.toString() }
        Log.i(LOG_TAG, "EVAL_QUEUE_START queue_id=$queueId total=$total tasks=$taskIndices")
        ServiceStatus.appendLog(
            "큐: 시작 — 태스크 ${tasks.size}개 × ${repeat}회 = ${total}런 (id=$queueId)",
        )
        try {
            for (task in tasks) {
                val taskNo = task.index
                val goal = task.goal
                for (attempt in 1..repeat) {
                    if (stopRequested) {
                        status = "stopped"
                        ServiceStatus.appendLog("큐: 중단됨 — $done/$total 실행")
                        return
                    }
                    val service = AgentAccessibilityService.instance
                    if (service == null) {
                        status = "accessibility_lost"
                        ServiceStatus.appendLog("큐: 접근성 서비스 끊김 — $done/$total 에서 중단")
                        return
                    }

                    _state.value = QueueState(
                        running = true,
                        done = done,
                        total = total,
                        taskNo = taskNo,
                        attempt = attempt,
                        repeat = repeat,
                        goal = goal,
                        phase = if (skipReset) "실행" else "앱 정리",
                    )
                    val precondition = if (skipReset) {
                        "snapshot"
                    } else {
                        resetApps(service, cooldownMs)
                    }
                    if (stopRequested) {
                        status = "stopped"
                        ServiceStatus.appendLog("큐: 중단됨 — $done/$total 실행")
                        return
                    }

                    _state.value = _state.value.copy(phase = "실행")
                    ServiceStatus.appendLog("큐: [${done + 1}/$total] t$taskNo a$attempt — \"$goal\"")
                    val ok = ReactAgent.shared.run(
                        goal = goal,
                        onEvent = { ServiceStatus.appendLog(it) },
                        onFinishSummary = { AgentTts.instance?.speak(it) },
                        onSpeakQuestion = { AgentTts.instance?.speakAwaitingDone(it) },
                        onAskUser = { prompt -> autoAskUser(prompt) },
                        evalTag = EvalTag(queueId, taskNo, attempt, precondition),
                    )
                    done++
                    if (ok) succeeded++
                    Log.i(
                        LOG_TAG,
                        "EVAL_RUN_DONE queue_id=$queueId done=$done total=$total task=$taskNo attempt=$attempt ok=$ok",
                    )
                    ServiceStatus.appendLog(
                        "큐: [$done/$total] t$taskNo a$attempt 결과 ${if (ok) "성공" else "실패"}",
                    )
                    _state.value = _state.value.copy(done = done, phase = "런 종료")
                }
            }
            ServiceStatus.appendLog("큐: 완료 — $total 런 중 $succeeded 성공")
            AgentTts.instance?.speak("평가 큐를 마쳤습니다. $total 건 중 $succeeded 건 성공했습니다.")
        } catch (t: Throwable) {
            status = "error"
            Log.e(LOG_TAG, "EVAL_QUEUE_ERROR queue_id=$queueId error=${t.message}", t)
            throw t
        } finally {
            Log.i(
                LOG_TAG,
                "EVAL_QUEUE_DONE queue_id=$queueId status=$status done=$done total=$total succeeded=$succeeded",
            )
            _state.value = QueueState()
            stopRequested = false
        }
    }

    /**
     * 다음 런의 전제(앱이 꺼져 있거나 홈 화면)를 맞춘다.
     * 홈 → 최근 앱 → '모두 닫기' → 홈 → 쿨다운.
     * '모두 닫기' 버튼을 못 찾으면 홈 복귀까지만 하고 로그를 남긴다.
     *
     * @return 평가 기록용 사전조건 결과: closed_all / home_only / recents_failed
     */
    private suspend fun resetApps(service: AgentAccessibilityService, cooldownMs: Long): String {
        ServiceStatus.appendLog("큐: 앱 정리 — 홈 → 최근 앱 → 모두 닫기")
        service.performHome()
        delay(NAV_SETTLE_MS)

        val precondition = if (service.performRecents()) {
            delay(RECENTS_SETTLE_MS)
            val nodeId = withContext(Dispatchers.Default) {
                if (service.getScreenTree() == null) {
                    null
                } else {
                    service.findNodeIdByLabel(CLOSE_ALL_LABELS)
                }
            }
            if (nodeId == null) {
                ServiceStatus.appendLog("큐: 최근 앱에 '모두 닫기' 없음 — 홈 복귀만 수행")
                "home_only"
            } else {
                val tapped = withContext(Dispatchers.Default) { service.tapNode(nodeId) }
                delay(NAV_SETTLE_MS)
                if (tapped) "closed_all" else "home_only"
            }
        } else {
            "recents_failed"
        }

        service.performHome()
        delay(NAV_SETTLE_MS)
        if (cooldownMs > 0) {
            _state.value = _state.value.copy(phase = "쿨다운 ${cooldownMs / 1000}초")
            delay(cooldownMs)
        }
        return precondition
    }

    /**
     * 큐 실행은 사람이 지켜보지 않는다. scenario_database.md 채점 규정상 ask_user(confirm)은
     * 목표 문장 자체를 승인으로 보므로 자동 승인하고, missing_info는 채워줄 정보가
     * 없으므로 즉시 실패(ask_user_abort) 처리한다.
     */
    private suspend fun autoAskUser(prompt: AskUserPrompt): AskUserAnswer {
        return when (prompt.kind) {
            AskUserKind.CONFIRM -> {
                ServiceStatus.appendLog("큐: ask_user(confirm) 자동 승인 — ${prompt.question}")
                AskUserAnswer.Approved
            }
            AskUserKind.MISSING_INFO -> {
                ServiceStatus.appendLog("큐: ask_user(missing_info) 자동 실패 처리 — ${prompt.question}")
                AskUserAnswer.Cancelled
            }
        }
    }

    private fun queueIdFormat(): SimpleDateFormat =
        SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }
}
