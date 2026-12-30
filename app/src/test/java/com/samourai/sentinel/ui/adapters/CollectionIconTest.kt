package com.samourai.sentinel.ui.adapters

import com.samourai.sentinel.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #642: the home-list collection icon identity, pinned without
 * Android view machinery. The destination picker and the
 * collections list both bind through this helper so the two
 * surfaces cannot drift.
 */
class CollectionIconTest {

    @Test
    fun `a wallet import uses the untinted Ashigaru logo`() {
        val icon = collectionIcon(isImportFromWallet = true)
        assertEquals(R.drawable.ic_ashigaru_logo, icon.drawableRes)
        assertNull(icon.tintColor)
    }

    @Test
    fun `a plain collection uses the wallet glyph tinted E4E4E4`() {
        val icon = collectionIcon(isImportFromWallet = false)
        assertEquals(R.drawable.ic_baseline_wallet_24, icon.drawableRes)
        assertEquals(0xFFE4E4E4.toInt(), icon.tintColor)
    }
}
