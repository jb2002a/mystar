package com.mystar.agent

import android.app.Application
import com.mystar.agent.service.AccessibilityConnection
import com.mystar.agent.service.AccessibilityConnectionOwner
import com.mystar.agent.service.AgentAccessibilityService

/** 단일 [AppContainer]를 보유하고 [AgentAccessibilityService] 연결 등록 지점을 제공한다. */
class MyStarApplication : Application(), AccessibilityConnectionOwner {
    lateinit var container: AppContainer
        private set

    override val accessibilityConnection: AccessibilityConnection<AgentAccessibilityService>
        get() = container.accessibilityConnection

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}

