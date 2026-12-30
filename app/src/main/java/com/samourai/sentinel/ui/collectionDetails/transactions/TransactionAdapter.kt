package com.samourai.sentinel.ui.collectionDetails.transactions

import android.content.Context
import android.graphics.Color
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.samourai.sentinel.R
import com.samourai.sentinel.data.Tx
import com.samourai.sentinel.data.repository.TxLabelDetail
import com.samourai.sentinel.util.BalanceDisplayFormatter
import com.samourai.sentinel.util.StreetModeDisplay
import org.apache.commons.lang3.time.DateUtils.isSameDay
import org.bitcoinj.core.Coin
import org.koin.java.KoinJavaComponent.inject
import java.text.DecimalFormat
import java.text.SimpleDateFormat
import java.util.*

/**
 * sentinel-android
 *
 * @author Sarath
 */
// Open so a unit test can bind rows without ListAdapter's background diff.
open class TransactionAdapter : ListAdapter<Tx, TransactionAdapter.ViewHolder>(DIFF) {

    private val appContext: Context by inject(Context::class.java)
    private val prefsUtil: com.samourai.sentinel.ui.utils.PrefsUtil by inject(com.samourai.sentinel.ui.utils.PrefsUtil::class.java)
    private var onClickListener: (Tx) -> Unit = {};
    private val simpleDateFormat = SimpleDateFormat("H:mm", Locale.getDefault())
    private val fmt = SimpleDateFormat("dd MMM yyyy", Locale.getDefault())

    /**
     * txid -> stored label + origin, from
     * [com.samourai.sentinel.data.repository.LabelRepository.observeTxLabelMap].
     * Labels are not part of the list items, so a new map re-renders the rows.
     * Origin decides whether an auto Tx0 may be shown per account, and
     * whether an auto: label is hidden while Whirlpool auto-labels is
     * off. The stored text is never rewritten.
     */
    var txLabels: Map<String, TxLabelDetail> = emptyMap()
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    /**
     * associatedPubKey -> account role, built by the list fragment from
     * the xpub account, with the pub label as the fallback. Lookup
     * only; an unknown pub keeps the stored label
     * ([TxPerspectiveLabel.Role.OTHER]).
     */
    var pubRoles: Map<String, TxPerspectiveLabel.Role> = emptyMap()
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    init {
        this.setHasStableIds(false)
        simpleDateFormat.timeZone = TimeZone.getDefault()
        fmt.timeZone = TimeZone.getDefault()
    }


    inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val txAmount: TextView = view.findViewById(R.id.tvAmount)
        val directionImageView: ImageView = view.findViewById(R.id.transactionDirection)
        val txTime: TextView = view.findViewById(R.id.tx_time)
        val txContainer: View = view.findViewById(R.id.txContainer)
        val txLabel: TextView = view.findViewById(R.id.tvTxLabel)
        private val dividerView: View = view.findViewById(R.id.dividerView)
        val section: TextView = view.findViewById(R.id.section_title)

        fun hideDivider() {
            dividerView.visibility = View.GONE
            section.visibility = View.GONE
        }

        fun showDivider() {
            dividerView.visibility = View.VISIBLE
            section.visibility = View.VISIBLE
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_tx, parent, false);
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val df = DecimalFormat("#")
        df.minimumIntegerDigits = 1
        df.minimumFractionDigits = 8
        df.maximumFractionDigits = 8

        val tx = getItem(position)
        holder.txContainer.setOnClickListener {
            onClickListener.invoke(tx)
        }
        holder.hideDivider()
        val streetMode = prefsUtil.streetMode == true
        if (StreetModeDisplay.masks(streetMode, StreetModeDisplay.Surface.BALANCE))
            holder.txAmount.text = BalanceDisplayFormatter.MASKED_TEXT
        else
            holder.txAmount.text = tx.result?.let {"${df.format(it.div(1e8))} BTC"}
        if (tx.result != null) {
            if (tx.result > 0) {
                holder.directionImageView.setImageDrawable(appContext.getDrawable(R.drawable.ic_baseline_incoming_arrow));
                holder.txAmount.typeface = ResourcesCompat.getFont(appContext, R.font.roboto_mono_regular)
                holder.txAmount.setTextColor(ContextCompat.getColor(appContext, R.color.md_green_A400))
            } else if (tx.result == 0L) {
                holder.txAmount.text = "Whirlpool remix"
                holder.txAmount.typeface = ResourcesCompat.getFont(appContext, R.font.roboto_medium)
                holder.directionImageView.setImageDrawable(appContext.getDrawable(R.drawable.ic_repeat_24dp));
                holder.txAmount.setTextColor(Color.parseColor("#69dee3"))
            }
            else {
                holder.txAmount.setTextColor(ContextCompat.getColor(appContext, R.color.gray_400))
                holder.txAmount.typeface = ResourcesCompat.getFont(appContext, R.font.roboto_mono_regular)
                holder.directionImageView.setImageDrawable(appContext.getDrawable(R.drawable.ic_baseline_outgoing_arrow));
            }
        }
        val current = Date().apply { time = tx.time * 1000 }

        holder.txTime.text = simpleDateFormat.format(current)

        // #741: Street Mode hides amounts, not labels. The list and
        // the details sheet both keep the label so a transaction can
        // still be recognized without turning Street Mode off.
        if (StreetModeDisplay.showsLabel(streetMode)) {
            // Bare txid: hash is "txid-collectionId" and, when the same
            // tx is stored once per account, "txid-collectionId-N".
            val txid = tx.hash.split("-")[0].lowercase()
            val stored = txLabels[txid]
            val role = pubRoles[tx.associatedPubKey] ?: TxPerspectiveLabel.Role.OTHER
            // The auto-labels setting is read here, at bind time. Resume
            // rebinds the list, so returning from Settings hides or
            // restores automatic labels without rewriting them.
            val label = TxPerspectiveLabel.display(
                stored?.label,
                stored?.origin,
                role,
                showAuto = prefsUtil.whirlpoolAutoLabels == true,
            )
            if (label.isNullOrBlank()) {
                holder.txLabel.visibility = View.GONE
            } else {
                holder.txLabel.visibility = View.VISIBLE
                holder.txLabel.text = label
            }
        } else {
            holder.txLabel.visibility = View.GONE
        }

        if (position != 0) {
            val previous = getItem(position - 1)
            val datePrev = Date().apply { time = previous.time * 1000 }
            if (isSameDay(datePrev, current) && previous.confirmations >= MAX_CONFIRM_COUNT) {
                //No-OP
            } else {
                if (tx.confirmations < MAX_CONFIRM_COUNT) {
                    //NO-OP
                }
                else {
                    holder.showDivider()
                    if (DateUtils.isToday(tx.time * 1000)) {
                        holder.section.text = "Today"
                    } else {
                        holder.section.text = fmt.format(current)
                    }
                }
            }
        } else {
            holder.showDivider()
            if (tx.confirmations <= MAX_CONFIRM_COUNT) {
                holder.section.text = "Pending"
                holder.section.setTextColor(ContextCompat.getColor(appContext, R.color.md_amber_400))
            } else if (tx.confirmations >= MAX_CONFIRM_COUNT) {
                if (DateUtils.isToday(tx.time * 1000)) {
                    holder.section.text = "Today"
                } else {
                    if (DateUtils.isToday(tx.time * 1000)) {
                        holder.section.text = "Today"
                    } else {
                        val fmt = SimpleDateFormat("dd MMM yyyy", Locale.getDefault())
                        holder.section.text = fmt.format(current)
                    }
                }
            }
        }
    }

    fun setOnclickListener(callback: (Tx) -> Unit = {}) {
        onClickListener = callback
    }

    private fun getBTCDisplayAmount(value: Long): String? {
        return Coin.valueOf(value).toPlainString()
    }

    companion object {
        private const val MAX_CONFIRM_COUNT = 3
        val DIFF = object : DiffUtil.ItemCallback<Tx>() {
            override fun areItemsTheSame(oldItem: Tx, newItem: Tx): Boolean {
                return oldItem.hash == newItem.hash
            }

            // Tx.equals omits result (the net amount the row shows).
            // After a gap-probe merge the same txid comes back with a
            // new net; without this the list would keep the stale one
            // until a later rebind (for example a refresh).
            override fun areContentsTheSame(oldItem: Tx, newItem: Tx): Boolean {
                return oldItem == newItem && oldItem.result == newItem.result
            }
        }

    }

}