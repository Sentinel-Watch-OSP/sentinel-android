package com.samourai.sentinel.ui.fragments

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The add-key sheet's collection import: cancellation propagates, only expected failures are caught. */
class ImportCollectionsGuardedTest {

    @Test
    fun `the collection import rethrows cancellation and catches only expected failures`() {
        runBlocking {
            try {
                importCollectionsGuarded { throw CancellationException("sheet gone") }
                fail("cancellation was swallowed")
            } catch (_: CancellationException) {
            }
            assertTrue(importCollectionsGuarded { throw IOException("disk") } is IOException)
            assertTrue(importCollectionsGuarded { throw IllegalStateException("not read") } is IllegalStateException)
            assertNull(importCollectionsGuarded { })
            try {
                importCollectionsGuarded { throw UnsupportedOperationException("unexpected") }
                fail("an unexpected failure was swallowed")
            } catch (_: UnsupportedOperationException) {
            }
        }
    }

}
