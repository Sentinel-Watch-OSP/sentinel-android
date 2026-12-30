package com.samourai.sentinel.core.access

import com.samourai.sentinel.data.db.PayloadRecord
import com.samourai.sentinel.data.db.TestPayloadRecordIo
import com.samourai.sentinel.ui.shouldBounceUnadmittedSession
import com.samourai.sentinel.ui.views.PinBuffer
import com.samourai.sentinel.ui.views.PinHandoff
import com.samourai.wallet.crypto.AESUtil
import com.samourai.wallet.util.CharSequenceX
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * #787. The idle lock drops the in-memory PIN and payload key, background
 * payload work waits for a fresh unlock, and the PIN pad buffer is
 * overwritten on clear.
 */
class IdleLockKeyTest {

    private val access = AccessFactory.getInstance(null)
    private val session get() = access.payloadSession

    @Before
    fun setUp() {
        AccessFactory.setClockForTest { 1_000L }
        AccessFactory.resetProcessStateForTest()
        PinHandoff.clear()
    }

    @After
    fun tearDown() {
        PinHandoff.clear()
        AccessFactory.resetProcessStateForTest()
        AccessFactory.setClockForTest(null)
    }

    @Test
    fun `current payloads do not keep the PIN string`() {
        val dir = tempDir()
        val record = TestPayloadRecordIo().record("collections.payload", dir)
        val vault = PinVault(MemoryPinMaterialStore(), access, NoAtRestSealer)
        vault.enable(PIN)
        record.writeToFile("""{"collections":[]}""")
        assertTrue(vault.upgradeExisting(listOf(record)))
        assertTrue(access.pin.isNullOrEmpty())
        assertNotNull(access.dataKey)
        assertTrue(access.isPinProtected)
    }

    @Test
    fun `an empty payload list is not treated as migrated`() {
        val vault = PinVault(MemoryPinMaterialStore(), access, NoAtRestSealer)
        vault.enable(PIN)
        assertTrue(vault.upgradeExisting(emptyList()))
        assertEquals(PIN, access.pin)
    }

    @Test
    fun `a previous format payload that does not migrate keeps the PIN`() {
        val dir = tempDir()
        val record = TestPayloadRecordIo().record("collections.payload", dir)
        writeLegacy(record, """{"collections":[{"id":"a"}]}""", "99999")
        access.pin = PIN
        access.setPinProtected(true)
        val before = record.file.readText()
        val vault = PinVault(MemoryPinMaterialStore(), access, NoAtRestSealer)
        assertFalse(vault.upgradeExisting(listOf(record)))
        assertEquals(PIN, access.pin)
        assertEquals(before, record.file.readText())
    }

    @Test
    fun `the PIN is not dropped while a legacy migration is running`() {
        access.beginLegacyMigration()
        access.pin = PIN
        access.dropPinForLock()
        assertEquals(PIN, access.pin)
        assertTrue(access.isLegacyMigrationActive)
        access.endLegacyMigration(false)
        assertTrue(access.pin.isNullOrEmpty())
        assertFalse(access.isLegacyMigrationActive)
    }

    @Test
    fun `idle lock overwrites the payload key and drops the PIN`() {
        val key = byteArrayOf(3, 1, 4, 1, 5)
        access.dataKey = key
        access.pin = PIN
        access.setPinProtected(true)
        val cleared = session.lockBlocking(500) {
            access.dropPinForLock()
            access.clearDataKey()
        }
        assertTrue(cleared)
        assertNull(access.dataKey)
        assertTrue(key.all { it == 0.toByte() })
        assertTrue(access.pin.isNullOrEmpty())
        assertTrue(access.isPinProtected)
        assertTrue(session.isPaused)
    }

    @Test
    fun `a payload write in progress keeps the key until it finishes`() {
        assertTrue(session.enter())
        val key = byteArrayOf(9, 8, 7, 6)
        access.dataKey = key
        access.pin = PIN
        val cleared = CountDownLatch(1)
        session.lock {
            access.dropPinForLock()
            access.clearDataKey()
            cleared.countDown()
        }
        assertFalse(cleared.await(200, TimeUnit.MILLISECONDS))
        assertNotNull(access.dataKey)
        assertFalse(key.all { it == 0.toByte() })
        session.exit()
        assertTrue(cleared.await(2, TimeUnit.SECONDS))
        assertNull(access.dataKey)
        assertTrue(key.all { it == 0.toByte() })
        assertTrue(access.pin.isNullOrEmpty())
    }

    @Test
    fun `a clear bound to an older generation does not wipe a newer key`() {
        val first = byteArrayOf(1, 1, 1, 1)
        access.dataKey = first
        val bound = access.secretGeneration()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val wiped = AtomicInteger(0)
        session.lockDeferred {
            started.countDown()
            assertTrue(release.await(2, TimeUnit.SECONDS))
            if (access.clearSecretsIfGeneration(bound)) wiped.incrementAndGet()
            finished.countDown()
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        val fresh = byteArrayOf(9, 9, 9, 9)
        access.dataKey = fresh
        release.countDown()
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        assertEquals(0, wiped.get())
        assertTrue(access.dataKey.contentEquals(fresh))
        assertTrue(fresh.all { it == 9.toByte() })
    }

    @Test
    fun `a key installed while a clear is waiting cancels that clear`() {
        assertTrue(session.enter())
        access.dataKey = byteArrayOf(1, 1, 1, 1)
        val cleared = AtomicInteger(0)
        val done = CountDownLatch(1)
        Thread {
            val ran = session.lockBlocking(2_000) { cleared.incrementAndGet() }
            assertFalse(ran)
            done.countDown()
        }.start()
        val deadline = System.currentTimeMillis() + 2_000
        while (!session.isPaused && System.currentTimeMillis() < deadline) {
            Thread.yield()
        }
        assertTrue(session.isPaused)
        val fresh = byteArrayOf(9, 9, 9, 9)
        access.dataKey = fresh
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals(0, cleared.get())
        assertTrue(access.dataKey.contentEquals(fresh))
        session.exit()
    }

    @Test
    fun `a hung payload write cannot keep the key past the bound`() {
        assertTrue(session.enter())
        val key = byteArrayOf(3, 3, 3, 3)
        access.dataKey = key
        val bound = access.secretGeneration()
        assertTrue(session.lockBlocking(40) {
            access.clearSecretsIfGeneration(bound)
        })
        assertNull(access.dataKey)
        assertTrue(key.all { it == 0.toByte() })
        session.exit()
    }

    @Test
    fun `upgrade outside unlock does not bypass a paused session`() {
        val dir = tempDir()
        val io = TestPayloadRecordIo()
        val record = io.record("collections.payload", dir)
        val vault = PinVault(MemoryPinMaterialStore(), access, NoAtRestSealer)
        vault.enable(PIN)
        record.writeToFile("""{"collections":[{"id":"kept"}]}""")
        val onDisk = record.file.readText()
        assertTrue(session.lockBlocking(200) { })
        assertFalse(vault.upgradeExisting(listOf(record)))
        assertEquals(onDisk, record.file.readText())
        assertEquals(PIN, access.pin)
        assertTrue(vault.upgradeExisting(listOf(record), allowWhilePaused = true))
        assertTrue(access.pin.isNullOrEmpty())
    }

    @Test
    fun `failed pin removal stays pin protected`() {
        val dir = tempDir()
        val io = TestPayloadRecordIo()
        val record = io.record("collections.payload", dir)
        val store = MemoryPinMaterialStore()
        val vault = PinVault(store, access, NoAtRestSealer)
        vault.enable(PIN)
        record.writeToFile("""{"collections":[{"id":"kept"}]}""")
        assertTrue(vault.upgradeExisting(listOf(record)))
        assertTrue(access.pin.isNullOrEmpty())
        assertTrue(access.isPinProtected)
        io.deleteOverride = { false }
        assertFalse(vault.disable(PIN, listOf(record)))
        assertTrue(access.isPinProtected)
        assertFalse(store.pinKeyMaterial.isNullOrBlank())
        assertEquals(true, store.pinEnabled)
        assertNotNull(access.dataKey)
    }

    @Test
    fun `background work waits across lock and runs again after unlock`() {
        val runs = AtomicInteger(0)
        val waits = AtomicInteger(0)
        val corrupt = AtomicInteger(0)
        val job = object : PayloadSession.Job {
            override val name = "test-background"
            override fun pauseForIdleLock() {}
            override fun resumeAfterUnlock() {
                tick()
            }

            fun tick() {
                when (payloadIoDecision(session.isPaused)) {
                    PayloadIoDecision.WAIT_FOR_UNLOCK -> waits.incrementAndGet()
                    PayloadIoDecision.RUN -> runs.incrementAndGet()
                }
            }
        }
        session.register(job)
        try {
            job.tick()
            assertEquals(1, runs.get())
            assertEquals(0, waits.get())
            access.dataKey = byteArrayOf(1, 1, 1, 1)
            assertTrue(session.lockBlocking(500) {
                access.dropPinForLock()
                access.clearDataKey()
            })
            job.tick()
            assertEquals(1, waits.get())
            assertEquals(1, runs.get())
            assertEquals(0, corrupt.get())
            // Fresh unlock installs a new key, then background work resumes.
            access.dataKey = byteArrayOf(4, 4, 4, 4)
            session.resume()
            assertFalse(session.isPaused)
            assertEquals(2, runs.get())
            job.tick()
            assertEquals(3, runs.get())
            assertEquals(1, waits.get())
            assertEquals(0, corrupt.get())
        } finally {
            session.unregister(job)
        }
    }

    @Test
    fun `a locked read is not a damaged payload and does not rewrite the file`() {
        val dir = tempDir()
        val record = TestPayloadRecordIo().record("collections.payload", dir)
        val vault = PinVault(MemoryPinMaterialStore(), access, NoAtRestSealer)
        vault.enable(PIN)
        record.writeToFile("""{"collections":[{"id":"kept"}]}""")
        val onDisk = record.file.readText()
        assertTrue(session.lockBlocking(500) {
            access.dropPinForLock()
            access.clearDataKey()
        })
        try {
            record.read<HashMap<String, Any>>()
            fail("locked read returned a value")
        } catch (e: PayloadLockedException) {
            assertTrue(e.message!!.contains("locked"))
            assertFalse(e.message!!.contains(PIN))
        }
        assertEquals(onDisk, record.file.readText())
    }

    @Test
    fun `paused payload IO is refused and unlock IO is allowed`() {
        assertTrue(session.lockBlocking(200) { })
        assertFalse(session.enter())
        session.allowingPayloadIo {
            assertTrue(session.enter())
            session.exit()
        }
        assertFalse(session.enter())
    }

    @Test
    fun `idle lock drops the key that a new process would not have`() {
        access.admitSession()
        access.setPinProtected(true)
        val key = byteArrayOf(8, 8, 8, 8)
        access.dataKey = key
        access.pin = PIN
        val bound = access.secretGeneration()
        assertTrue(session.lockBlocking(500) {
            access.clearSecretsIfGeneration(bound)
        })
        assertNull(access.dataKey)
        assertTrue(access.pin.isNullOrEmpty())
        assertTrue(key.all { it == 0.toByte() })
        assertTrue(access.isPinProtected)
        assertTrue(shouldBounceUnadmittedSession(false))
    }

    @Test
    fun `the pin pad buffer is overwritten on backspace and clear`() {
        val buffer = PinBuffer(capacity = 8)
        for (digit in charArrayOf('1', '2', '3', '4', '5')) {
            buffer.append(digit)
        }
        assertEquals("12345", buffer.snapshot())
        buffer.backspace()
        assertEquals(4, buffer.length)
        assertEquals('\u0000', buffer.retained()[4])
        assertTrue(buffer.retained().drop(4).all { it == '\u0000' })
        val shown = buffer.snapshot()
        assertEquals("1234", shown)
        val handed = buffer.copyChars()
        PinHandoff.offer(handed)
        handed.fill('x')
        val taken = PinHandoff.take()
        assertEquals("1234", String(taken))
        taken.fill('\u0000')
        assertEquals(0, PinHandoff.take().size)
        PinHandoff.clear()
        buffer.clear()
        assertEquals(0, buffer.length)
        assertTrue(buffer.retained().all { it == '\u0000' })
        assertFalse(buffer.retained().contains('1'))
    }

    @Test
    fun `idle lock clears a pending unlock handoff`() {
        access.admitSession()
        access.setPinProtected(true)
        val key = byteArrayOf(9, 9, 9, 9)
        access.dataKey = key
        access.pin = PIN
        val handed = "24680".toCharArray()
        PinHandoff.offer(handed)
        handed.fill('x')
        lockIdleSecrets(access)
        assertEquals(0, PinHandoff.take().size)
        assertNull(access.dataKey)
        assertTrue(key.all { it == 0.toByte() })
    }

    @Test
    fun `an idle timeout clears a pending unlock handoff`() {
        var now = 5_000L
        AccessFactory.setClockForTest { now }
        val scheduler = ManualIdleScheduler { now }
        IdleSecretWatch.pinConfigured = { true }
        IdleSecretWatch.onLocked = { }
        IdleSecretWatch.setScheduler { delay, run -> scheduler.schedule(delay, run) }
        access.admitSession()
        access.setPinProtected(true)
        access.dataKey = byteArrayOf(4, 4, 4, 4)
        access.pin = PIN
        access.updatePin()
        IdleSecretWatch.onBackground()
        val handed = "13579".toCharArray()
        PinHandoff.offer(handed)
        handed.fill('x')
        now += AccessFactory.TIMEOUT_DELAY + 1
        scheduler.fireIfDue()
        assertEquals(0, PinHandoff.take().size)
        assertNull(access.dataKey)
        assertTrue(access.pin.isNullOrEmpty())
    }

    @Test
    fun `background screen off and split screen clear the key without resume or touch`() {
        var now = 5_000L
        AccessFactory.setClockForTest { now }
        var resumes = 0
        var touches = 0
        val scheduler = ManualIdleScheduler { now }
        IdleSecretWatch.pinConfigured = { true }
        IdleSecretWatch.onLocked = { }
        IdleSecretWatch.setScheduler { delay, run -> scheduler.schedule(delay, run) }
        access.admitSession()
        access.setPinProtected(true)

        fun arm(keyByte: Byte, enter: () -> Unit) {
            val key = byteArrayOf(keyByte, keyByte, keyByte, keyByte)
            access.dataKey = key
            access.pin = PIN
            access.updatePin()
            enter()
            now += AccessFactory.TIMEOUT_DELAY + 1
            scheduler.fireIfDue()
            assertNull(access.dataKey)
            assertTrue(key.all { it == 0.toByte() })
            assertTrue(access.pin.isNullOrEmpty())
            assertEquals(0, resumes)
            assertEquals(0, touches)
            session.resume()
            access.admitSession()
        }

        arm(4) { IdleSecretWatch.onBackground() }
        arm(5) { IdleSecretWatch.onScreenOff() }
        arm(6) { IdleSecretWatch.onSplitScreenIdle() }
    }

    @Test
    fun `overlapping idle arms keep a single timer`() {
        val live = AtomicInteger(0)
        IdleSecretWatch.pinConfigured = { true }
        IdleSecretWatch.setScheduler { _, _ ->
            live.incrementAndGet()
            IdleSecretWatch.Cancel { live.decrementAndGet() }
        }
        access.admitSession()
        access.setPinProtected(true)
        access.updatePin()
        val start = CountDownLatch(1)
        val done = CountDownLatch(8)
        repeat(8) {
            Thread {
                start.await()
                IdleSecretWatch.arm()
                done.countDown()
            }.start()
        }
        start.countDown()
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals(1, live.get())
    }

    @Test
    fun `encrypt wipes the key copy it makes`() {
        val key = ByteArray(com.samourai.wallet.crypto.AesGcm.KEY_LEN) { 7 }
        val plain = "wallet".toByteArray()
        val wiped = java.util.concurrent.atomic.AtomicInteger(0)
        com.samourai.wallet.crypto.AesGcm.afterKeyCopyWiped = { copy ->
            assertTrue(copy.all { it == 0.toByte() })
            wiped.incrementAndGet()
        }
        try {
            val blob = com.samourai.wallet.crypto.AesGcm.encrypt(key, plain)
            val back = com.samourai.wallet.crypto.AesGcm.decrypt(key, blob)
            assertTrue(plain.contentEquals(back))
        } finally {
            com.samourai.wallet.crypto.AesGcm.afterKeyCopyWiped = null
        }
        assertEquals(2, wiped.get())
        assertTrue(key.all { it == 7.toByte() })
    }

    private fun writeLegacy(record: PayloadRecord, plain: String, pin: String) {
        record.file.parentFile?.mkdirs()
        record.file.writeText(legacyCipher(plain, pin))
    }

    private fun legacyCipher(plain: String, pin: String): String =
        AESUtil.encryptSHA256(
            plain,
            CharSequenceX(pin),
            AESUtil.DefaultPBKDF2HMACSHA256Iterations,
        )

    private fun tempDir(): File {
        val dir = File.createTempFile("idle-lock-", "")
        dir.delete()
        dir.mkdirs()
        return dir
    }

    companion object {
        private const val PIN = "12345"
    }
}

private class ManualIdleScheduler(
    private val now: () -> Long,
) {
    private var dueAt = Long.MAX_VALUE
    private var action: (() -> Unit)? = null

    fun schedule(delayMs: Long, run: () -> Unit): IdleSecretWatch.Cancel {
        dueAt = now() + delayMs
        action = run
        return IdleSecretWatch.Cancel {
            action = null
            dueAt = Long.MAX_VALUE
        }
    }

    fun fireIfDue() {
        if (action != null && now() >= dueAt) {
            val run = action
            action = null
            dueAt = Long.MAX_VALUE
            run?.invoke()
        }
    }
}
