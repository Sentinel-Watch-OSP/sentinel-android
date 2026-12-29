package com.samourai.sentinel.data.db

import com.google.gson.reflect.TypeToken
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.PayloadLockedException
import com.samourai.sentinel.helpers.fromJSON
import com.samourai.sentinel.helpers.toJSON
import com.samourai.sentinel.ui.utils.logThreadInfo
import com.samourai.wallet.crypto.AESUtil
import com.samourai.wallet.util.CharSequenceX
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Raised when an existing payload file could not be decrypted or parsed.
 *
 * This is deliberately distinct from "the payload is empty". Conflating the two
 * was the root cause of wallets being silently erased: a failed decrypt looked
 * exactly like "the user has zero collections", and that empty state was then
 * written back over the real data.
 */
open class PayloadReadException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * #786: the payload on disk is no longer the bytes a protected rewrite was
 * derived from (another writer landed in between). Nothing was replaced; the
 * caller re-reads and tries again.
 */
class PayloadChangedException(message: String) : PayloadReadException(message)

/**
 * For managing encrypted and non encrypted app payload files
 * this includes info like collections and its related pubKeys
 * Class itself will handle encryption and decryption when the pin code is set
 */
class PayloadRecord internal constructor(
    private val location: String,
    val name: String,
    private val io: PayloadRecordIo,
) {

    constructor(location: String, name: String) : this(location, name, PlatformPayloadRecordIo)

    companion object {
        /**
         * Per-path write locks. Multiple repositories can hold different
         * PayloadRecord instances pointing at the same file, so the lock
         * must key on the file, never on the instance.
         */
        private val fileLocks = ConcurrentHashMap<String, ReentrantLock>()

        private fun lockFor(target: File): ReentrantLock =
            fileLocks.computeIfAbsent(target.absolutePath) { ReentrantLock() }

        private const val SUFFIX = ".payload"
        internal const val BACKUP_SUFFIX = ".bak"
        internal const val TEMP_SUFFIX = ".tmp"

        /**
         * #786: marker file in the payload folder. It exists while the
         * payloads are protected (PIN enabled or migrated) and is removed
         * only by PIN removal and by Erase. It is the durable signal that
         * the format floor uses when the primary and its siblings give no
         * answer, and it does not depend on the saved settings.
         */
        internal const val PROTECTED_MARKER = ".protected"

        private const val MARK_PREVIOUS = '1'.code
        private const val MARK_CURRENT = '2'.code

        private const val RANK_PLAIN = 0
        private const val RANK_PREVIOUS = 1
        private const val RANK_CURRENT = 2

        /** Format rank of stored bytes: plaintext, previous format, current format. */
        private fun rankOf(raw: String): Int = when {
            PayloadCipher.isModern(raw) -> RANK_CURRENT
            isLegacyOpenSslPayload(raw) -> RANK_PREVIOUS
            else -> RANK_PLAIN
        }
    }

    /** Steps of a protected rewrite, in order. */
    internal enum class RewriteStep {
        STAGE_WRITE,
        STAGE_VERIFY,
        REPLACE,
        REPLACE_VERIFY,
        DROP_BACKUP,
        SWEEP_TEMP,
        SWEEP_BACKUP,
    }

    private fun fault(step: RewriteStep) {
        io.beforeStep(step, file)
    }

    val file = File("${this.location}${File.separatorChar}$name")

    /** Rotated copy of the last known-good payload, used for recovery. */
    internal val backupFile = File(file.path + BACKUP_SUFFIX)

    internal val tempFile = File(file.path + TEMP_SUFFIX)

    /**
     * #208: deletes every on-disk copy of this payload - primary, rotated
     * backup, and any staged temp file. clearDojo previously removed only
     * the primary, leaving the .bak (which still holds the pairing payload
     * and its node API key) on disk after a Dojo removal or network switch.
     *
     * Holds the same per-path lock writeToFile holds, so a delete cannot
     * interleave with a concurrent write's rename-over. Returns true when
     * nothing remains afterward; an absent file counts as gone - deleting
     * a payload that never existed is a no-op success, not an error.
     */
    fun deleteAll(): Boolean {
        lockFor(file).withLock {
            file.delete()
            backupFile.delete()
            tempFile.delete()
        }
        return !file.exists() && !backupFile.exists() && !tempFile.exists()
    }

    inline fun <reified T> write(value: T, replace: Boolean = false) {
        logThreadInfo("Record write")
        if (file.exists()) {
            if (replace) {
                val data = this.read<T>()
                if (data is ArrayList<*>) {
                    (data as ArrayList<*>).addAll(value as Collection<Nothing>)
                    writeToFile(data.toJSON().toString())
                } else {
                    if (value != null) {
                        writeToFile(value.toJSON().toString())
                    }
                }
            } else {
                writeToFile(value?.toJSON().toString())
            }
        } else {
            if (value != null) {
                writeToFile(value.toJSON().toString())
            }
        }
    }

    /**
     * Lenient read. Returns null both when the file is absent and when it cannot
     * be decoded.
     *
     * Prefer [readOrThrow] for any caller that would otherwise treat null as
     * "empty" and persist that assumption.
     */
    inline fun <reified T> read(): T? {
        val itemType = object : TypeToken<T>() {}.type
        return if (file.exists()) {
            try {
                val string = decrypt(file.readText())
                return fromJSON<T>(string, itemType)
            } catch (e: PayloadLockedException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e)
                null
            }
        } else {
            null
        }
    }

    /**
     * Strict read.
     *
     * - Returns null only when no payload has ever been written.
     * - Throws [PayloadReadException] when a payload exists but cannot be
     *   decrypted or parsed, after attempting to fall back to the `.bak` copy.
     */
    inline fun <reified T> readOrThrow(): T? {
        val itemType = object : TypeToken<T>() {}.type
        if (!file.exists()) return null

        val raw = try {
            file.readText()
        } catch (e: Exception) {
            throw PayloadReadException("Unable to read $name", e)
        }

        // An empty file is treated as corrupt rather than as "no data", since a
        // successful write always produces at least a JSON literal.
        if (raw.isNotBlank()) {
            try {
                val decrypted = decrypt(raw)
                val parsed = fromJSON<T>(decrypted, itemType)
                if (parsed != null) return parsed
            } catch (e: PayloadLockedException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Primary payload $name unreadable, attempting backup")
            }
        }

        // Primary is unusable. Try the last known-good backup before giving up.
        val recovered = tryReadBackup<T>(itemType)
        if (recovered != null) {
            Timber.w("Recovered $name from backup")
            return recovered
        }

        throw PayloadReadException(
            "Payload $name exists but could not be decrypted or parsed. " +
                "Refusing to treat this as empty data."
        )
    }

    /** @suppress internal helper for [readOrThrow] */
    inline fun <reified T> tryReadBackup(itemType: java.lang.reflect.Type): T? {
        return try {
            val text = readBackupForRecovery() ?: return null
            fromJSON<T>(text, itemType)
        } catch (e: PayloadLockedException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Backup for $name also unreadable")
            null
        }
    }

    /**
     * #786: decrypted `.bak` for recovery, or null when there is none.
     *
     * The decision uses what is on disk, not only the in-memory PIN state,
     * which is empty before the lock screen has been passed. A `.bak` in an
     * older format than the protection already on disk is never served: a
     * current-format primary rules out a plaintext or previous-format `.bak`,
     * and a previous-format primary rules out a plaintext one. When the
     * primary gives no answer (empty or unreadable), the other payloads in
     * the same folder set the floor. Throws [PayloadReadException] when a
     * `.bak` exists but is refused.
     */
    fun readBackupForRecovery(): String? {
        lockFor(file).withLock {
            if (!backupFile.exists()) return null
            val raw = try {
                backupFile.readText()
            } catch (e: IOException) {
                throw PayloadReadException("Unable to read the backup of $name", e)
            }
            if (raw.isBlank()) return null
            val floor = protectionFloor()
            if (rankOf(raw) < floor) {
                throw PayloadReadException(
                    "Refusing a backup of $name in an older format than the payloads on disk"
                )
            }
            return decrypt(raw)
        }
    }

    /**
     * Lowest format a recovery copy may have, and the lowest format a write
     * may have, from what is on disk. A protected primary decides on its own.
     * Otherwise the protection marker and the other payloads in the folder
     * set the floor, so a blank or damaged primary does not lower it.
     */
    private fun protectionFloor(): Int {
        val primary = try {
            if (file.isFile) file.readText() else ""
        } catch (e: IOException) {
            ""
        }
        val primaryRank = if (primary.isBlank()) RANK_PLAIN else rankOf(primary)
        val marked = markedRank()
        var floor = primaryRank
        if (primaryRank == RANK_PLAIN) {
            floor = marked
            if (floor < RANK_CURRENT) {
                val siblings = file.parentFile
                    ?.listFiles { f -> f.isFile && f.name.endsWith(SUFFIX) && f.name != name }
                    .orEmpty()
                for (sibling in siblings) {
                    val rank = try {
                        rankOf(sibling.readText())
                    } catch (e: IOException) {
                        RANK_PLAIN
                    }
                    if (rank > floor) floor = rank
                }
            }
        }
        // A pure read: the marker is written where protection is put in
        // place (protected rewrite, encrypted write, unlock), never here, so
        // a read or write attempt cannot bring it back after PIN removal.
        return floor
    }

    private val markerFile: File
        get() = File(file.absoluteFile.parentFile, PROTECTED_MARKER)

    /** Format rank recorded in the marker: 0 when there is none, 1 previous format, 2 current. */
    internal fun markedRank(): Int {
        val marker = markerFile
        if (!marker.isFile) return RANK_PLAIN
        return try {
            when (marker.readBytes().firstOrNull()?.toInt()) {
                MARK_PREVIOUS -> RANK_PREVIOUS
                else -> RANK_CURRENT
            }
        } catch (e: IOException) {
            // Present but unreadable: treat it as the strongest signal.
            RANK_CURRENT
        }
    }

    /**
     * Records that the payloads are protected in at least format [rank]
     * (previous or current) and syncs the marker file. Never
     * lowers an existing mark. Throws [IOException] when that could not be done.
     */
    internal fun markProtected(rank: Int = RANK_CURRENT) {
        if (rank <= RANK_PLAIN || markedRank() >= rank) return
        val marker = markerFile
        marker.parentFile?.mkdirs()
        FileOutputStream(marker).use { it.write(if (rank == RANK_CURRENT) MARK_CURRENT else MARK_PREVIOUS) }
        // The folder entry is made durable by the folder sync that follows
        // the rename in rewriteProtected; a marker that is lost is derived again.
        io.syncFile(marker)
    }

    /** [markProtected], for callers that must not fail because the marker could not be written. */
    internal fun markProtectedQuietly(rank: Int = RANK_CURRENT) {
        try {
            markProtected(rank)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Could not record that the payloads are protected")
        }
    }

    /** Removes the protection marker. Returns true when it is gone. */
    internal fun clearProtectionMarker(): Boolean {
        val marker = markerFile
        if (!marker.exists()) return true
        io.delete(marker)
        if (marker.exists()) return false
        syncFolder()
        return true
    }

    /**
     * Raw bytes of the primary, read under the per-file lock, or null when
     * there is no payload. Pair with [rewriteProtected] as its expected value.
     */
    fun readRaw(): String? {
        lockFor(file).withLock {
            if (!file.exists() || file.length() == 0L) return null
            return file.readText()
        }
    }

    /** @suppress exposes the private location for inline functions */
    fun location(): String = location

    /**
     * Atomically persists [value].
     *
     * Writes to a temp file, then renames over the target. `File.writeText`
     * truncates in place, so a failure partway through a direct write could
     * leave a truncated or empty payload - which previously presented as
     * "all wallets deleted".
     *
     * [keepBackup] copies the current file to `.bak` first. PIN removal
     * passes false so the previous ciphertext is not left beside the
     * plaintext file.
     *
     * #786: without the data key, plaintext is never written while the
     * payloads are protected on disk: not over an encrypted primary, and
     * not when the primary is blank but the folder is marked protected or
     * holds another protected payload. In-memory PIN state is empty before
     * the lock screen, so the decision uses what is on disk. PIN removal
     * writes through [writeForPinRemoval] instead.
     */
    fun writeToFile(value: String, keepBackup: Boolean = true) {
        // #787: hold the in-memory key for the whole write. The idle lock
        // does not clear it until this returns, and a paused session
        // refuses the write before any byte changes.
        val session = AccessFactory.getInstance(null).payloadSession
        if (!session.enter()) throw PayloadLockedException()
        try {
            // Serialize all writers to the same file. Without this, two
            // concurrent writers share the fixed-name tmp file: one rename
            // consumes it and the other's fallback copy then crashes with
            // NoSuchFileException (seen post-update on fee.payload).
            lockFor(file).withLock {
                val encrypted = encrypt(value)
                if (rankOf(encrypted) == RANK_PLAIN && protectionFloor() > RANK_PLAIN) {
                    throw PayloadReadException(
                        "Refusing to write $name unprotected over an encrypted payload"
                    )
                }
                persistLocked(encrypted, keepBackup)
                if (rankOf(encrypted) == RANK_CURRENT) {
                    markProtectedQuietly(RANK_CURRENT)
                }
            }
        } finally {
            session.exit()
        }
    }

    /**
     * #786: PIN removal. Replaces the primary with [plain] only when it
     * still holds [expectedRaw], the bytes [plain] was read from, checked
     * under the file lock. If a newer write landed, nothing is replaced and
     * [PayloadChangedException] is thrown so the caller can read again.
     * The previous ciphertext is not kept as `.bak`.
     */
    internal fun writeForPinRemoval(expectedRaw: String, plain: String) {
        lockFor(file).withLock {
            fault(RewriteStep.STAGE_WRITE)
            checkUnchanged(expectedRaw)
            persistLocked(plain, keepBackup = false)
        }
    }

    /** Writes [encrypted] (already in its final form). The caller holds the file lock. */
    private fun persistLocked(encrypted: String, keepBackup: Boolean) {
        if (!file.parentFile.exists()) {
            file.parentFile.mkdirs()
        }

        // Preserve the current good payload before we touch anything.
        if (keepBackup && file.exists() && file.length() > 0) {
            try {
                file.copyTo(backupFile, overwrite = true)
            } catch (e: Exception) {
                Timber.e(e, "Could not refresh backup for $name")
            }
        }

        try {
            tempFile.writeText(encrypted)
            // Keeps a power cut from leaving a truncated primary. A
            // filesystem that rejects the sync must not stop ordinary writes.
            try {
                io.syncFile(tempFile)
            } catch (e: IOException) {
                Timber.w(e, "Could not sync the staged write of $name")
            }

            // Verify the temp file is readable before we let it replace the original.
            if (tempFile.readText() != encrypted) {
                throw PayloadReadException("Verification of staged write for $name failed")
            }

            if (!tempFile.renameTo(file)) {
                // renameTo can fail across some filesystems; fall back to
                // a copy. The tmp file legitimately no longer exists only
                // if another (now serialized) writer consumed it.
                if (tempFile.exists()) {
                    tempFile.copyTo(file, overwrite = true)
                    tempFile.delete()
                } else if (!file.exists()) {
                    throw PayloadReadException(
                        "Unable to write $name: staging file vanished"
                    )
                }
            }
            if (!keepBackup) {
                backupFile.delete()
            }
        } catch (e: Exception) {
            tempFile.delete()
            if (e is PayloadReadException) throw e
            throw PayloadReadException("Unable to write $name", e)
        }
    }

    /**
     * #786: rewrite used when a PIN is enabled or a previous format is
     * migrated to the current one (keepBackup=false).
     *
     * The file being replaced is plaintext or the previous format, so it
     * is never copied to `.bak`. The order keeps one readable copy at
     * every point:
     *
     * 1. Stage the encrypted bytes in `.tmp` and prove they decrypt back
     *    to [value] with the unlocked data key.
     * 2. Rename `.tmp` over the primary. This is atomic, and there is no
     *    copy fallback, so a failed rename leaves the old primary as it was.
     * 3. Prove the primary now decrypts to [value].
     * 4. Only then remove `.bak` (it may hold the old plaintext or
     *    previous-format bytes) and any stale `.tmp`.
     *
     * The staged file is synced before the rename, and the folder is synced
     * after it, before `.bak` goes, so the order also holds across a power
     * cut and not only a process death.
     *
     * [expectedRaw] is the primary [value] was derived from (see [readRaw]).
     * If the primary no longer holds those bytes, a newer write landed in
     * between: nothing is replaced and [PayloadChangedException] is thrown,
     * so the caller can re-read instead of writing back a stale value.
     *
     * A failure in steps 1 to 3 throws [PayloadReadException] and leaves
     * `.bak` untouched. If `.bak` cannot be unlinked in step 4 it is emptied
     * in place and the unlink retried; anything left is retried by
     * [dropUnprotectedLeftovers] on the next unlock.
     *
     * Ordinary writes keep using [writeToFile] and its `.bak` rotation.
     */
    fun rewriteProtected(expectedRaw: String, value: String) {
        // #787: same hold as [writeToFile]. The verify reads use the key
        // that encrypted the staged bytes.
        val session = AccessFactory.getInstance(null).payloadSession
        if (!session.enter()) throw PayloadLockedException()
        try {
        lockFor(file).withLock {
            checkUnchanged(expectedRaw)
            val encrypted = encrypt(value)
            if (!PayloadCipher.isModern(encrypted)) {
                throw PayloadReadException("Refusing to rewrite $name without the data key")
            }
            try {
                file.parentFile?.mkdirs()
                fault(RewriteStep.STAGE_WRITE)
                FileOutputStream(tempFile).use { out ->
                    out.write(encrypted.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                io.syncFile(tempFile)
                fault(RewriteStep.STAGE_VERIFY)
                val staged = tempFile.readText()
                if (staged != encrypted || decrypt(staged) != value) {
                    throw PayloadReadException("Verification of staged rewrite for $name failed")
                }
                checkUnchanged(expectedRaw)
                // Before the first protected primary exists, so every
                // protected era has the marker.
                markProtected()
                fault(RewriteStep.REPLACE)
                if (!io.rename(tempFile, file)) {
                    throw PayloadReadException("Unable to replace $name")
                }
            } catch (e: PayloadLockedException) {
                tempFile.delete()
                throw e
            } catch (e: Exception) {
                tempFile.delete()
                if (e is PayloadReadException) throw e
                throw PayloadReadException("Unable to rewrite $name", e)
            }
            val written = try {
                fault(RewriteStep.REPLACE_VERIFY)
                decrypt(file.readText())
            } catch (e: PayloadLockedException) {
                throw e
            } catch (e: Exception) {
                throw PayloadReadException("Rewritten $name could not be read back", e)
            }
            if (written != value) {
                throw PayloadReadException("Rewritten $name did not read back")
            }
            if (!syncFolder()) {
                // The rename may not be on the medium yet; keep .bak as the
                // other copy. The next unlock syncs and removes it.
                return@withLock
            }
            try {
                fault(RewriteStep.DROP_BACKUP)
                if (!removeBackup()) {
                    Timber.w("Could not remove the previous backup of $name")
                }
                tempFile.delete()
                syncFolder()
            } catch (e: IOException) {
                Timber.w(e, "Could not remove the previous backup of $name")
            } catch (e: SecurityException) {
                Timber.w(e, "Could not remove the previous backup of $name")
            }
        }
        } finally {
            session.exit()
        }
    }

    private fun checkUnchanged(expectedRaw: String) {
        val current = if (file.exists()) file.readText() else ""
        if (current != expectedRaw) {
            throw PayloadChangedException("$name changed since it was read; not replaced")
        }
    }

    /** Syncs the folder entry (rename or unlink). False when it could not be confirmed. */
    private fun syncFolder(): Boolean {
        val dir = file.absoluteFile.parentFile ?: return false
        return try {
            io.syncDirectory(dir)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Could not sync the folder of $name")
            false
        }
    }

    /**
     * Unlinks `.bak`. When the unlink fails, the file is emptied in place
     * (that needs write access to the file only, while an unlink needs it on
     * the folder) and the unlink is tried again. Returns true when no `.bak`
     * with content is left.
     */
    private fun removeBackup(): Boolean {
        if (!backupFile.exists() || io.delete(backupFile)) return true
        try {
            FileOutputStream(backupFile, false).use { it.fd.sync() }
        } catch (e: IOException) {
            Timber.w(e, "Could not empty the previous backup of $name")
        }
        if (io.delete(backupFile)) return true
        return !backupFile.exists() || backupFile.length() == 0L
    }

    /**
     * #786: removes copies that earlier versions could leave beside a
     * protected payload: a `.bak` that is plaintext or in the previous
     * format (PIN enable and migration used to rotate the unprotected file
     * into `.bak`), and any stale `.tmp`.
     *
     * Runs only after the live file has been proven to decrypt with the
     * unlocked data key, so it never removes the only readable copy. A
     * `.bak` already in the current format is kept: it is the normal
     * recovery copy. Safe to call on every unlock; once nothing is left it
     * only checks that `.bak` and `.tmp` are absent or current.
     *
     * Returns true when no unprotected leftover remains.
     */
    fun dropUnprotectedLeftovers(): Boolean {
        lockFor(file).withLock {
            if (!backupFile.exists() && !tempFile.exists()) return true
            val liveReadable = try {
                file.isFile && file.length() > 0 && file.readText().let {
                    PayloadCipher.isModern(it) && decrypt(it).isNotEmpty()
                }
            } catch (e: PayloadLockedException) {
                throw e
            } catch (e: Exception) {
                false
            }
            if (!liveReadable) {
                // The leftover may be the only readable copy.
                return false
            }
            try {
                fault(RewriteStep.SWEEP_TEMP)
                // .tmp is never read; the lock means no write is staging it.
                if (tempFile.exists()) tempFile.delete()
                fault(RewriteStep.SWEEP_BACKUP)
                if (backupFile.exists() && !isCurrentFormat(backupFile)) {
                    // The live file may come from a rewrite whose folder
                    // sync did not complete: make it durable first.
                    if (syncLiveFile() && syncFolder()) {
                        removeBackup()
                        syncFolder()
                    }
                }
            } catch (e: IOException) {
                Timber.w(e, "Could not remove leftovers of $name")
            } catch (e: SecurityException) {
                Timber.w(e, "Could not remove leftovers of $name")
            }
            return !tempFile.exists() && !hasUnprotectedBackup()
        }
    }

    private fun syncLiveFile(): Boolean {
        return try {
            io.syncFile(file)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Could not sync $name")
            false
        }
    }

    private fun hasUnprotectedBackup(): Boolean {
        return backupFile.exists() && backupFile.length() > 0 && !isCurrentFormat(backupFile)
    }

    private fun isCurrentFormat(target: File): Boolean {
        return try {
            PayloadCipher.isModern(target.readText())
        } catch (e: IOException) {
            false
        }
    }

    private fun encrypt(value: String): String {
        // Copy the key so a later wipe of the static array cannot tear
        // a write that already passed [PayloadSession.enter].
        val session = AccessFactory.getInstance(null).payloadSession
        if (!session.enter()) throw PayloadLockedException()
        try {
            val access = AccessFactory.getInstance(null)
            val key = access.dataKey?.copyOf()
            try {
                if (key != null && key.isNotEmpty()) {
                    return PayloadCipher.encrypt(value, key)
                }
                // A PIN-configured process writes with the data key. The previous
                // format is still readable, but new bytes are not written that way.
                if (access.isPinProtected || !access.pin.isNullOrEmpty()) {
                    throw PayloadReadException(
                        "Refusing to write $name without the data key while a PIN is configured"
                    )
                }
                return value
            } finally {
                key?.fill(0)
            }
        } finally {
            session.exit()
        }
    }

    fun decrypt(value: String): String {
        val session = AccessFactory.getInstance(null).payloadSession
        if (!session.enter()) throw PayloadLockedException()
        try {
            val access = AccessFactory.getInstance(null)
            if (PayloadCipher.isModern(value)) {
                val key = access.dataKey?.copyOf()
                try {
                    if (key == null || key.isEmpty()) {
                        throw PayloadReadException(
                            "Payload $name is encrypted but the data key is not unlocked"
                        )
                    }
                    return PayloadCipher.decrypt(value, key)
                } finally {
                    key?.fill(0)
                }
            }
            if (isLegacyOpenSslPayload(value)) {
                val pin = access.pin
                if (pin.isNullOrEmpty()) {
                    throw PayloadReadException(
                        "Payload $name is encrypted but the PIN is not unlocked"
                    )
                }
                return AESUtil.decryptSHA256(value, CharSequenceX(pin), AESUtil.DefaultPBKDF2HMACSHA256Iterations)
            }
            if (access.isPinProtected || access.dataKey != null) {
                throw PayloadReadException(
                    "Refusing to read an unprotected $name while a PIN is configured"
                )
            }
            return value
        } finally {
            session.exit()
        }
    }

}
