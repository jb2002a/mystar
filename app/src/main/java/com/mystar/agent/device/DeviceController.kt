package com.mystar.agent.device

import android.accessibilityservice.AccessibilityService
import android.content.Context

/**
 * device-control 모듈의 모든 부품을 조합해 상위 모듈에 기기 제어·화면 관찰 공개 API를 제공한다.
 * AccessibilityService 수명주기와 분리된 상태 홀더로서 연결 여부에 따라 안전하게 동작한다.
 */
class DeviceController(
    private val appContext: Context,
    private val nodeStore: ScreenNodeStore = ScreenNodeStore(),
    private val treeSerializer: ScreenTreeSerializer = ScreenTreeSerializer(),
    private val uiStabilizer: UiStabilizer = UiStabilizer(),
    private val onLog: (String) -> Unit = {},
    private val actionExecutor: DeviceActionExecutor = DeviceActionExecutor(nodeStore, onLog),
    private val appCatalogProvider: AppCatalogProvider = AppCatalogProvider(appContext),
    private val onSnapshotCaptured: ((ScreenSnapshot) -> Unit)? = null,
) {

    @Volatile
    private var service: AccessibilityService? = null

    val isConnected: Boolean
        get() = service != null

    /** 접근성 서비스 연결 시 호출해 기기 제어 핸들을 바인딩한다. */
    fun attach(service: AccessibilityService) {
        this.service = service
    }

    /** 접근성 서비스 해제 시 호출해 핸들을 비우고 보관 중인 노드 참조를 전부 정리한다. */
    fun detach() {
        this.service = null
        nodeStore.clear()
    }

    fun captureScreen(
        mode: TreeMode = TreeMode.COMPRESSED,
        includeRawComparison: Boolean = false,
    ): ScreenSnapshot? {
        val current = service ?: return null
        val captured = treeSerializer.capture(current, mode, includeRawComparison) ?: return null
        nodeStore.replaceAll(captured.nodeRecords)
        onSnapshotCaptured?.invoke(captured.snapshot)
        return captured.snapshot
    }

    suspend fun waitForUiSettle(
        hardTimeoutMs: Long = UiStabilizer.DEFAULT_HARD_TIMEOUT_MS,
    ): StabilizeOutcome {
        val current = service ?: return StabilizeOutcome.HARD_TIMEOUT
        return uiStabilizer.waitForUiSettle(current, hardTimeoutMs)
    }

    fun activePackageName(): String? {
        val root = service?.rootInActiveWindow ?: return null
        return try {
            root.packageName?.toString()
        } finally {
            root.recycle()
        }
    }

    fun describeNode(nodeId: String): String = nodeStore.describeNode(nodeId)

    fun findNodeIdByLabel(candidates: List<String>): String? =
        nodeStore.findNodeIdByLabel(candidates)

    fun tapNode(nodeId: String): Boolean =
        service?.let { actionExecutor.tapNode(it, nodeId) } ?: false

    fun inputText(text: String, nodeId: String): Boolean =
        service?.let { actionExecutor.inputText(it, text, nodeId) } ?: false

    fun scrollNode(nodeId: String, direction: String): Boolean =
        service?.let { actionExecutor.scrollNode(it, nodeId, direction) } ?: false

    fun performBack(): Boolean =
        service?.let { actionExecutor.performBack(it) } ?: false

    fun performHome(): Boolean =
        service?.let { actionExecutor.performHome(it) } ?: false

    fun performRecents(): Boolean =
        service?.let { actionExecutor.performRecents(it) } ?: false

    fun openApp(packageName: String): Result<Unit> =
        actionExecutor.openApp(service ?: appContext, packageName)

    fun listInstalledApps(): String = appCatalogProvider.listInstalledApps()
}
