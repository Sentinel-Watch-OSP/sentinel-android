package com.samourai.sentinel.tor

import android.os.Looper
import androidx.lifecycle.MutableLiveData
import com.samourai.sentinel.core.DojoContact
import com.samourai.sentinel.core.DojoReachability
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy

/**
 * #779: the manager's reachability listener must act on
 * [DojoReachability.current], not a dispatched snapshot that can lag
 * behind. A stale Unreachable must not start a cheap restart after a
 * newer Reachable has already landed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SentinelTorManagerReachabilityTest {

    private val manager = SentinelTorManager

    @Before
    fun setUp() {
        DojoReachability.reset()
        manager.disarmRenewEscalation()
        manager.onRecoveryRestart = null
        setTor(EnumTorState.ON, 100, proxy = true)
    }

    @After
    fun tearDown() {
        manager.onRecoveryRestart = null
        manager.disarmRenewEscalation()
        DojoReachability.reset()
        setTor(EnumTorState.OFF, 0, proxy = false)
    }

    @Test
    fun aStaleUnreachableSnapshotDoesNotRestartWhenCurrentIsReachable() {
        DojoReachability.confirmReachable(now = 20L)
        assertTrue(DojoReachability.current is DojoContact.Reachable)
        var restarts = 0
        manager.onRecoveryRestart = { restarts++ }
        manager.armRenewEscalation()

        manager.onDojoReachability(DojoContact.Unreachable(30L, "socks"))

        assertEquals(
            "a stale Unreachable must not start a cheap restart",
            0,
            restarts,
        )
        assertTrue(DojoReachability.current is DojoContact.Reachable)
    }

    @Test
    fun aStaleReachableSnapshotStillRestartsWhenCurrentIsUnreachable() {
        DojoReachability.recordTransport(IOException("socks"), now = 10L)
        assertTrue(DojoReachability.current is DojoContact.Unreachable)
        var restarts = 0
        manager.onRecoveryRestart = { restarts++ }
        manager.armRenewEscalation()

        manager.onDojoReachability(DojoContact.Reachable(20L))

        assertEquals(
            "current is Unreachable, so the armed watch must still restart",
            1,
            restarts,
        )
    }

    private fun setTor(state: EnumTorState, progress: Int, proxy: Boolean) {
        val cls = manager.javaClass
        val live = cls.getDeclaredField("torStateLiveDataPrivate").apply { isAccessible = true }
            .get(manager)
        val tor = TorState().apply {
            this.state = state
            this.progressIndicator = progress
        }
        @Suppress("UNCHECKED_CAST")
        (live as MutableLiveData<Any>).value = tor
        cls.getDeclaredField("proxy").apply { isAccessible = true }.set(
            manager,
            if (proxy) Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 9050)) else null,
        )
        shadowOf(Looper.getMainLooper()).idle()
    }
}
