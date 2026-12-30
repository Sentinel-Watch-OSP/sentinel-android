package com.samourai.sentinel.ui.views

import com.samourai.sentinel.core.access.AccessFactory

/**
 * One-shot PIN for the unlock pad ([LockScreenDialog.PURPOSE_UNLOCK]).
 * That pad offers a [CharArray] here instead of putting the PIN in the
 * fragment result. Idle lock clears it with the other in-memory secrets.
 */
internal object PinHandoff {
    private val lock = Any()
    private var pending: CharArray? = null

    fun offer(chars: CharArray) {
        val copy = chars.copyOf()
        synchronized(lock) {
            pending?.fill('\u0000')
            pending = copy
        }
    }

    fun take(): CharArray {
        synchronized(lock) {
            val chars = pending ?: CharArray(0)
            pending = null
            return chars
        }
    }

    fun clear() {
        synchronized(lock) {
            pending?.fill('\u0000')
            pending = null
        }
    }
}

/**
 * #787. Digits typed on the PIN pad. [clear] and [backspace] overwrite
 * the dropped characters. Shortening a [StringBuilder] leaves them in
 * its backing array.
 */
internal class PinBuffer(
    private val capacity: Int = AccessFactory.MAX_PIN_LENGTH,
) {
    private val chars = CharArray(capacity)
    var length: Int = 0
        private set

    fun isEmpty(): Boolean = length == 0

    fun isNotEmpty(): Boolean = length > 0

    fun append(digit: Char) {
        if (length >= capacity) return
        chars[length] = digit
        length++
    }

    fun backspace() {
        if (length == 0) return
        length--
        chars[length] = '\u0000'
    }

    fun clear() {
        chars.fill('\u0000')
        length = 0
    }

    /** Digits currently held. The buffer is left as it is. */
    fun copyChars(): CharArray {
        val copy = CharArray(length)
        if (length > 0) {
            System.arraycopy(chars, 0, copy, 0, length)
        }
        return copy
    }

    /** A String for the one hand-off to the unlock listener. The buffer stays. */
    fun snapshot(): String {
        if (length == 0) return ""
        val copy = CharArray(length)
        System.arraycopy(chars, 0, copy, 0, length)
        val text = String(copy)
        copy.fill('\u0000')
        return text
    }

    /** What the buffer still holds, including overwritten slots. For tests. */
    internal fun retained(): String = String(chars)
}
