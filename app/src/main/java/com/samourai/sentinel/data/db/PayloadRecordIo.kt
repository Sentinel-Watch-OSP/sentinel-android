package com.samourai.sentinel.data.db

import android.annotation.SuppressLint
import android.os.Build
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.concurrent.CancellationException

/**
 * #786: the file operations of a protected rewrite that tests need to fail
 * or observe. Production uses [PlatformPayloadRecordIo]; tests pass their own
 * through the internal [PayloadRecord] constructor, so no test hook lives in
 * the production class.
 */
internal interface PayloadRecordIo {

    /** Called before each step of a protected rewrite or leftover cleanup. */
    fun beforeStep(step: PayloadRecord.RewriteStep, file: File) {}

    fun rename(from: File, to: File): Boolean = from.renameTo(to)

    fun delete(file: File): Boolean = file.delete()

    /**
     * Forces the contents of [file] to the medium (fsync). Throws
     * [IOException] when that could not be confirmed.
     */
    fun syncFile(file: File) {
        FileOutputStream(file, true).use { it.fd.sync() }
    }

    /**
     * Makes renames and unlinks inside [dir] durable (fsync of the folder).
     * Throws [IOException] when that could not be confirmed.
     */
    fun syncDirectory(dir: File)
}

/** The three calls of the folder sync on Android 7.x, so the error mapping can be tested. */
internal interface DirectorySyncOps {
    fun open(path: String): FileDescriptor
    fun fsync(fd: FileDescriptor)
    fun close(fd: FileDescriptor)
}

internal object OsDirectorySyncOps : DirectorySyncOps {
    override fun open(path: String): FileDescriptor = Os.open(path, OsConstants.O_RDONLY, 0)
    override fun fsync(fd: FileDescriptor) = Os.fsync(fd)
    override fun close(fd: FileDescriptor) = Os.close(fd)
}

/**
 * Folder sync. Every failure, including a runtime exception from an
 * unusual filesystem or vendor library, is reported as [IOException] so the
 * caller keeps its `.bak` instead of failing. Errors are not caught.
 */
internal class DirectorySyncer(
    private val sdkInt: Int,
    private val ops: DirectorySyncOps,
) {

    // The API level arrives as a value so tests can drive both paths.
    // NewApi-ok: the channel path (API 26) is only taken when sdkInt >= O.
    @SuppressLint("NewApi")
    fun sync(dir: File) {
        try {
            if (sdkInt >= Build.VERSION_CODES.O) {
                syncWithChannel(dir)
            } else {
                syncWithOs(dir)
            }
        } catch (e: IOException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Could not sync ${dir.name}", e)
        }
    }

    /** The pattern the platform's own lock settings storage uses for folders. */
    @RequiresApi(Build.VERSION_CODES.O)
    fun syncWithChannel(dir: File) {
        FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
    }

    private fun syncWithOs(dir: File) {
        val fd = ops.open(dir.absolutePath)
        try {
            ops.fsync(fd)
        } finally {
            ops.close(fd)
        }
    }
}

internal object PlatformPayloadRecordIo : PayloadRecordIo {

    override fun syncDirectory(dir: File) {
        DirectorySyncer(Build.VERSION.SDK_INT, OsDirectorySyncOps).sync(dir)
    }
}
