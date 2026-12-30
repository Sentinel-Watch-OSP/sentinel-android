package com.samourai.sentinel.ui.adapters

import android.content.res.ColorStateList
import android.widget.ImageView
import com.samourai.sentinel.R

/**
 * #642: the per-collection visual identity already resolved on
 * the home list. A wallet-import collection gets the Ashigaru
 * logo with no tint; every other collection gets the generic
 * wallet glyph tinted #E4E4E4. No new assets or storage: the
 * only input is [isImportFromWallet].
 */
data class CollectionIcon(
    val drawableRes: Int,
    val tintColor: Int?,
)

fun collectionIcon(isImportFromWallet: Boolean): CollectionIcon =
    if (isImportFromWallet) {
        CollectionIcon(R.drawable.ic_ashigaru_logo, tintColor = null)
    } else {
        CollectionIcon(R.drawable.ic_baseline_wallet_24, tintColor = 0xFFE4E4E4.toInt())
    }

fun bindCollectionIcon(view: ImageView, isImportFromWallet: Boolean) {
    val icon = collectionIcon(isImportFromWallet)
    view.imageTintList = icon.tintColor?.let { ColorStateList.valueOf(it) }
    view.setImageResource(icon.drawableRes)
}
