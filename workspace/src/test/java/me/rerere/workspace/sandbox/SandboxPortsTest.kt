package me.rerere.workspace.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SandboxPortsTest {

    private fun cloudConfig(
        provider: SandboxProviderType = SandboxProviderType.E2B,
        allowPublic: Boolean = true,
    ) = SandboxConfig(
        providerType = provider,
        template = if (provider == SandboxProviderType.QWEN) "tpl-1" else null,
        endpoint = if (provider == SandboxProviderType.CUSTOM) {
            "https://sandbox.example.com"
        } else {
            null
        },
        allowPublicTraffic = allowPublic,
        apiKeyRef = "\$\$SANDBOX_KEY",
    )

    private fun selfConfig(
        allowPublic: Boolean = true,
        publicHostBase: String? = "sandbox.example.com",
    ) = SandboxConfig(
        providerType = SandboxProviderType.SELF_HOSTED,
        allowPublicTraffic = allowPublic,
        publicHostBase = publicHostBase,
    )

    @Test
    fun `public url joins port and host`() {
        assertEquals(
            "https://8000-abc123.e2b.app",
            sandboxPublicUrl(8000, "abc123.e2b.app"),
        )
        assertThrowsIllegalArgument { sandboxPublicUrl(0, "abc123.e2b.app") }
        assertThrowsIllegalArgument { sandboxPublicUrl(65536, "abc123.e2b.app") }
        assertThrowsIllegalArgument { sandboxPublicUrl(8000, "bad host") }
    }

    @Test
    fun `sandbox host injected only when public traffic on`() {
        val on = sandboxCommandEnv(emptyMap(), cloudConfig(), "abc123")
        assertEquals("abc123.e2b.app", on[SANDBOX_HOST_ENV])

        val off = sandboxCommandEnv(
            mapOf(SANDBOX_HOST_ENV to "stale.example.com", "KEEP" to "1"),
            cloudConfig(allowPublic = false),
            "abc123",
        )
        assertFalse(off.containsKey(SANDBOX_HOST_ENV))
        assertEquals("1", off["KEEP"])
    }

    @Test
    fun `caller cannot forge sandbox host when public on`() {
        val env = sandboxCommandEnv(
            mapOf(SANDBOX_HOST_ENV to "evil.example.com"),
            cloudConfig(),
            "abc123",
        )
        assertEquals("abc123.e2b.app", env[SANDBOX_HOST_ENV])
    }

    @Test
    fun `qwen and custom need provider domain before host is known`() {
        assertNull(sandboxPublicHost(cloudConfig(SandboxProviderType.QWEN), "abc123"))
        assertNull(sandboxPublicHost(cloudConfig(SandboxProviderType.CUSTOM), "abc123"))
        assertEquals(
            "abc123.cn-beijing.example.com",
            sandboxPublicHost(
                cloudConfig(SandboxProviderType.QWEN),
                "abc123",
                domain = "cn-beijing.example.com",
            ),
        )
        // 域名未知时不注入，避免编造链接。
        val env = sandboxCommandEnv(
            emptyMap(),
            cloudConfig(SandboxProviderType.QWEN),
            "abc123",
        )
        assertFalse(env.containsKey(SANDBOX_HOST_ENV))
    }

    @Test
    fun `self hosted host needs own domain and switch`() {
        assertEquals(
            "550e8400-e29b-41d4-a716-446655440000.sandbox.example.com",
            sandboxPublicHost(selfConfig(), "550e8400-e29b-41d4-a716-446655440000"),
        )
        assertNull(sandboxPublicHost(selfConfig(publicHostBase = null), "abc123"))
        assertNull(sandboxPublicHost(selfConfig(allowPublic = false), "abc123"))
        val env = sandboxCommandEnv(emptyMap(), selfConfig(), "abc123")
        assertEquals("abc123.sandbox.example.com", env[SANDBOX_HOST_ENV])
    }

    @Test
    fun `public host base validation rejects junk`() {
        assertEquals(
            "sandbox.example.com",
            requireSandboxPublicHostBase("https://Sandbox.Example.com/"),
        )
        assertThrowsIllegalArgument { requireSandboxPublicHostBase("not a host") }
        assertThrowsIllegalArgument { requireSandboxPublicHostBase("localhost") }
        assertThrowsIllegalArgument {
            SandboxConfig(publicHostBase = "bad_host!.example.com")
        }
    }

    @Test
    fun `declared ports validated and round trip`() {
        val config = selfConfig().copy(declaredPorts = listOf(8000, 3000))
        assertEquals(config, parseSandboxConfig(config.encode()))
        assertThrowsIllegalArgument {
            selfConfig().copy(declaredPorts = listOf(8000, 8000))
        }
        assertThrowsIllegalArgument {
            selfConfig().copy(declaredPorts = listOf(0))
        }
        assertThrowsIllegalArgument {
            selfConfig().copy(
                declaredPorts = (1..SANDBOX_MAX_DECLARED_PORTS + 1).toList(),
            )
        }
    }

    @Test
    fun `public traffic change semantics per provider`() {
        // 云档已有会话：改动需重置；未建会话：创建时生效。
        assertEquals(
            SandboxPublicTrafficChange.REQUIRES_RESET,
            decideSandboxPublicTrafficChange(cloudConfig(), hasSession = true, requested = false),
        )
        assertEquals(
            SandboxPublicTrafficChange.APPLY_HOT,
            decideSandboxPublicTrafficChange(cloudConfig(), hasSession = false, requested = false),
        )
        // 自托管：任意时刻热开关。
        assertEquals(
            SandboxPublicTrafficChange.APPLY_HOT,
            decideSandboxPublicTrafficChange(selfConfig(), hasSession = true, requested = false),
        )
        assertEquals(
            SandboxPublicTrafficChange.APPLY_HOT,
            decideSandboxPublicTrafficChange(
                selfConfig(allowPublic = false),
                hasSession = true,
                requested = true,
            ),
        )
        // 同值无动作。
        assertEquals(
            SandboxPublicTrafficChange.NO_CHANGE,
            decideSandboxPublicTrafficChange(cloudConfig(), hasSession = true, requested = true),
        )
    }

    private class FakeOpener(
        var failOpen: Boolean = false,
    ) : SandboxTunnelOpener {
        val opened = mutableListOf<Pair<String, Int>>()
        val closed = mutableListOf<Pair<String, Int>>()

        override fun open(sessionId: String, containerPort: Int): String {
            if (failOpen) throw IllegalStateException("proxy unreachable")
            opened += sessionId to containerPort
            return sandboxPublicUrl(containerPort, "$sessionId.sandbox.example.com")
        }

        override fun close(sessionId: String, containerPort: Int) {
            closed += sessionId to containerPort
        }
    }

    @Test
    fun `tunnel mapping opens closes and is idempotent`() {
        var now = 1_000L
        val registry = SandboxTunnelRegistry(clock = { now })
        val opener = FakeOpener()
        val active = registry.open("abc123", 8000, opener)
        assertEquals(SandboxTunnelState.ACTIVE, active.state)
        assertEquals("https://8000-abc123.sandbox.example.com", active.publicUrl)
        // 重复 open 不重复登记。
        registry.open("abc123", 8000, opener)
        assertEquals(1, opener.opened.size)

        registry.close("abc123", 8000, opener)
        assertEquals(
            SandboxTunnelState.DISABLED,
            registry.mapping("abc123", 8000)?.state,
        )
        assertNull(registry.mapping("abc123", 8000)?.publicUrl)
        assertEquals(listOf("abc123" to 8000), opener.closed)
        // 重复 close 无副作用。
        registry.close("abc123", 8000, opener)
        assertEquals(1, opener.closed.size)
        now += 1
        assertTrue(now > 1_000L)
    }

    @Test
    fun `tunnel open failure is recorded not faked`() {
        val registry = SandboxTunnelRegistry(clock = { 0L })
        val opener = FakeOpener(failOpen = true)
        val failed = registry.open("abc123", 8000, opener)
        assertEquals(SandboxTunnelState.FAILED, failed.state)
        assertNull(failed.publicUrl)
        assertEquals("proxy unreachable", failed.reason)
        // 失败后可重试。
        opener.failOpen = false
        val retried = registry.open("abc123", 8000, opener)
        assertEquals(SandboxTunnelState.ACTIVE, retried.state)
    }

    @Test
    fun `tunnel idle expiry cuts mapping and closeAll clears session`() {
        var now = 0L
        val registry = SandboxTunnelRegistry(clock = { now })
        val opener = FakeOpener()
        registry.open("abc123", 8000, opener)
        registry.open("abc123", 3000, opener)
        now = 60_000L
        registry.touch("abc123", now)
        // touch 后未到期不误断。
        assertTrue(registry.expireIdle(now + 59_000L, 60_000L, opener).isEmpty())
        val expired = registry.expireIdle(now + 60_000L, 60_000L, opener)
        assertEquals(2, expired.size)
        assertTrue(expired.all { it.state == SandboxTunnelState.EXPIRED })
        assertTrue(expired.all { it.publicUrl == null })
        assertEquals(2, opener.closed.size)

        registry.open("abc123", 8000, opener)
        assertEquals(1, registry.closeAll("abc123", opener))
        assertEquals(
            SandboxTunnelState.DISABLED,
            registry.mapping("abc123", 8000)?.state,
        )
    }

    @Test
    fun `tunnel transitions reject illegal jumps`() {
        assertTrue(
            SandboxTunnelTransitions.canTransition(
                SandboxTunnelState.DISABLED,
                SandboxTunnelState.STARTING,
            ),
        )
        assertFalse(
            SandboxTunnelTransitions.canTransition(
                SandboxTunnelState.DISABLED,
                SandboxTunnelState.ACTIVE,
            ),
        )
        assertThrowsIllegalArgument {
            SandboxTunnelTransitions.requireTransition(
                SandboxTunnelState.DISABLED,
                SandboxTunnelState.ACTIVE,
            )
        }
    }

    @Test
    fun `idle remaining counts down and unknown stays null`() {
        val tracker = SandboxIdleTracker()
        assertNull(tracker.remainingMillis("abc123", nowMs = 0L))
        tracker.touch("abc123", idleTimeoutSeconds = 300, nowMs = 10_000L)
        assertEquals(300_000L, tracker.remainingMillis("abc123", nowMs = 10_000L))
        assertEquals(240_000L, tracker.remainingMillis("abc123", nowMs = 70_000L))
        assertEquals(0L, tracker.remainingMillis("abc123", nowMs = 999_000L))
        tracker.touch("abc123", idleTimeoutSeconds = 0, nowMs = 0L)
        assertNull(tracker.remainingMillis("abc123", nowMs = 0L))
    }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }
}
