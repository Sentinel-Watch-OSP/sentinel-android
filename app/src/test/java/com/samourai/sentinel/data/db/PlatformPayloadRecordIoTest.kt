package com.samourai.sentinel.data.db

import android.system.ErrnoException
import android.system.OsConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.util.concurrent.CancellationException

/**
 * #786: the folder sync. The production dispatch runs at API 33 (the
 * channel path); the Android 7.x path is driven through [DirectorySyncOps],
 * because Robolectric fakes the real system calls.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlatformPayloadRecordIoTest {

    private class FakeOps(
        private val openFails: Exception? = null,
        private val fsyncFails: Throwable? = null,
        private val closeFails: Exception? = null,
    ) : DirectorySyncOps {
        val calls = ArrayList<String>()
        private val fd = FileDescriptor()

        override fun open(path: String): FileDescriptor {
            calls.add("open $path")
            openFails?.let { throw it }
            return fd
        }

        override fun fsync(fd: FileDescriptor) {
            calls.add("fsync")
            fsyncFails?.let { throw it }
        }

        override fun close(fd: FileDescriptor) {
            calls.add("close")
            closeFails?.let { throw it }
        }
    }

    private fun folder(): File {
        val dir = File.createTempFile("payload-sync-", "")
        dir.delete()
        dir.mkdirs()
        File(dir, "collections.payload").writeText("{}")
        return dir
    }

    private fun missingFolder() = File(File.createTempFile("payload-sync-", "").also { it.delete() }, "gone")

    // The production dispatch at API 33

    @Test
    fun platformSyncRunsOnAnExistingFolder() {
        PlatformPayloadRecordIo.syncDirectory(folder())
    }

    @Test
    fun platformSyncReportsAMissingFolder() {
        try {
            PlatformPayloadRecordIo.syncDirectory(missingFolder())
            fail("a missing folder was reported as synced")
        } catch (e: IOException) {
            // expected: the rewrite then keeps .bak
        }
    }

    @Test
    fun platformSyncOfAFileForcesItToTheMedium() {
        val file = File(folder(), "collections.payload")
        PlatformPayloadRecordIo.syncFile(file)
        assertEquals("{}", file.readText())
    }

    // The Android 7.x path: open, fsync and close, and the error mapping

    @Test
    fun oldPathOpensSyncsAndClosesTheFolder() {
        val dir = folder()
        val ops = FakeOps()
        DirectorySyncer(24, ops).sync(dir)
        assertEquals(listOf("open ${dir.absolutePath}", "fsync", "close"), ops.calls)
    }

    @Test
    fun oldPathReportsAFailedSyncAsAnIoErrorAndStillCloses() {
        val ops = FakeOps(fsyncFails = ErrnoException("fsync", OsConstants.EIO))
        try {
            DirectorySyncer(24, ops).sync(folder())
            fail("an errno from fsync was swallowed")
        } catch (e: IOException) {
            assertTrue(e.cause is ErrnoException)
        }
        assertEquals(listOf("fsync", "close"), ops.calls.drop(1))
    }

    @Test
    fun oldPathReportsAFailedOpenAsAnIoErrorWithoutClosing() {
        val ops = FakeOps(openFails = ErrnoException("open", OsConstants.ENOENT))
        try {
            DirectorySyncer(24, ops).sync(missingFolder())
            fail("an errno from open was swallowed")
        } catch (e: IOException) {
            assertTrue(e.cause is ErrnoException)
        }
        assertEquals(1, ops.calls.size)
    }

    @Test
    fun runtimeExceptionFromTheSyncIsReportedAsAnIoError() {
        val ops = FakeOps(fsyncFails = UnsupportedOperationException("vendor filesystem"))
        try {
            DirectorySyncer(24, ops).sync(folder())
            fail("a runtime exception from fsync was swallowed")
        } catch (e: IOException) {
            assertTrue(e.cause is UnsupportedOperationException)
        }
        assertEquals("close", ops.calls.last())
    }

    @Test
    fun runtimeExceptionFromOpenIsReportedAsAnIoError() {
        val ops = FakeOps(openFails = IllegalStateException("closed"))
        try {
            DirectorySyncer(24, ops).sync(folder())
            fail("a runtime exception from open was swallowed")
        } catch (e: IOException) {
            assertTrue(e.cause is IllegalStateException)
        }
    }

    @Test
    fun cancellationAndErrorsAreNotTurnedIntoIoErrors() {
        val cancelled = CancellationException("cancelled")
        try {
            DirectorySyncer(24, FakeOps(fsyncFails = cancelled)).sync(folder())
            fail("cancellation was swallowed")
        } catch (e: CancellationException) {
            assertSame(cancelled, e)
        }
        val error = AssertionError("fatal")
        try {
            DirectorySyncer(24, FakeOps(fsyncFails = error)).sync(folder())
            fail("an Error was swallowed")
        } catch (e: AssertionError) {
            assertSame(error, e)
        }
    }
}
