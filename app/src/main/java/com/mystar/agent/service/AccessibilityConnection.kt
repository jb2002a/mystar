package com.mystar.agent.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 접근성 서비스가 연결되지 않았을 때 던지는 인프라 예외. */
class AccessibilityDisconnectedException(
    message: String = "접근성 서비스가 연결되어 있지 않습니다.",
) : IllegalStateException(message)

/**
 * AppContainer가 소유하는 접근성 서비스 연결 홀더.
 * 전역 싱글톤 대신 명시적 인스턴스로 연결 상태(StateFlow)와 현재 서비스 참조를 제공한다.
 */
class AccessibilityConnection<T : Any> {
    private val _service = MutableStateFlow<T?>(null)
    val service: StateFlow<T?> = _service.asStateFlow()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    fun attach(instance: T) {
        _service.value = instance
        _connected.value = true
    }

    /** 현재 등록된 인스턴스와 동일할 때만 해제하여 늦은 onDestroy의 오해제를 방지한다. */
    fun detach(instance: T) {
        if (_service.value === instance) {
            _service.value = null
            _connected.value = false
        }
    }

    fun currentOrNull(): T? = _service.value

    fun requireService(): T = _service.value ?: throw AccessibilityDisconnectedException()
}

/** Application이 구현하여 AgentAccessibilityService가 onServiceConnected에서 스스로 등록하도록 한다. */
interface AccessibilityConnectionOwner {
    val accessibilityConnection: AccessibilityConnection<AgentAccessibilityService>
}
