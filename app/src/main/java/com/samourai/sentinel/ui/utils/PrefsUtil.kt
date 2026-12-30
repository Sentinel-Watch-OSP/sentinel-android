package com.samourai.sentinel.ui.utils

import com.samourai.sentinel.core.access.PinAttemptThrottle
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.samourai.sentinel.core.access.DojoTokenStore
import com.samourai.sentinel.core.access.encryptedPayloadOnDisk
import com.samourai.sentinel.core.access.modernPayloadOnDisk
import com.samourai.sentinel.data.db.appWalletPayloads
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.ui.webview.ExplorerBinding
import org.json.JSONObject
import timber.log.Timber
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.reflect.KMutableProperty
import kotlin.reflect.KProperty
import kotlin.reflect.full.declaredMemberProperties


const val CURRENT_FIAT = "currentFiat"
const val CURRENT_FIAT_SEL = "currentFiatSel"
const val CURRENT_EXCHANGE = "currentExchange"
const val CURRENT_EXCHANGE_SEL = "currentExchangeSel"
const val BLOCK_EXPLORER = "blockExplorer"
const val FIRST_RUN = "1stRun"
const val SIM_IMSI = "IMSI"
const val ENABLE_TOR = "ENABLE_TOR"
const val PIN_HASH = "pinHash"
// Pre-#757 cleartext preference keys; read only to migrate, then removed.
private const val LEGACY_AUTHORIZATION_KEY = "authorization"
private const val LEGACY_REFRESH_TOKEN_KEY = "refreshToken"

/**
 * Not written into a backup. Unlock material stays on the device, and
 * session tokens are re-issued after a Dojo restore. [pinEnabled] is
 * omitted with them so a restore does not claim a PIN it cannot open.
 * The one-shot label-origin flag stays on the device so a restored
 * prefs file cannot skip that migration.
 * The one-shot notification-ask flag is device-local too: the OS
 * permission grant is per-device, so a restored install gets its
 * own single ask, never the donor device's answer.
 * The custom Dojo Bay address and its operator code decide which directory
 * the app trusts, so a restored backup (possibly someone else's) must not
 * change them silently; they stay on the device.
 * Hide as Tasks is device-local: a backup never says whether the icon
 * was hidden, and importing one can never hide it.
 * The wrong-PIN attempt counter is device-local too: a restored backup
 * must not carry or clear a lockout.
 */
val PREFS_OMITTED_FROM_BACKUP = setOf(
    "pinHash",
    "pinEnabled",
    "pinKeyMaterial",
    "pinAttemptState",
    "authorization",
    "refreshToken",
    "autoOriginHandEditsMigrated",
    "notificationPromptDone",
    "dojoBayUrl",
    "dojoBayPinnedCode",
    "dojoReportedVersion",
    "hideAsTasks",
)
const val XPUB = "xpub"
const val SCRAMBLE_PIN = "scramblePin"
const val HAPTIC_PIN = "hapticPin"
const val CURRENT_FEE_TYPE = "currentFeeType"
const val TESTNET = "testnet"
const val USE_RICOCHET = "useRicochet"
const val RICOCHET_STAGGERED = "ricochetStaggeredDelivery"
const val USE_LIKE_TYPED_CHANGE = "useLikeTypedChange"

class PrefsUtil(context: Context) : Preferences(context, "${context.packageName}_preferences") {
    init {
        // #791: lets the PIN throttle read the device boot count.
        PinAttemptThrottle.attachContext(context)
    }
    var currentFiat by stringPref(defaultValue = "")
    var currentExchange by stringPref(defaultValue = "")
    var lastSynced by longPref(defaultValue = 0)
    var enableTor by booleanPref(defaultValue = false)
    var currentFeeType by intPref(defaultValue = 0)
    var haptics by booleanPref(defaultValue = false)
    var streetMode by booleanPref(defaultValue = false)
    // Hide as Tasks. The launcher entries in PackageManager follow this at
    // startup (DisguiseController.repair). Not in backups.
    var hideAsTasks by booleanPref(defaultValue = false, commitWrite = true)
    var balanceDisplayMode by stringPref(defaultValue = "BTC")
    // commitWrite: the wrapped key has to be durable before payload files
    // are rewritten, and apply() can still be sitting in a buffer if the
    // process is killed in that window.
    var pinHash by stringPref(defaultValue = "", commitWrite = true)
    // Argon2id wrap of the payload data key. Empty until a PIN is set
    // with the current format (or an older install is migrated).
    var pinKeyMaterial by stringPref(defaultValue = "", commitWrite = true)
    var displaySecure by booleanPref(defaultValue = false)
    var scramblePin by booleanPref(defaultValue = false)
    var fiatDisabled by booleanPref(defaultValue = false)
    var pinEnabled by booleanPref(defaultValue = false, commitWrite = true)
    // #791: wrong-PIN attempts and lockout, "<attempts>:<lockedUntilMillis>".
    // Written with commit() so a force-stop cannot drop the count. Omitted
    // from backup: see PREFS_OMITTED_FROM_BACKUP. Wiped by clearAll().
    var pinAttemptState by stringPref(defaultValue = "", commitWrite = true)
    // #757: the Dojo access and refresh tokens are not preferences. They
    // live in DojoTokenStore (Keystore-sealed file, never SharedPreferences);
    // both names stay in PREFS_OMITTED_FROM_BACKUP. Read as "" when absent.
    var authorization: String?
        get() = dojoTokens().accessToken
        set(value) {
            notifyChanged(PrefsUtil::authorization)
            dojoTokens().accessToken = value.orEmpty()
        }
    var exchangeSelection by stringPref(defaultValue = "coingecko.com")
    var exchangeRate by longPref(defaultValue = 1L)
    var selectedCurrency by stringPref(defaultValue = "USD")
    var refreshToken: String?
        get() = dojoTokens().refreshToken
        set(value) {
            notifyChanged(PrefsUtil::refreshToken)
            dojoTokens().refreshToken = value.orEmpty()
        }
    var apiEndPoint by stringPref(defaultValue = null)
    // "Paired" is the automatic choice: the paired Dojo's explorer when
    // one is published for this network, otherwise unbound. Legacy
    // Blockstream / Blockchair values are rewritten on read.
    var selectedExplorer by stringPref(defaultValue = "Paired")
    var customExplorerUrl by stringPref(defaultValue = "")

    /**
     * Set by [import] when the backup's custom explorer template
     * was rejected. The lookup is unbound until the user chooses
     * again. Cleared at the start of the next import.
     */
    var importRejectedCustomExplorer: Boolean = false
        private set
    // "Don't show again" for one explorer option, plus the route
    // privacy the user accepted. A worse route asks again. The value
    // is option keys, never an onion, a key, or a lookup id.
    var explorerAdvisoryDismissed by stringPref(defaultValue = "")
    var apiEndPointTor by stringPref(defaultValue = null)

    // Dojo Bay display metadata for the paired Dojo. Snapshot taken from the
    // directory node already in memory at pairing time (no extra requests);
    // keyed by pairing URL so it self-invalidates on re-pair or restore
    // instead of showing a stale label. Display-only.
    var dojoDisplayName by stringPref(defaultValue = null)
    var dojoDisplayFlag by stringPref(defaultValue = null)
    var dojoDisplayUrl by stringPref(defaultValue = null)
    // #256: jurisdiction declared by the directory for this node -
    // display-only, snapshotted beside the trio above, cleared with the
    // pairing (DojoUtility.clearDojo); rides export()/import()
    // reflection like the rest.
    var dojoDisplayJurisdiction by stringPref(defaultValue = null)
    // #250: the directory's network declaration for the paired node
    // ("mainnet"/"testnet") - the one contract-grade network source,
    // unlike the URL whisper. Snapshotted beside the quartet above
    // at directory select time, normalized at read
    // (normalizeDeclaredNetwork), cleared with the pairing. Rides
    // export()/import() reflection like the rest.
    var dojoDisplayNetwork by stringPref(defaultValue = null)
    // #119 Route A / #122: sibling explorer declared by the paired
    // Dojo's pairing payload (optional; absent = no self rung).
    // Snapshot written at the pairing capture sites, restored by
    // DojoUtil.read(), cleared with the pairing. Rides export()/
    // import() reflection like dojoDisplay*; `type` is display-only -
    // disclosure class is host-derived, never type-derived.
    var dojoExplorerUrl by stringPref(defaultValue = null)
    var dojoExplorerType by stringPref(defaultValue = null)
    // The trusted signer of the paired Dojo (DojoBaySignerPin): the full
    // BIP47 payment code that signed the Dojo Bay listing the user paired
    // with, and the pairing URL it was saved for. Written only when a
    // directory pairing commits, cleared by a scan/paste pairing and with
    // the pairing (DojoUtility.clearDojo). Null for manual pairings and for
    // pairings made before it existed. Rides export()/import() like the
    // dojoDisplay* snapshot; it applies only while its URL is the paired one.
    var dojoTrustedSignerCode by stringPref(defaultValue = null)
    var dojoTrustedSignerUrl by stringPref(defaultValue = null)
    // The version the paired Dojo reports in its X-Dojo-Version header. One
    // value, owned by the current pairing: any pairing change clears it
    // (DojoReportedVersion). Not in backups, so a restore reads it fresh
    // from the Dojo.
    var dojoReportedVersion by stringPref(defaultValue = null)
    // Custom Dojo Bay directory base address for the Community Dojos list.
    // Null means the built-in default (DojoBayConstants.BASE_URL), so a
    // change of default reaches everyone who never customized it. Stored
    // only after DojoBaySource.validate(); read through
    // DojoBaySource.effectiveBaseUrl(), which falls back to the default if
    // a stored value no longer validates. Not in backups (see
    // PREFS_OMITTED_FROM_BACKUP); reset by clearAll() on Erase wallet.
    var dojoBayUrl by stringPref(defaultValue = null)
    // The operator payment code the user entered together with the custom
    // Dojo Bay address above (DojoBayAddressDialog); the instance's signed
    // operator.json must verify against it (DojoBayTrust). Saved and reset
    // together with the address. The default address has a built-in pin.
    // Not in backups (see PREFS_OMITTED_FROM_BACKUP).
    var dojoBayPinnedCode by stringPref(defaultValue = null)
    var testnet by booleanPref(defaultValue = false)
    var ricochetStaggeredDelivery by booleanPref(defaultValue = false)
    var useRicochet by booleanPref(defaultValue = false)
    var feeType by intPref(defaultValue = FeeRepository.FEE_NORMAL)
    var offlineMode by booleanPref(defaultValue = false)
    var blockHeight by longPref(defaultValue = 0L)
    var firstRun by booleanPref(defaultValue = true)

    // Whirlpool auto-labeling toggle (#6). Rides export()/import()
    // prefs backup automatically via reflection over declared props.
    var whirlpoolAutoLabels by booleanPref(defaultValue = false)

    // One-shot. Hand edits saved while the origin was still auto:
    // are marked manual so a later sync does not overwrite them.
    // Omitted from backup: see PREFS_OMITTED_FROM_BACKUP.
    var autoOriginHandEditsMigrated by booleanPref(defaultValue = false, commitWrite = true)

    // #404: one-shot notification permission ask. The OS grant
    // is per-device, so the flag never rides a backup - a
    // restored device gets its own single ask. Omitted from
    // backup: see PREFS_OMITTED_FROM_BACKUP.
    var notificationPromptDone by booleanPref(defaultValue = false)

    // "Rescan Xpub" per-key cooldown bookkeeping: a JSON object of
    // {keyFingerprint: epochMillis of the last rescan the Dojo acted on}.
    // Written through RescanCooldown, which also prunes expired entries, so
    // this stays a handful of bytes. Fingerprints rather than public keys -
    // prefs has no business holding key material a second time. Rides
    // export()/import() as a plain string like every other pref.
    var rescanCooldowns by stringPref(defaultValue = null)

    /** Wipes preferences and the sealed Dojo tokens (unpair, erase wallet). */
    override fun clearAll() {
        super.clearAll()
        DojoTokenStore.forContext(appContext).clear()
    }

    /**
     * The sealed token store. A function rather than a property so the
     * reflection in [export] and [import] never sees it.
     */
    private fun dojoTokens(): DojoTokenStore {
        val store = DojoTokenStore.forContext(appContext)
        migrateLegacyDojoTokens(store)
        return store
    }

    /**
     * One-time move of tokens that an earlier version kept in cleartext
     * preferences (keys "authorization" and "refreshToken"): adopt them
     * into the sealed store, then delete the cleartext keys, so a paired
     * Dojo stays signed in across the upgrade. A no-op once the keys are gone.
     */
    private fun migrateLegacyDojoTokens(store: DojoTokenStore) {
        val legacyAccess = readLegacyString(LEGACY_AUTHORIZATION_KEY)
        val legacyRefresh = readLegacyString(LEGACY_REFRESH_TOKEN_KEY)
        if (legacyAccess == null && legacyRefresh == null) return
        store.adoptLegacy(legacyAccess, legacyRefresh)
        removeLegacyKeys(LEGACY_AUTHORIZATION_KEY, LEGACY_REFRESH_TOKEN_KEY)
    }

    fun isAPIEndpointEnabled(): Boolean {
        return !this.apiEndPointTor.isNullOrEmpty() && !this.apiEndPoint.isNullOrEmpty()
    }

    /**
     * True when an unlock step is required, including an install that still has the previous verifier.
     *
     * #790 tripwire: also true when the PIN data is gone from these
     * preferences but payload files on disk are encrypted. Losing or
     * clearing the PIN data must not turn the PIN off: the lock screen and
     * the Export and Erase gates stay, and unlock reports the missing data.
     */
    fun isPinConfigured(): Boolean {
        return !pinKeyMaterial.isNullOrBlank() || !pinHash.isNullOrBlank() || hasEncryptedPayloads()
    }

    /**
     * #790: any wallet payload file on disk is stored encrypted. A function,
     * not a property, so [export] (which reflects over properties) skips it.
     */
    fun hasEncryptedPayloads(): Boolean = encryptedPayloadOnDisk(appWalletPayloads(appContext.filesDir))

    /** #790: any wallet payload file on disk is in the current encrypted format. */
    fun hasModernPayloads(): Boolean = modernPayloadOnDisk(appWalletPayloads(appContext.filesDir))


    /**
     * Creates json object using reflection
     */
    fun export(): JSONObject {
        val clazz = this.javaClass.kotlin
        val payload = JSONObject()
        clazz.declaredMemberProperties.forEach {
            if (it.name in PREFS_OMITTED_FROM_BACKUP) {
                return@forEach
            }
            // Deliberate omission, not JSONObject.NULL (#81 residue):
            // org.json's put(name, null) removes the mapping, so
            // null-valued string prefs (apiEndPoint, apiEndPointTor,
            // dojoDisplay*) are simply absent from the backup.
            // import() iterates payload keys, so absent means "not
            // restored" - readers must use tolerant access (optString);
            // a hard getString on these keys is what crashed #80.
            payload.put(it.name, it.get(this@PrefsUtil))
        }
        return payload
    }

    /**
     * Imports JSON payload and writes to the fields using reflection
     */
    fun import(payload: JSONObject): JSONObject {
        val clazz = this.javaClass.kotlin
        val skip = PREFS_OMITTED_FROM_BACKUP + setOf("apiEndPoint", "apiEndPointTor")
        importRejectedCustomExplorer = false
        payload.keys().forEach { key ->
            clazz.declaredMemberProperties.forEach {
                if (it.name == key && it.name !in skip) {
                    if (it is KMutableProperty<*>) {
                        try {
                            it.setter.call(this@PrefsUtil,payload[key])
                        } catch (e: Exception) {
                        }
                    }
                }
            }
        }
        val scrubbed = ExplorerBinding.scrubImportedExplorer(customExplorerUrl, selectedExplorer)
        importRejectedCustomExplorer = scrubbed.rejected
        if (scrubbed.rejected) {
            customExplorerUrl = scrubbed.customUrl.orEmpty()
            scrubbed.selection?.let { selectedExplorer = it }
        }
        return payload
    }

}


@Suppress("UNCHECKED_CAST", "unused")
abstract class Preferences(private var context: Context, private val name: String? = null) {
    protected val appContext: Context get() = context.applicationContext ?: context

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(name ?: javaClass.simpleName, Context.MODE_PRIVATE)
    }

    private val listeners = CopyOnWriteArrayList<SharedPrefsListener>()

    abstract class PrefDelegate<T>(val prefKey: String?) {
        abstract operator fun getValue(thisRef: Any?, property: KProperty<*>): T
        abstract operator fun setValue(thisRef: Any?, property: KProperty<*>, value: T)
    }

    interface SharedPrefsListener {
        fun onSharedPrefChanged(property: KProperty<*>)
    }

    fun addListener(sharedPrefsListener: SharedPrefsListener) {
        listeners.add(sharedPrefsListener)
    }

    fun removeListener(sharedPrefsListener: SharedPrefsListener) {
        listeners.remove(sharedPrefsListener)
    }

    fun clearListeners() = listeners.clear()

    /** For a value that is not stored by a [PrefDelegate] but should still notify listeners. */
    protected fun notifyChanged(property: KProperty<*>) {
        listeners.forEach { it.onSharedPrefChanged(property) }
    }

    /** A string still held in this preferences file, or null. Used only to migrate it away. */
    protected fun readLegacyString(key: String): String? = prefs.getString(key, null)

    /** Durable removal. A failed commit leaves the keys, and the next read tries again. */
    protected fun removeLegacyKeys(vararg keys: String): Boolean {
        val editor = prefs.edit()
        keys.forEach { editor.remove(it) }
        return editor.commit()
    }

    enum class StorableType {
        String,
        Int,
        Float,
        Boolean,
        Long,
        StringSet
    }

    inner class GenericPrefDelegate<T>(
        prefKey: String? = null,
        private val defaultValue: T?,
        val type: StorableType,
        private val commitWrite: Boolean = false
    ) : PrefDelegate<T?>(prefKey) {
        override fun getValue(thisRef: Any?, property: KProperty<*>): T? =
                when (type) {
                    StorableType.String ->
                        prefs.getString(prefKey ?: property.name, defaultValue as String?) as T?
                    StorableType.Int ->
                        prefs.getInt(prefKey ?: property.name, defaultValue as Int) as T?
                    StorableType.Float ->
                        prefs.getFloat(prefKey ?: property.name, defaultValue as Float) as T?
                    StorableType.Boolean ->
                        prefs.getBoolean(prefKey ?: property.name, defaultValue as Boolean) as T?
                    StorableType.Long ->
                        prefs.getLong(prefKey ?: property.name, defaultValue as Long) as T?
                    StorableType.StringSet ->
                        prefs.getStringSet(prefKey
                                ?: property.name, defaultValue as Set<String>) as T?
                }

        override fun setValue(thisRef: Any?, property: KProperty<*>, value: T?) {
            listeners.forEach { it.onSharedPrefChanged(property) }
            val editor = prefs.edit()
            val key = prefKey ?: property.name
            when (type) {
                StorableType.String -> editor.putString(key, value as String?)
                StorableType.Int -> editor.putInt(key, value as Int)
                StorableType.Float -> editor.putFloat(key, value as Float)
                StorableType.Boolean -> editor.putBoolean(key, value as Boolean)
                StorableType.Long -> editor.putLong(key, value as Long)
                StorableType.StringSet -> editor.putStringSet(key, value as Set<String>)
            }
            if (commitWrite) {
                if (!editor.commit()) {
                    throw IllegalStateException("Could not store $key")
                }
            } else {
                editor.apply()
            }
        }

    }

    fun stringPref(prefKey: String? = null, defaultValue: String? = null, commitWrite: Boolean = false) =
            GenericPrefDelegate(prefKey, defaultValue, StorableType.String, commitWrite)

    fun intPref(prefKey: String? = null, defaultValue: Int = 0) =
            GenericPrefDelegate(prefKey, defaultValue, StorableType.Int)

    fun floatPref(prefKey: String? = null, defaultValue: Float = 0f) =
            GenericPrefDelegate(prefKey, defaultValue, StorableType.Float)

    fun booleanPref(prefKey: String? = null, defaultValue: Boolean = false, commitWrite: Boolean = false) =
            GenericPrefDelegate(prefKey, defaultValue, StorableType.Boolean, commitWrite)

    fun longPref(prefKey: String? = null, defaultValue: Long = 0L) =
            GenericPrefDelegate(prefKey, defaultValue, StorableType.Long)

    fun stringSetPref(prefKey: String? = null, defaultValue: Set<String> = HashSet()) =
            GenericPrefDelegate(prefKey, defaultValue, StorableType.StringSet)


    open fun clearAll() {
        prefs.edit().clear().apply()
    }
}
