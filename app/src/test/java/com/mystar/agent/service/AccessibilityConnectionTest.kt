package com.mystar.agent.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityConnectionTest {

    @Test
    fun initialState_isDisconnected() {
        val connection = AccessibilityConnection<Any>()

        assertFalse(connection.connected.value)
        assertNull(connection.currentOrNull())
        assertNull(connection.service.value)
    }

    @Test(expected = AccessibilityDisconnectedException::class)
    fun requireService_whenDisconnected_throws() {
        val connection = AccessibilityConnection<Any>()

        connection.requireService()
    }

    @Test
    fun attachAndDetach_updatesStateFlowAndReference() {
        val connection = AccessibilityConnection<Any>()
        val first = Any()

        connection.attach(first)
        assertTrue(connection.connected.value)
        assertSame(first, connection.currentOrNull())
        assertSame(first, connection.requireService())

        connection.detach(first)
        assertFalse(connection.connected.value)
        assertNull(connection.currentOrNull())
    }

    @Test
    fun detach_withStaleInstance_keepsCurrentService() {
        val connection = AccessibilityConnection<Any>()
        val oldService = Any()
        val newService = Any()

        connection.attach(oldService)
        connection.attach(newService)

        connection.detach(oldService)

        assertTrue(connection.connected.value)
        assertSame(newService, connection.service.value)
        assertEquals(newService, connection.requireService())
    }
}
