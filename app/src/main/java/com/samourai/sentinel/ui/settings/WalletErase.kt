package com.samourai.sentinel.ui.settings

import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.KeystoreSealMarker
import com.samourai.sentinel.core.access.SealMarker
import com.samourai.sentinel.ui.dojo.CommunityDojoCache
import com.samourai.sentinel.ui.dojo.PayNymCache
import com.samourai.sentinel.ui.dojo.gapprobe.FoundBeyondStore
import com.samourai.sentinel.ui.dojo.gapprobe.FoundReadHealth
import com.samourai.sentinel.data.db.LegacySentinelDat
import com.samourai.sentinel.data.db.appWalletPayloads
import com.samourai.sentinel.ui.utils.PrefsUtil
import timber.log.Timber
import java.io.File
import java.util.concurrent.CancellationException

/**
 * The wipe behind Settings > Erase, and behind the lock screen's erase
 * action when the saved PIN data cannot be used (#790). Blocking: call it
 * off the main thread. The steps and their order are the ones Erase has
 * always run; the store-backed ones are passed in so a caller that holds
 * those stores supplies them.
 *
 * @param eraseStoredRows removes the Room rows.
 * @param erasePayloadFiles deletes the payload files, primary, .bak and .tmp.
 * @param clearDojo disconnects the Dojo and deletes its stored payload.
 * @param resetCollections resets the in-memory collections and UTXO notes.
 * @param foundBeyond supplies the store of addresses found past the gap
 * limit; it is forgotten here, in memory and on disk, with the read-health
 * flags that go with it.
 */
internal fun eraseWalletData(
    payloadFilesDir: File,
    noBackupDir: File,
    prefsUtil: PrefsUtil,
    eraseStoredRows: () -> Unit,
    /** Deletes every on-disk copy of the payload files (`erasePayloadFiles`). */
    erasePayloadFiles: () -> Unit,
    clearDojo: () -> Unit,
    resetCollections: () -> Unit,
    foundBeyond: () -> FoundBeyondStore = { FoundBeyondStore.shared },
    marker: SealMarker = KeystoreSealMarker(),
    access: AccessFactory = AccessFactory.getInstance(null),
    /** #817: old `sentinel.dat`, when the caller has a context to point at it. */
    legacySentinel: LegacySentinelDat? = null,
) {
    // The saved Community Dojos list goes
    // first, so a later step that throws
    // cannot leave it behind;
    // prefs.clearAll() below resets the Dojo
    // Bay address and its code.
    try {
        CommunityDojoCache.forDirectory(noBackupDir).clear()
    } catch (e: Exception) {
        Timber.e(e, "Erase: could not delete the saved Community Dojos list")
    }
    // The PayNym avatars and names looked up
    // for pre-pair dialogs go with it.
    try {
        PayNymCache.forDirectory(noBackupDir).clear()
    } catch (e: Exception) {
        Timber.e(e, "Erase: could not delete the PayNym cache")
    }
    eraseStoredRows()
    clearDojo()
    KeyRegistrationBurst.discardFailedPaths()
    // #790: the encrypted payloads go before the
    // PIN data, so a process death in between
    // cannot leave encrypted files with no PIN
    // (which keeps the app locked). The second
    // pass below catches later empty writes.
    erasePayloadFiles()
    removeLegacySentinel(legacySentinel)
    prefsUtil.clearAll()
    marker.clear()
    // Clear the PIN state BEFORE reset() so the
    // resulting empty payload is written in the
    // same (plaintext) form it will be read back in.
    access.clearDataKey()
    access.pin = null
    access.setPinProtected(false)
    resetCollections()
    // Gap probe: the found addresses go too, in memory as well as on
    // disk, so the cached list is never written back. A store that
    // cannot be opened must not stop the rest of the erase.
    try {
        foundBeyond().forgetAll()
    } catch (e: Exception) {
        Timber.e("Erase: could not forget the found addresses: %s", e.javaClass.simpleName)
    }
    FoundReadHealth.clearAll()
    // #298: erase the payload files too - reset()
    // and clearAll() above persist asynchronously
    // and their empty writes may land after this,
    // which is fine: rotation needs an existing
    // primary, and by now there is none. What
    // reappears is the cleared state with nothing
    // behind it.
    erasePayloadFiles()
    removeLegacySentinel(legacySentinel)
}

/** #817: erase is an explicit request to delete wallet data, so this copy goes too. */
private fun removeLegacySentinel(dat: LegacySentinelDat?) {
    if (dat == null) return
    try {
        if (!dat.remove()) {
            Timber.w("Erase: the old wallet file remains on disk")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e, "Erase: could not delete the old wallet file")
    }
}

/**
 * #298: deletes every on-disk copy of every payload under app_wallet:
 * primary, rotated .bak and any staged .tmp, for all four stores
 * (collections, dojo, utxo.meta, fee). Same deletes as the Settings
 * fragment's own `erasePayloadFiles`, including clearing the protection
 * marker first; the lock screen erase has no fragment, so it uses this one.
 *
 * Failures are logged, not propagated: the data is already gone
 * logically at this point, and a failed delete must not turn a
 * completed wipe into a reported error.
 */
internal fun eraseWalletPayloadFiles(filesDir: File) {
    // #786: the PIN settings are gone, so the folder is no longer
    // marked as protected. Left behind, the marker would refuse every
    // plaintext write of the next wallet. It goes before the payloads:
    // while they are still encrypted, they set the floor themselves.
    try {
        if (appWalletPayloads(filesDir).firstOrNull()?.clearProtectionMarker() == false) {
            Timber.w("Erase: the protection marker remains on disk")
        }
    } catch (e: Exception) {
        Timber.e(e, "Erase: could not clear the protection marker")
    }
    appWalletPayloads(filesDir).forEach { record ->
        try {
            if (!record.deleteAll()) {
                Timber.w("Erase: copies of ${record.name} remain on disk")
            }
        } catch (e: Exception) {
            Timber.e(e, "Erase: could not delete payload ${record.name}")
        }
    }
}
