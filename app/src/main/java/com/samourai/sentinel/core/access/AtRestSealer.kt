package com.samourai.sentinel.core.access

import timber.log.Timber
import java.security.GeneralSecurityException
import java.security.SecureRandom
import kotlin.coroutines.cancellation.CancellationException

/**
 * Optional outer seal around the PIN-wrapped data key.
 * A sealer that does not transform bytes reports [seals] false.
 */
interface AtRestSealer {
    val seals: Boolean
    fun seal(plain: ByteArray): ByteArray
    fun open(sealed: ByteArray): ByteArray
}

/** No outer seal by design. Used by tests that do not exercise the seal. */
object NoAtRestSealer : AtRestSealer {
    override val seals: Boolean = false
    override fun seal(plain: ByteArray): ByteArray = plain.copyOf()
    override fun open(sealed: ByteArray): ByteArray = sealed.copyOf()
}

/**
 * #790: the device keystore could not seal in this process. Unlike
 * [NoAtRestSealer] this never passes bytes through: [seal] and [open]
 * refuse, so no caller can mistake it for a working seal. [reason] is the
 * failure class name only, never key material.
 */
class UnavailableAtRestSealer(val reason: String) : AtRestSealer {
    override val seals: Boolean = false
    override fun seal(plain: ByteArray): ByteArray = throw SealUnavailableException()
    override fun open(sealed: ByteArray): ByteArray = throw SealUnavailableException()
}

object AtRestSealers {
    private const val PROBE_TOKEN_LEN = 16
    private val probeRandom = SecureRandom()

    /**
     * Android Keystore when this process can use it. Otherwise an
     * [UnavailableAtRestSealer], which callers see as `seals == false`:
     * [PinVault] then records the wrap as unsealed (a durable state the
     * app warns about and re-seals on a later unlock), and
     * [DojoTokenStore] keeps tokens in memory only.
     *
     * The round trip runs under a separate probe alias, so probing never
     * creates the key under [alias]. A key that has gone missing is then
     * reported when a sealed value is opened ([SealKeyLostException])
     * instead of being replaced by a fresh key that can never open it.
     */
    fun deviceDefault(alias: String = AndroidKeystoreSealer.ALIAS): AtRestSealer =
        probe(
            factory = { AndroidKeystoreSealer(alias) },
            tester = { AndroidKeystoreSealer(alias + AndroidKeystoreSealer.PROBE_SUFFIX) },
        )

    /**
     * Seal and open a token once with the sealer from [factory] (or with
     * the sealer [tester] returns for it), and return the sealer from
     * [factory] when that works.
     *
     * Exceptions are treated as "keystore unavailable": vendor keystores
     * throw a range of checked and runtime exceptions here, and a crash
     * at this point would stop the lock screen from opening at all, so
     * the catch is not narrowed to a list. A broken vendor keystore can
     * also throw a [LinkageError] (missing native library or class, a
     * failed static initializer) or an [AssertionError]; those are
     * mapped to unavailable too, which still fails closed because
     * [UnavailableAtRestSealer] refuses bytes. A [CancellationException]
     * and a [VirtualMachineError] (out of memory, stack overflow) are
     * never treated as a missing keystore: both propagate.
     */
    internal fun probe(
        factory: () -> AtRestSealer,
        tester: (AtRestSealer) -> AtRestSealer,
    ): AtRestSealer {
        return try {
            val sealer = factory()
            val checked = tester(sealer)
            // Random per probe, so the probe never seals a fixed value.
            val token = ByteArray(PROBE_TOKEN_LEN).also { probeRandom.nextBytes(it) }
            val opened = checked.open(checked.seal(token))
            if (opened.contentEquals(token)) {
                sealer
            } else {
                Timber.w("Device keystore seal did not round-trip")
                UnavailableAtRestSealer("RoundTripMismatch")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (e: Exception) {
            unavailable(e)
        } catch (e: LinkageError) {
            unavailable(e)
        } catch (e: AssertionError) {
            unavailable(e)
        }
    }

    internal fun probe(factory: () -> AtRestSealer): AtRestSealer = probe(factory, { it })

    /**
     * Runs a keystore call whose failure must not crash the caller, with
     * the same mapping as [probe]: [fallback] for an exception, a
     * [LinkageError] or an [AssertionError]; [CancellationException] and
     * [VirtualMachineError] propagate. Logs the failure class only.
     */
    internal inline fun <T> keystoreCall(what: String, fallback: T, block: () -> T): T {
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (e: Exception) {
            Timber.w("%s failed: %s", what, e.javaClass.simpleName)
            fallback
        } catch (e: LinkageError) {
            Timber.w("%s failed: %s", what, e.javaClass.simpleName)
            fallback
        } catch (e: AssertionError) {
            Timber.w("%s failed: %s", what, e.javaClass.simpleName)
            fallback
        }
    }

    private fun unavailable(e: Throwable): UnavailableAtRestSealer {
        Timber.w("Device keystore unavailable: %s", e.javaClass.simpleName)
        return UnavailableAtRestSealer(e.javaClass.simpleName)
    }
}

class SealUnavailableException(cause: Throwable? = null) :
    Exception("Stored key seal is unavailable", cause)

/**
 * The keystore key that sealed a value is gone (an OEM keystore wipe, or
 * app data moved to another device), or no longer opens it. Retrying
 * cannot help: the sealed value has to be replaced, for example from a
 * backup. A [GeneralSecurityException], so callers that drop an
 * unreadable sealed value on any security exception still do.
 */
class SealKeyLostException(cause: Throwable? = null) :
    GeneralSecurityException("Keystore key for this seal is gone", cause)

/**
 * The keystore key is present, but the sealed value no longer verifies
 * under it. That is a damaged value (or a damaged key), which a bit flip
 * in storage causes just as well as a keystore fault, so callers must not
 * blame the keystore alone. Still a [GeneralSecurityException], so
 * callers that drop an unreadable sealed value on any security exception
 * still do.
 */
class SealDamagedException(cause: Throwable? = null) :
    GeneralSecurityException("Sealed value did not verify", cause)
