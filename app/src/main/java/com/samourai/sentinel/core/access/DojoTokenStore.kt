package com.samourai.sentinel.core.access

import android.content.Context
import android.util.AtomicFile
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.util.concurrent.ConcurrentHashMap

/**
 * Dojo access and refresh tokens, kept out of SharedPreferences (#757).
 *
 * The two tokens are written as one blob sealed by [AtRestSealer] (an AES-GCM
 * key in the Android Keystore, its own alias) into a file under the no-backup
 * directory. Nothing readable is ever written to a preference file.
 *
 * When the keystore cannot seal on this device (or process, e.g. a plain JVM
 * test) the tokens stay in memory only and are never written in the clear.
 * That is safe: a missing token only means the next request re-authenticates
 * with the pairing API key (ApiService.performDojoRefresh).
 *
 * A blob that does not open (key lost, file damaged) is deleted and reads as
 * no tokens, for the same reason.
 *
 * One instance per file per process ([forContext]) so every PrefsUtil sees
 * the same value.
 */
class DojoTokenStore internal constructor(
    private val file: File,
    sealerSource: () -> AtRestSealer = { AtRestSealers.deviceDefault(SEAL_ALIAS) },
) {
    private val sealer: AtRestSealer by lazy(sealerSource)
    private val lock = Any()
    private var loaded = false
    private var access: String = ""
    private var refresh: String = ""

    var accessToken: String
        get() = synchronized(lock) { loadLocked(); access }
        set(value) = synchronized(lock) {
            loadLocked()
            access = value
            persistLocked()
        }

    var refreshToken: String
        get() = synchronized(lock) { loadLocked(); refresh }
        set(value) = synchronized(lock) {
            loadLocked()
            refresh = value
            persistLocked()
        }

    /**
     * Takes tokens that a previous version left in cleartext preferences,
     * unless a token is already held. The caller deletes the legacy values
     * afterwards: they are held here (on disk sealed, or in memory when the
     * keystore cannot seal).
     */
    fun adoptLegacy(legacyAccess: String?, legacyRefresh: String?) = synchronized(lock) {
        loadLocked()
        if (access.isEmpty() && !legacyAccess.isNullOrEmpty()) access = legacyAccess
        if (refresh.isEmpty() && !legacyRefresh.isNullOrEmpty()) refresh = legacyRefresh
        persistLocked()
    }

    /** Unpair, reset and erase: drops the tokens from memory and disk. */
    fun clear() = synchronized(lock) {
        access = ""
        refresh = ""
        loaded = true
        deleteFiles()
    }

    private fun loadLocked() {
        if (loaded) return
        loaded = true
        if (!file.isFile) return
        if (!sealer.seals) {
            // A file with no way to open it is of no use.
            deleteFiles()
            return
        }
        try {
            val sealed = AtomicFile(file).readFully()
            decode(sealer.open(sealed))
        } catch (e: IOException) {
            Timber.w("Dojo token file unreadable, ignoring it")
            deleteFiles()
        } catch (e: GeneralSecurityException) {
            Timber.w("Dojo token file did not open, ignoring it")
            deleteFiles()
        } catch (e: ProviderException) {
            Timber.w("Dojo token file did not open, ignoring it")
            deleteFiles()
        } catch (e: IllegalArgumentException) {
            Timber.w("Dojo token file malformed, ignoring it")
            deleteFiles()
        } catch (e: IllegalStateException) {
            Timber.w("Dojo token file did not open, ignoring it")
            deleteFiles()
        } catch (e: LinkageError) {
            // A broken vendor keystore provider, after the probe passed.
            Timber.w("Dojo token file did not open, ignoring it")
            deleteFiles()
        } catch (e: AssertionError) {
            Timber.w("Dojo token file did not open, ignoring it")
            deleteFiles()
        }
    }

    private fun persistLocked() {
        if (access.isEmpty() && refresh.isEmpty()) {
            deleteFiles()
            return
        }
        if (!sealer.seals) {
            deleteFiles()
            return
        }
        val atomic = AtomicFile(file)
        try {
            val sealed = sealer.seal(encode())
            file.parentFile?.mkdirs()
            val out = atomic.startWrite()
            try {
                out.write(sealed)
                atomic.finishWrite(out)
            } catch (e: IOException) {
                atomic.failWrite(out)
                throw e
            }
        } catch (e: IOException) {
            keepInMemoryOnly()
        } catch (e: GeneralSecurityException) {
            keepInMemoryOnly()
        } catch (e: ProviderException) {
            keepInMemoryOnly()
        } catch (e: IllegalStateException) {
            keepInMemoryOnly()
        } catch (e: IllegalArgumentException) {
            keepInMemoryOnly()
        } catch (e: LinkageError) {
            keepInMemoryOnly()
        } catch (e: AssertionError) {
            keepInMemoryOnly()
        }
    }

    /** Never leave an older blob behind that would revive stale tokens. */
    private fun keepInMemoryOnly() {
        Timber.w("Could not store Dojo tokens; kept in memory only")
        deleteFiles()
    }

    private fun encode(): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use {
            it.writeByte(FORMAT)
            writeField(it, access)
            writeField(it, refresh)
        }
        return buffer.toByteArray()
    }

    private fun decode(plain: ByteArray) {
        try {
            DataInputStream(plain.inputStream()).use {
                if (it.readUnsignedByte() != FORMAT) {
                    throw IllegalArgumentException("Unknown token format")
                }
                val a = readField(it)
                val r = readField(it)
                access = a
                refresh = r
            }
        } catch (e: EOFException) {
            throw IllegalArgumentException("Truncated token blob")
        }
    }

    private fun writeField(out: DataOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_TOKEN_BYTES) { "Token is too large to store" }
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    private fun readField(input: DataInputStream): String {
        val size = input.readInt()
        if (size < 0 || size > MAX_TOKEN_BYTES || size > input.available()) {
            throw IllegalArgumentException("Bad token length")
        }
        val bytes = ByteArray(size)
        input.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun deleteFiles() {
        AtomicFile(file).delete()
        file.delete()
    }

    companion object {
        const val FILE_NAME = "dojo_auth.sealed"
        const val SEAL_ALIAS = "sentinel_dojo_token_seal"
        private const val FORMAT = 1
        /** A Dojo JWT is well under 2 KiB; anything near this is not one. */
        const val MAX_TOKEN_BYTES = 16 * 1024

        private val instances = ConcurrentHashMap<String, DojoTokenStore>()

        /**
         * Replaces the store for [context] with one that seals with [sealer],
         * so a JVM test can exercise the sealed file path. Test use only.
         */
        internal fun installForTest(context: Context, sealer: AtRestSealer): DojoTokenStore {
            val file = File(context.applicationContext.noBackupFilesDir, FILE_NAME)
            val store = DojoTokenStore(file) { sealer }
            instances[file.absolutePath] = store
            return store
        }

        /** Forgets the cached instance so the next [forContext] reads the file again. Test use only. */
        internal fun dropCachedForTest(context: Context) {
            instances.remove(File(context.applicationContext.noBackupFilesDir, FILE_NAME).absolutePath)
        }

        fun forContext(context: Context): DojoTokenStore {
            val file = File(context.applicationContext.noBackupFilesDir, FILE_NAME)
            return instances.getOrPut(file.absolutePath) { DojoTokenStore(file) }
        }
    }
}
