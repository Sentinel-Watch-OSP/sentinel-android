package com.samourai.sentinel.ui.adapters

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.AsyncListDiffer
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.samourai.sentinel.R
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.ui.adapters.CollectionsAdapter.CollectionHolder
import com.samourai.sentinel.ui.utils.Preferences
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.util.BalanceDisplayFormatter
import com.samourai.sentinel.util.BalanceDisplayMode
import com.samourai.sentinel.util.StreetModeDisplay
import com.samourai.sentinel.util.MonetaryUtil
import com.samourai.sentinel.util.figuresFor
import org.bitcoinj.core.Coin
import org.koin.java.KoinJavaComponent
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber
import java.math.BigInteger
import java.nio.ByteBuffer
import java.text.DecimalFormat
import java.util.UUID
import kotlin.reflect.KProperty


class
CollectionsAdapter : RecyclerView.Adapter<CollectionHolder>() {

    // #444: drag-to-reorder, gated per host. Home enables it (setDragEnabled(true));
    // the choose-collection sheet and the sweep picker never do - they serve
    // the stacked layout and no ItemTouchHelper is attached there, so the
    // handle view only ever binds on Home rows.
     private var onClickListener: (PubKeyCollection) -> Unit = {};
     private var layoutType: LayoutType = LayoutType.ROW;
    // #444: started by the handle view (and by a long-press on the row,
    // ItemTouchHelper's isLongPressDragEnabled default) - never by a plain tap.
    private var onStartDrag: ((RecyclerView.ViewHolder) -> Unit)? = null;
    // #444: whether this adapter's rows may start a drag at all. Off by default,
    // so a sheet adapter that never opted in cannot start one even if a helper
    // were attached by mistake.
    private var dragEnabled: Boolean = false;
     private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java)

    // #429: grey-out rendering constants. The dim rides the row's
    // CONTENT views (dimRowContent), not itemView.alpha - the item
    // animator owns that (SlideInItemAnimator zeroes and re-springs
    // it on adds; the change cross-fade animates it to 1f), so a
    // bind-time itemView dim did not survive a data pass (device
    // leg 2: pull-to-refresh whitened greyed rows). An informative
    // state, not a gate: rows stay clickable for view-only access.
    private val ALPHA_NORMAL = 1f
    private val ALPHA_GREYED = 0.38f

    /**
     * #429: live re-render on a network flip. AsyncListDiffer sees
     * identical items when only the testnet pref changed, so nothing
     * rebinds on its own (#235 class). Registered on attach and
     * removed on detach - the sheet recreates its adapter per
     * open (#216), so an init-registered listener would accumulate
     * on PrefsUtil. The delegate fires listeners BEFORE the value
     * lands, so the rebind posts to the main handler: by the time
     * it runs, the pref reads fresh.
     */
    private val testnetChangeListener = object : Preferences.SharedPrefsListener {
        override fun onSharedPrefChanged(property: KProperty<*>) {
            if (property.name != "testnet") return
            Handler(Looper.getMainLooper()).post { notifyDataSetChanged() }
        }
    }

    private val diffCallBack = object : DiffUtil.ItemCallback<PubKeyCollection>() {

        override fun areItemsTheSame(oldItem: PubKeyCollection, newItem: PubKeyCollection): Boolean {
            return oldItem.id == newItem.id
        }

        override fun areContentsTheSame(oldItem: PubKeyCollection, newItem: PubKeyCollection): Boolean {
            return oldItem == newItem
        }

    }
//
//    init {
//        this.setHasStableIds(true)
//    }


    private val mDiffer: AsyncListDiffer<PubKeyCollection> = AsyncListDiffer(this, diffCallBack)

    class CollectionHolder(var view: View) : RecyclerView.ViewHolder(view) {
        var title: TextView = view.findViewById(R.id.rvItemCollectionTitle)
        var balance: TextView = view.findViewById(R.id.rvItemCollectionBalance)
        var icon: ImageView = view.findViewById(R.id.rvItemCollectionIcon)
        var badge: TextView = view.findViewById(R.id.rvItemCollectionBadge)
    }

    fun setOnClickListener(callback: (PubKeyCollection) -> Unit) {
        this.onClickListener = callback
    }

    fun setLayoutType(layout: LayoutType) {
        this.layoutType = layout
    }

    /**
     * #444: opts this adapter's host into drag-to-reorder and hands over the
     * drag-start hook (Home wires it to ItemTouchHelper.startDrag). Default-off
     * keeps the choose-collection sheet and the sweep picker drag-free: they
     * never call this, so their rows can't start a drag even by long-press,
     * and nothing attaches an ItemTouchHelper there anyway.
     */
    fun setDragEnabled(enabled: Boolean, onStartDrag: (RecyclerView.ViewHolder) -> Unit) {
        this.dragEnabled = enabled
        this.onStartDrag = if (enabled) onStartDrag else null
    }

    /**
     * #444: moves the item at [fromIndex] to [toIndex] in the differ's list
     * and submits the reordered copy. AsyncListDiffer.currentList is
     * read-only for our purposes (the adapter must never mutate it in place -
     * the same discipline as update(), which copies each item), so the move
     * is a fresh list submitted through the same differ path. Called from
     * ItemTouchHelper.Callback.onMove for each crossing of one drag, so it
     * must stay cheap and must not emit: persistence and the LiveData
     * emission ride the repository write (see HomeActivity's onMove).
     */
    fun moveItem(fromIndex: Int, toIndex: Int) {
        val current = mDiffer.currentList
        if (fromIndex == toIndex) return
        if (fromIndex < 0 || fromIndex >= current.size) return
        if (toIndex < 0 || toIndex >= current.size) return
        val reordered = ArrayList<PubKeyCollection>(current.size)
        current.forEach { reordered.add(it.copy()) }
        reordered.add(toIndex, reordered.removeAt(fromIndex))
        mDiffer.submitList(reordered)
    }

    /**
     * #444: whether this holder's row may start a drag. True only on Home:
     * dragEnabled is opt-in (setDragEnabled) and the handle view exists only
     * in the row layout. ItemTouchHelper.Callback.getMovementFlags reads
     * this so a disabled host reports 0 drag directions and long-press stays
     * a no-op even if a helper were attached by mistake.
     */
    fun isDragEnabled(): Boolean = dragEnabled

    // #429: symmetric register/remove - see testnetChangeListener.
    override fun onViewRecycled(holder: CollectionHolder) {
        super.onViewRecycled(holder)
        resetStaleDragLift(holder.view, recycled = true)
    }

    /**
     * A row lifted for a drag must never come back scaled, raised, or
     * wearing the lifted card background. While a row is lifted it carries
     * the collection_row_drag_background tag, and its RecyclerView carries
     * the same tag pointing at that row, so a bind of the row still being
     * dragged (a repository emission rebinds mid-drag) leaves the lift
     * alone. Any other tagged row, and any recycled row, goes back to rest.
     */
    private fun resetStaleDragLift(view: View, recycled: Boolean = false) {
        val lifted = view.getTag(R.id.collection_row_drag_background) != null
        if (!lifted) {
            if (view.scaleX != 1f || view.scaleY != 1f || view.translationZ != 0f) {
                view.animate().cancel()
                view.scaleX = 1f
                view.scaleY = 1f
                view.translationZ = 0f
            }
            return
        }
        val parent = view.parent as? RecyclerView
        val activeDrag = parent?.getTag(R.id.collection_row_drag_background) === view
        if (activeDrag && !recycled) {
            return
        }
        view.animate().cancel()
        view.scaleX = 1f
        view.scaleY = 1f
        view.translationZ = 0f
        view.elevation = 0f
        val value = android.util.TypedValue()
        view.context.theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)
        if (value.resourceId != 0) {
            view.setBackgroundResource(value.resourceId)
        }
        view.setTag(R.id.collection_row_drag_background, null)
        // A recycled row is already detached, so look up the host through
        // the RecyclerView this adapter is attached to.
        if (recycled) {
            val host = parent ?: attachedRecyclerView
            if (host != null && host.getTag(R.id.collection_row_drag_background) === view) {
                host.setTag(R.id.collection_row_drag_background, null)
            }
        }
    }

    // Host RecyclerView, kept so a recycled (detached) row can still clear
    // the host's active-drag tag.
    private var attachedRecyclerView: RecyclerView? = null

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        attachedRecyclerView = recyclerView
        prefsUtil.addListener(testnetChangeListener)
        // #429 device leg 2: a change-flicker mitigation on hosts
        // that run a SimpleItemAnimator at attach (the
        // choose-collection sheet) - NOT the grey's protection.
        // Home falsified that claim: it assigns SlideInItemAnimator
        // AFTER the adapter attaches, so this armed on the replaced
        // stock animator and never applied there. The grey rides
        // the content views (dimRowContent), outside every
        // animator's write set.
        (recyclerView.itemAnimator as? SimpleItemAnimator)
            ?.supportsChangeAnimations = false
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        prefsUtil.removeListener(testnetChangeListener)
        if (attachedRecyclerView === recyclerView) {
            attachedRecyclerView = null
        }
        super.onDetachedFromRecyclerView(recyclerView)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CollectionHolder {
        return if (layoutType == LayoutType.ROW) {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.collection_item_row_layout, parent, false);
            CollectionHolder(view)

        } else {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.collection_item_stacked_layout, parent, false);
            CollectionHolder(view)
        }
    }

    override fun getItemCount(): (Int) {
        return mDiffer.currentList.size
    }

    fun getCollectionList(): MutableList<PubKeyCollection> {
        return mDiffer.currentList
    }
//
//    override fun getItemId(position: Int): Long {
//        return getLongIdFromUUID(this.mDiffer.currentList[position].id);
//    }

    override fun onBindViewHolder(holder: CollectionHolder, position: Int) {
        resetStaleDragLift(holder.view)
        val df = DecimalFormat("#")
        df.minimumIntegerDigits = 1
        df.minimumFractionDigits = 8
        df.maximumFractionDigits = 8

        val collection = mDiffer.currentList[position];
        holder.title.text = collection.collectionLabel;
        val rowMode =
            if (StreetModeDisplay.masks(prefsUtil.streetMode == true, StreetModeDisplay.Surface.BALANCE))
                BalanceDisplayMode.MASKED
            else
                BalanceDisplayMode.fromString(prefsUtil.balanceDisplayMode)
        holder.balance.text =
            BalanceDisplayFormatter.format(setBalance(position), rowMode)
        holder.view.setOnClickListener {
            onClickListener(collection)
        }

        // #444: the handle starts a drag on touch (never a plain tap -
        // the row click above stays the row's own gesture). The stacked
        // layout has no handle view, so this never binds on the
        // choose-collection sheet or the sweep picker regardless of
        // dragEnabled.
        holder.view.findViewById<ImageView>(R.id.rvItemCollectionDragHandle)?.let { handle ->
            handle.setOnTouchListener { _, _ ->
                if (dragEnabled) onStartDrag?.invoke(holder)
                false
            }
        }
        // #642: the same identity the destination picker binds.
        bindCollectionIcon(holder.icon, collection.isImportFromWallet)

        // #429: render state vs the active network. Both arms set
        // content dim AND badge unconditionally - a recycled row can
        // never inherit a previous collection grey.
        //
        // The pref is the truth source here, NOT SentinelState: the
        // delegate fires listeners before the value lands, so
        // SentinelState.networkParams lags a flip until the next
        // pref write heals it. Rows must not paint that lag.
        val activeIsTestnet = prefsUtil.testnet == true
        when (
            collectionRowNetworkState(
                collection,
                activeIsTestnet = activeIsTestnet,
                dojoEnabled = SentinelState.isDojoEnabled()
            )
        ) {
            is CollectionRowNetworkState.Normal -> {
                dimRowContent(holder, dimmed = false)
                holder.badge.visibility = View.GONE
            }
            is CollectionRowNetworkState.GreyedPaired -> {
                dimRowContent(holder, dimmed = true)
                holder.badge.visibility = View.VISIBLE
                holder.badge.text = networkBadgeText(
                    holder.view.context,
                    activeIsTestnet,
                    paired = true
                )
            }
            is CollectionRowNetworkState.GreyedUnpaired -> {
                dimRowContent(holder, dimmed = true)
                holder.badge.visibility = View.VISIBLE
                holder.badge.text = networkBadgeText(
                    holder.view.context,
                    activeIsTestnet,
                    paired = false
                )
            }
        }
    }

    /**
     * #429: the dim lives on the row's CONTENT views, never on
     * itemView.alpha. Home's SlideInItemAnimator owns itemView.alpha
     * on every path - adds zero it and spring it back to 1f, the
     * inherited change cross-fade animates it to 1f, and the cancel
     * reset (clearAnimatedValues) hard-sets 1f - so the bind-time
     * itemView dim of #430/#435 was one data pass away from being
     * whitened (device leg 2: pull-to-refresh whitened greyed rows
     * while their badges stayed). Child-view alpha is outside every
     * animator's write set, so the grey survives adds, changes,
     * cancels and animator swaps by construction. Accepted cost:
     * the ripple background no longer dims; rows stay clickable
     * either way - grey is informative, not a gate.
     */
    private fun dimRowContent(holder: CollectionHolder, dimmed: Boolean) {
        val alpha = if (dimmed) ALPHA_GREYED else ALPHA_NORMAL
        holder.title.alpha = alpha
        holder.balance.alpha = alpha
        holder.icon.alpha = alpha
        holder.badge.alpha = alpha
    }

    /**
     * #301: the row's spendable figure from the one derivation
     * (SpendableBalance.kt) - previously this file's own inline
     * subtraction, one of five copies that disagreed at the edges.
     */
    fun setBalance(position: Int): Long {
        return figuresFor(mDiffer.currentList[position]).spendable
    }

    /**
     * #429: the off-network badge text. Only reached in a greyed
     * state, where the collection network is by definition the
     * opposite of the active one - no re-derivation needed.
     * Network names reuse the #250 labels (network_testnet /
     * network_mainnet) resolved at bind time; copy is decision 2,
     * frozen on the issue. Template pair picked by the Dojo flag.
     */
    private fun networkBadgeText(
        context: Context,
        activeIsTestnet: Boolean,
        paired: Boolean
    ): String {
        val collectionNetwork = context.getString(
            if (!activeIsTestnet) R.string.network_testnet
            else R.string.network_mainnet
        )
        val activeNetwork = context.getString(
            if (activeIsTestnet) R.string.network_testnet
            else R.string.network_mainnet
        )
        return context.getString(
            if (paired) R.string.collection_network_badge_paired
            else R.string.collection_network_badge_unpaired,
            collectionNetwork,
            activeNetwork
        )
    }

    fun update(newItems: ArrayList<PubKeyCollection>) {
        try {
            val list: ArrayList<PubKeyCollection> = arrayListOf<PubKeyCollection>()
            // Diff util will perform a shallow compare with updated list,
            // since we're using same list with updated items. we need to make a new copy
            // this will make shallow compare false
            newItems.forEach { list.add(it.copy()) }
            mDiffer.submitList(list)
        } catch (e: Exception) {
            Timber.e(e)
        }

    }

    companion object {
        fun getLongIdFromUUID(value: String): Long {
            var id = 1L;
            val uid = UUID.fromString(value)
            val buffer: ByteBuffer = ByteBuffer.wrap(ByteArray(16))
            buffer.putLong(uid.leastSignificantBits)
            buffer.putLong(uid.mostSignificantBits)
            val bi = BigInteger(buffer.array())
            id = bi.toLong() and Long.MAX_VALUE
            return id
        }

        enum class LayoutType {
            STACKED,
            ROW
        }
    }


    private fun getBTCDisplayAmount(value: Long): String? {
        return Coin.valueOf(value).toPlainString()
    }

}
