package com.samourai.sentinel.ui.utxos;

import android.content.Intent
import android.os.Bundle
import android.view.*
import android.widget.CheckBox
import android.widget.TextView
import androidx.appcompat.view.ActionMode
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.AsyncListDiffer
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.samourai.sentinel.R
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.databinding.ContentUtxosFragmentBinding
import com.samourai.sentinel.ui.utils.SlideInItemAnimator
import com.samourai.sentinel.ui.utils.ZebraStripedAddress
import com.samourai.sentinel.util.ItemDividerDecorator
import com.google.android.material.chip.Chip
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.data.repository.UtxoLabelView
import com.samourai.sentinel.data.whirlpool.CoinLabel
import com.samourai.sentinel.util.MonetaryUtil
import com.samourai.sentinel.util.UtxoMetaUtil
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber
import java.text.DecimalFormat

class UTXOFragment : Fragment(), ActionMode.Callback {

    private val utxoAdapter: UTXOAdapter = UTXOAdapter()
    private val utxos: ArrayList<Utxo> = arrayListOf()
    private var actionMode: ActionMode? = null
    private val labelRepository: LabelRepository by inject(LabelRepository::class.java)
    private var _binding: ContentUtxosFragmentBinding? = null
    private val binding get() = _binding!!


    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        _binding = ContentUtxosFragmentBinding.inflate(inflater, container, false)
        val view = binding.root
        return view
    }


    override fun onStart() {
        UtxoMetaUtil.read()
        super.onStart()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.utxoRecyclerView.apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = utxoAdapter
            itemAnimator = SlideInItemAnimator()
            addItemDecoration(ItemDividerDecorator(ContextCompat.getDrawable(requireContext(), R.drawable.divider_tx)))
        }
        utxoAdapter.setLongClickListener {
            if (actionMode == null) {
                utxoAdapter.enableMultiSelect()
                actionMode = (activity as UtxosActivity).startSupportActionMode(this)
            }
        }
        utxoAdapter.setMultiClickListener { utxo ->
            val targetItem = utxos.find { it.txHash == utxo.txHash && it.txOutputN == utxo.txOutputN && it.value == utxo.value }
            targetItem?.let {
                val index = utxos.indexOf(it)
                utxos[index].selected = !utxos[index].selected
                updateList()
            }
        }
        utxoAdapter.setClickListener { utxo ->
            startActivity(Intent(context, UtxoDetailsActivity::class.java).apply {
                putExtra("idx", utxo.idx)
            })
        }

        // Live coin labels. The chip is the composed display, so a
        // Bad Bank coin shows the suffix even when the stored text
        // is only the user part.
        labelRepository.observeUtxoLabels().observe(viewLifecycleOwner) { labels ->
            utxoAdapter.setLabels(labels)
        }

    }

    private fun makeSections(utxos: ArrayList<Utxo>): ArrayList<Utxo> {
        //For showing sections
        val active = Utxo(section = "Active")
        val blocked = Utxo(section = "Blocked")
        val end = Utxo(section = "")
        val activeUtxo: ArrayList<Utxo> = arrayListOf()
        val blockedUtxo: ArrayList<Utxo> = arrayListOf()

        utxos.forEach {
            if (UtxoMetaUtil.has(hash = it.txHash!!, index = it.txOutputN!!.toInt())) {
                blockedUtxo.add(it)
            } else {
                activeUtxo.add(it)
            }
        }

        val list: ArrayList<Utxo> = arrayListOf()
        if (activeUtxo.isNotEmpty()) {
            list.add(active)
            list.addAll(activeUtxo)
        }
        if (blockedUtxo.isNotEmpty()) {
            list.add(blocked)
            list.addAll(blockedUtxo)
        }
        if (activeUtxo.isNotEmpty() || blockedUtxo.isNotEmpty())
            list.add(end)
        return list;

    }

    public fun setUtxos(items: ArrayList<Utxo>) {
        utxos.apply {
            clear()
            addAll(items)
        }
        updateList()
    }

    private fun updateList() {
        utxoAdapter.submitList(makeSections(utxos))
    }

    fun clearSelection() {
        utxoAdapter.enableMultiSelect(false)
        utxos.forEach {
            it.selected = false
        }
        actionMode?.finish()
    }


    internal class UTXOAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private val SECTION = 0
        private val UTXO = 1

        private var multiSelectEnable = false
        private var onLongClick: () -> Unit = {};
        private var onClickListener: (Utxo) -> Unit = {}
        private var multiSelectLister: (Utxo) -> Unit = {}
        private var labels: Map<String, UtxoLabelView> = emptyMap()

        fun setLabels(newLabels: Map<String, UtxoLabelView>) {
            labels = newLabels
            notifyDataSetChanged()
        }

        private val df = DecimalFormat("#")

        fun setLongClickListener(listener: () -> Unit) {
            onLongClick = listener
        }

        fun setClickListener(listener: (Utxo) -> Unit) {
            onClickListener = listener
        }

        fun setMultiClickListener(listener: (Utxo) -> Unit) {
            multiSelectLister = listener
        }


        class UtxoViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val amount: TextView = itemView.findViewById(R.id.utxo_item_amount);
            val address: TextView = itemView.findViewById(R.id.utxo_item_address);
            val checkBox: CheckBox = itemView.findViewById(R.id.multiselect_checkbox);
            val notesLayout: View = itemView.findViewById(R.id.utxo_item_notes_layout)
            val notes: com.google.android.material.chip.ChipGroup =
                itemView.findViewById(R.id.utxo_item_notes_layout_chipGroup)
        }


        class UtxoViewHolderSection(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val section: TextView = itemView.findViewById(R.id.section_title)
        }


        private val diffCallBack = object : DiffUtil.ItemCallback<Utxo>() {
            override fun areItemsTheSame(oldItem: Utxo, newItem: Utxo): Boolean {
                if (oldItem.section != null && newItem.section != null)
                    return false
                return newItem.txHash == oldItem.txHash && newItem.txOutputN == newItem.txOutputN
            }

            override fun areContentsTheSame(oldItem: Utxo, newItem: Utxo): Boolean {
                return newItem.selected == oldItem.selected
            }

        }
        private val mDiffer: AsyncListDiffer<Utxo> = AsyncListDiffer(this, diffCallBack)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            if (viewType == SECTION) {
                val view = LayoutInflater.from(parent.context)
                        .inflate(R.layout.utxo_section_layout, parent, false);
                return UtxoViewHolderSection(view)
            }
            val view = LayoutInflater.from(parent.context)
                    .inflate(R.layout.utxo_item_layout, parent, false);
            return UtxoViewHolder(view)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            df.minimumIntegerDigits = 1
            df.minimumFractionDigits = 8
            df.maximumFractionDigits = 8

            val utxo = mDiffer.currentList[position]
            if (holder is UtxoViewHolderSection) {
                holder.section.text = utxo.section
                if(utxo.section == "Blocked"){
                    holder.section.setTextColor(ContextCompat.getColor(holder.section.context,R.color.md_red_A700))
                }
                if(utxo.section == "Active"){
                    holder.section.setTextColor(ContextCompat.getColor(holder.section.context,R.color.v3_white))
                }
            }
            if (holder is UtxoViewHolder) {
                utxo.value?.let {
                    holder.amount.text = "${df.format(it.div(1e8))} BTC"
                }
                // #713 leg-7: the row's address stripes - a coin's
                // destination is the datum worth reading chunk by
                // chunk. Bound fresh on every bind, so the spans never
                // ride a recycled row. The click hands utxo.idx to the
                // details screen, not the row text - unchanged.
                holder.address.text = ZebraStripedAddress.stripe(
                    holder.address.context, utxo.addr.orEmpty()
                )
                val row = labelFor(utxo)
                val marked = CoinLabel.isMarked(row?.badbank ?: 0, utxo.pubKey)
                val shown = CoinLabel.display(row?.label, marked)?.takeIf { it.isNotBlank() }
                if (shown != null) {
                    holder.notesLayout.visibility = View.VISIBLE
                    holder.notes.removeAllViews()
                    val chip = Chip(holder.notes.context)
                    chip.text = shown
                    chip.isClickable = false
                    chip.isCheckable = false
                    holder.notes.addView(chip)
                } else {
                    holder.notesLayout.visibility = View.GONE
                }
                holder.checkBox.visibility = View.GONE
                holder.itemView.setOnLongClickListener {
                    onLongClick.invoke()
                    multiSelectLister.invoke(utxo)
                    true
                }
                holder.itemView.setOnClickListener {
                    if (multiSelectEnable) {
                        multiSelectLister.invoke(utxo)
                    } else {
                        onClickListener.invoke(utxo)
                    }
                }
                holder.checkBox.isChecked = utxo.selected

                if(utxo.selected){
                    holder.itemView.setBackgroundColor(ContextCompat.getColor(holder.itemView.context,R.color.v3_background_light))
                }else{
                    holder.itemView.setBackgroundColor(ContextCompat.getColor(holder.itemView.context,R.color.v3_background))
                }
                holder.checkBox.setOnClickListener{
                    multiSelectLister.invoke(utxo)
                }

                if (multiSelectEnable) {
                    holder.checkBox.visibility = View.VISIBLE
                } else {
                    holder.checkBox.visibility = View.GONE
                }
            }
        }

        override fun getItemViewType(position: Int): Int {
            return if (mDiffer.currentList[position].section != null) {
                SECTION
            } else {
                UTXO
            }
        }

        override fun getItemCount(): Int {
            return mDiffer.currentList.size;
        }

        private fun labelFor(utxo: Utxo): UtxoLabelView? {
            val direct = labels["${utxo.txHash}:${utxo.txOutputN}"]
            if (direct != null) return direct
            return labels["${utxo.txHash?.lowercase()}:${utxo.txOutputN}"]
        }

        fun submitList(items: ArrayList<Utxo>) {
            try {
                val list: ArrayList<Utxo> = arrayListOf()
                // Diff util will perform a shallow compare with updated list,
                // since we're using same list with updated items. we need to make a new copy
                // this will make shallow compare false
                items.forEach { list.add(it.copy()) }
                mDiffer.submitList(list)
            } catch (e: Exception) {
                Timber.e(e)
            }
        }

        fun enableMultiSelect(enable: Boolean = true) {
            multiSelectEnable = enable
            this.notifyDataSetChanged()
        }

    }

    override fun onCreateActionMode(mode: ActionMode?, menu: Menu?): Boolean {
        mode!!.menuInflater.inflate(R.menu.utxo_actions_menu, menu)
        return true
    }

    override fun onPrepareActionMode(mode: ActionMode?, menu: Menu?): Boolean {
        return true
    }

    override fun onActionItemClicked(p0: ActionMode?, menu: MenuItem?): Boolean {

        menu?.let {
            when (it.itemId) {
                R.id.utxo_details_action_do_not_spend -> {
                    utxos.filter { utxo -> utxo.selected }.forEachIndexed { _, utxo ->
                        UtxoMetaUtil.put(utxo)
                    }
                    utxos.forEach { utxo -> utxo.selected = false }
                    updateList()
                }
                R.id.utxo_details_action_spendable -> {
                    utxos.filter { utxo -> utxo.selected }.forEachIndexed { _, utxo ->
                        UtxoMetaUtil.remove(utxo.txHash!!, utxo.txOutputN!!)
                    }
                    utxos.forEach { utxo -> utxo.selected = false }
                    updateList()
                }
            }
            clearSelection()
        }

        return true
    }

    override fun onDestroyActionMode(p0: ActionMode?) {
        actionMode = null
        utxos.forEach { it.selected = false }
        updateList()
        utxoAdapter.enableMultiSelect(false)
        updateList()
    }

}