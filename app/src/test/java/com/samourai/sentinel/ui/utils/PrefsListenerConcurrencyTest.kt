package com.samourai.sentinel.ui.utils

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KProperty

/**
 * #723: Preferences listener iteration must not throw
 * ConcurrentModificationException when a background write (DojoUtility.read
 * on Dispatchers.Default) races listener add/remove on another thread.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrefsListenerConcurrencyTest {

    private class TestPrefs(context: Context) : Preferences(context, "prefs_listener_concurrency") {
        var flag: Boolean? by booleanPref("flag", false)
    }

    private lateinit var prefs: TestPrefs

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        prefs = TestPrefs(context)
        prefs.clearListeners()
        prefs.clearAll()
    }

    @Test
    fun setValueDoesNotThrowWhenListenersAreAddedAndRemovedConcurrently() {
        val errors = CopyOnWriteArrayList<Throwable>()
        val running = AtomicBoolean(true)
        val notifications = AtomicInteger(0)
        val writerCount = 4
        val mutatorCount = 4
        val ready = CyclicBarrier(writerCount + mutatorCount + 1)
        val done = CountDownLatch(writerCount + mutatorCount)

        val stable = object : Preferences.SharedPrefsListener {
            override fun onSharedPrefChanged(property: KProperty<*>) {
                notifications.incrementAndGet()
            }
        }
        prefs.addListener(stable)

        repeat(writerCount) {
            Thread {
                try {
                    ready.await(5, TimeUnit.SECONDS)
                    var value = false
                    while (running.get()) {
                        value = !value
                        prefs.flag = value
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    done.countDown()
                }
            }.start()
        }

        repeat(mutatorCount) { index ->
            Thread {
                try {
                    ready.await(5, TimeUnit.SECONDS)
                    val listeners = Array(8) { slot ->
                        object : Preferences.SharedPrefsListener {
                            override fun onSharedPrefChanged(property: KProperty<*>) {
                                notifications.incrementAndGet()
                                // Self-remove during the callback, the
                                // mutation that used to throw mid-iteration.
                                if (slot % 2 == 0) {
                                    prefs.removeListener(this)
                                }
                            }
                        }
                    }
                    var i = 0
                    while (running.get()) {
                        val listener = listeners[i % listeners.size]
                        prefs.addListener(listener)
                        if (i % 3 == index % 3) {
                            prefs.removeListener(listener)
                        }
                        i++
                    }
                    listeners.forEach { prefs.removeListener(it) }
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    done.countDown()
                }
            }.start()
        }

        ready.await(5, TimeUnit.SECONDS)
        Thread.sleep(400)
        running.set(false)
        assertTrue("workers did not finish", done.await(10, TimeUnit.SECONDS))

        val cmes = errors.filterIsInstance<ConcurrentModificationException>()
        assertTrue(
            "ConcurrentModificationException during listener iteration: $cmes",
            cmes.isEmpty()
        )
        assertTrue("unexpected errors: $errors", errors.isEmpty())
        assertTrue("no listener notifications were delivered", notifications.get() > 0)
        prefs.removeListener(stable)
    }
}
