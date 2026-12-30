package com.samourai.sentinel.ui.tasks

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.core.os.bundleOf
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.datepicker.MaterialDatePicker
import com.samourai.sentinel.R
import com.samourai.sentinel.databinding.SheetTaskBinding
import java.text.DateFormat
import java.util.Calendar
import java.util.TimeZone

/**
 * Add and edit sheet: title, due date (a 2 x 2 grid of Today, Tomorrow,
 * Pick date and None) and priority (a three-segment High, Medium, Low bar).
 * Adding saves with "Save task"; editing saves with "Save changes" and also
 * offers Delete. Results go back to the Tasks screen as a fragment result
 * under [REQUEST_KEY].
 */
class TaskSheet : BottomSheetDialogFragment() {

    private var _binding: SheetTaskBinding? = null
    private val binding get() = _binding!!

    /** The picked day for "Pick date", kept across recreation. */
    private var pickedDay: String? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = SheetTaskBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val args = requireArguments()
        val editId = args.getString(ARG_ID)
        val today = args.getString(ARG_TODAY) ?: TaskDays.today()
        binding.sheetHeading.setText(if (editId == null) R.string.tasks_sheet_add else R.string.tasks_sheet_edit)
        binding.sheetDelete.visibility = if (editId == null) View.GONE else View.VISIBLE
        binding.sheetSave.setText(if (editId == null) R.string.tasks_save_task else R.string.tasks_save_changes)

        if (savedInstanceState == null) {
            binding.sheetTitle.setText(args.getString(ARG_TITLE).orEmpty())
            selectDue(args.getString(ARG_DUE), today)
            binding.sheetPriority.check(
                when (Priority.fromWire(args.getString(ARG_PRIORITY)) ?: Priority.MEDIUM) {
                    Priority.HIGH -> R.id.priorityHigh
                    Priority.MEDIUM -> R.id.priorityMedium
                    Priority.LOW -> R.id.priorityLow
                }
            )
        } else {
            pickedDay = savedInstanceState.getString(STATE_PICKED)
            labelPicked()
        }

        binding.dueToday.setOnClickListener { checkDue(R.id.dueToday) }
        binding.dueTomorrow.setOnClickListener { checkDue(R.id.dueTomorrow) }
        binding.dueNone.setOnClickListener { checkDue(R.id.dueNone) }
        binding.duePick.setOnClickListener {
            checkDue(R.id.duePick)
            showDatePicker(today)
        }
        binding.sheetSave.setOnClickListener { save(editId, today) }
        binding.sheetDelete.setOnClickListener {
            parentFragmentManager.setFragmentResult(
                REQUEST_KEY, bundleOf(RESULT_ACTION to ACTION_DELETE, ARG_ID to editId)
            )
            dismiss()
        }
        binding.sheetTitle.requestFocus()
        dialog?.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    }

    private fun dueButtons() = listOf(binding.dueToday, binding.dueTomorrow, binding.duePick, binding.dueNone)

    /** The Due pills sit in a grid, not one group, so exactly one stays checked here. */
    private fun checkDue(id: Int) {
        dueButtons().forEach { it.isChecked = it.id == id }
    }

    private fun checkedDue(): Int = dueButtons().firstOrNull { it.isChecked }?.id ?: View.NO_ID

    private fun selectDue(due: String?, today: String) {
        val tomorrow = TaskDays.plus(today, 1)
        when (due) {
            null -> checkDue(R.id.dueNone)
            today -> checkDue(R.id.dueToday)
            tomorrow -> checkDue(R.id.dueTomorrow)
            else -> {
                pickedDay = due
                checkDue(R.id.duePick)
                labelPicked()
            }
        }
    }

    private fun labelPicked() {
        val day = pickedDay
        binding.duePick.text = if (day == null) {
            getString(R.string.tasks_due_pick)
        } else {
            DateFormat.getDateInstance(DateFormat.MEDIUM).format(TaskDays.toCalendar(day).time)
        }
    }

    private fun showDatePicker(today: String) {
        val start = pickedDay ?: today
        val selection = utcMillis(start)
        val picker = MaterialDatePicker.Builder.datePicker()
            .setSelection(selection)
            .build()
        picker.addOnPositiveButtonClickListener { millis ->
            val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = millis }
            pickedDay = TaskDays.of(utc)
            labelPicked()
            checkDue(R.id.duePick)
        }
        picker.addOnNegativeButtonClickListener { if (pickedDay == null) selectDue(null, today) }
        picker.addOnCancelListener { if (pickedDay == null) selectDue(null, today) }
        picker.show(childFragmentManager, "date")
    }

    private fun save(editId: String?, today: String) {
        val title = TaskItem.cleanTitle(binding.sheetTitle.text?.toString().orEmpty())
        if (title == null) {
            binding.sheetTitleLayout.error = " "
            return
        }
        val due = when (checkedDue()) {
            R.id.dueToday -> today
            R.id.dueTomorrow -> TaskDays.plus(today, 1)
            R.id.duePick -> pickedDay
            else -> null
        }
        val priority = when (binding.sheetPriority.checkedButtonId) {
            R.id.priorityHigh -> Priority.HIGH
            R.id.priorityLow -> Priority.LOW
            else -> Priority.MEDIUM
        }
        parentFragmentManager.setFragmentResult(
            REQUEST_KEY,
            bundleOf(
                RESULT_ACTION to ACTION_SAVE,
                ARG_ID to editId,
                ARG_TITLE to title,
                ARG_DUE to due,
                ARG_PRIORITY to priority.wire,
            )
        )
        dismiss()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PICKED, pickedDay)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "task_sheet"
        const val REQUEST_KEY = "task_sheet_result"
        const val RESULT_ACTION = "action"
        const val ACTION_SAVE = "save"
        const val ACTION_DELETE = "delete"
        const val ARG_ID = "id"
        const val ARG_TITLE = "title"
        const val ARG_DUE = "due"
        const val ARG_PRIORITY = "priority"
        const val ARG_TODAY = "today"
        private const val STATE_PICKED = "picked"

        private fun utcMillis(day: String): Long {
            val parts = day.split("-")
            return Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                clear()
                set(parts[0].toInt(), parts[1].toInt() - 1, parts[2].toInt())
            }.timeInMillis
        }

        fun forNew(due: String?, today: String) = TaskSheet().apply {
            arguments = bundleOf(ARG_DUE to due, ARG_PRIORITY to Priority.MEDIUM.wire, ARG_TODAY to today)
        }

        fun forEdit(item: TaskItem, today: String) = TaskSheet().apply {
            arguments = bundleOf(
                ARG_ID to item.id,
                ARG_TITLE to item.title,
                ARG_DUE to item.due,
                ARG_PRIORITY to item.priority.wire,
                ARG_TODAY to today,
            )
        }
    }
}
