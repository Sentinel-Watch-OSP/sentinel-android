package com.samourai.sentinel.ui.tasks

import android.graphics.Paint
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.samourai.sentinel.R
import com.samourai.sentinel.databinding.ItemTaskBinding

/** A task card with a priority edge on the left and a round check on the right. */
class TaskAdapter(
    private val onOpen: (TaskItem) -> Unit,
    private val onToggle: (TaskItem) -> Unit,
    private val detailFor: (TaskItem) -> String?,
) : ListAdapter<TaskItem, TaskAdapter.Holder>(DIFF) {

    class Holder(val binding: ItemTaskBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemTaskBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        // The XML clipToOutline attribute is API 31+; the method is 21+.
        binding.root.clipToOutline = true
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = getItem(position)
        val context = holder.binding.root.context
        with(holder.binding) {
            taskTitle.text = item.title
            taskTitle.paintFlags = if (item.done) {
                taskTitle.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
            } else {
                taskTitle.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
            }
            taskTitle.alpha = if (item.done) 0.6f else 1f
            val detail = detailFor(item)
            taskDetail.text = detail
            taskDetail.visibility = if (detail == null) View.GONE else View.VISIBLE
            taskEdge.setBackgroundColor(ContextCompat.getColor(context, edgeColor(item.priority)))
            taskCheck.setImageResource(
                if (item.done) R.drawable.tasks_ic_check_circle else R.drawable.tasks_ic_circle_outline
            )
            taskCheck.contentDescription = context.getString(
                if (item.done) R.string.tasks_mark_not_done else R.string.tasks_mark_done
            )
            taskCheck.setOnClickListener { onToggle(item) }
            root.setOnClickListener { onOpen(item) }
        }
    }

    fun idAt(position: Int): String? = currentList.getOrNull(position)?.id

    companion object {
        fun edgeColor(priority: Priority): Int = when (priority) {
            Priority.HIGH -> R.color.tasks_priority_high
            Priority.MEDIUM -> R.color.tasks_priority_medium
            Priority.LOW -> R.color.tasks_priority_low
        }

        private val DIFF = object : DiffUtil.ItemCallback<TaskItem>() {
            override fun areItemsTheSame(oldItem: TaskItem, newItem: TaskItem) = oldItem.id == newItem.id
            override fun areContentsTheSame(oldItem: TaskItem, newItem: TaskItem) = oldItem == newItem
        }
    }
}
