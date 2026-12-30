package com.samourai.sentinel.ui.tasks

import android.app.Application
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.text.TextUtils
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.datepicker.MaterialDatePicker
import com.samourai.sentinel.R
import com.samourai.sentinel.test.LiveActivities
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.text.DateFormat

/** The add and edit sheet: a Priority segment bar, a 2 x 2 Due grid and a full-width primary button. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TaskSheetTest {

    private val activities = LiveActivities()
    private lateinit var store: TaskStore
    private lateinit var activity: TasksActivity
    private var result: Bundle? = null
    private val today = TaskDays.today()

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        store = TaskStore.forApp(app)
        store.delete()
        activity = activities.track(Robolectric.buildActivity(TasksActivity::class.java)).setup().get()
        activity.supportFragmentManager.setFragmentResultListener(TaskSheet.REQUEST_KEY, activity) { _, bundle ->
            result = bundle
        }
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            TasksActivity.awaitWrites()
            store.delete()
        }
    }

    private fun open(sheet: TaskSheet): View {
        sheet.show(activity.supportFragmentManager, TaskSheet.TAG)
        ShadowLooper.idleMainLooper()
        return sheet.requireView()
    }

    private fun View.button(id: Int): MaterialButton = findViewById(id)

    private fun View.dueChecked(): List<Int> =
        listOf(R.id.dueToday, R.id.dueTomorrow, R.id.duePick, R.id.dueNone).filter { button(it).isChecked }

    private fun View.priorityChecked(): List<Int> =
        listOf(R.id.priorityHigh, R.id.priorityMedium, R.id.priorityLow).filter { button(it).isChecked }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()

    private fun edit(due: String?, priority: Priority = Priority.HIGH) =
        TaskSheet.forEdit(TaskItem("t1", "Call dentist", false, 0L, due, priority), today)

    private fun saveAndGet(view: View): Bundle {
        result = null
        view.button(R.id.sheetSave).performClick()
        ShadowLooper.idleMainLooper()
        return result!!
    }

    @Test
    fun `adding opens with Save task, Medium priority and the given due day`() {
        val view = open(TaskSheet.forNew(today, today))
        assertEquals("Add task", view.findViewById<android.widget.TextView>(R.id.sheetHeading).text.toString())
        assertEquals("Save task", view.button(R.id.sheetSave).text.toString())
        assertEquals(View.GONE, view.findViewById<View>(R.id.sheetDelete).visibility)
        assertEquals(listOf(R.id.priorityMedium), view.priorityChecked())
        assertEquals(listOf(R.id.dueToday), view.dueChecked())
    }

    @Test
    fun `adding without a due day starts on None`() {
        val view = open(TaskSheet.forNew(null, today))
        assertEquals(listOf(R.id.dueNone), view.dueChecked())
    }

    @Test
    fun `the primary button is a full-width sentence-case pill between 48 and 52 dp tall`() {
        val view = open(TaskSheet.forNew(null, today))
        val save = view.button(R.id.sheetSave)
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, save.layoutParams.width)
        assertTrue(save.layoutParams.height in dp(48)..dp(52))
        assertFalse(save.isAllCaps)
        assertEquals(dp(26), save.cornerRadius)
        assertEquals("Save task", save.text.toString())
    }

    @Test
    fun `priority is a full-width three-segment single-choice bar of equal segments`() {
        val view = open(TaskSheet.forNew(null, today))
        val group = view.findViewById<MaterialButtonToggleGroup>(R.id.sheetPriority)
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, group.layoutParams.width)
        assertTrue(group.isSingleSelection)
        assertTrue(group.isSelectionRequired)
        assertEquals(3, group.childCount)
        for (id in listOf(R.id.priorityHigh, R.id.priorityMedium, R.id.priorityLow)) {
            val segment = view.button(id)
            assertSame(group, segment.parent)
            assertEquals(0, segment.layoutParams.width)
            assertEquals(1f, (segment.layoutParams as LinearLayout.LayoutParams).weight, 0f)
            assertFalse(segment.isAllCaps)
        }
        assertEquals(
            listOf("High", "Medium", "Low"),
            listOf(R.id.priorityHigh, R.id.priorityMedium, R.id.priorityLow).map { view.button(it).text.toString() }
        )
    }

    @Test
    fun `choosing a priority unchecks the others and cannot be cleared`() {
        val view = open(TaskSheet.forNew(null, today))
        view.button(R.id.priorityHigh).performClick()
        assertEquals(listOf(R.id.priorityHigh), view.priorityChecked())
        view.button(R.id.priorityHigh).performClick()
        assertEquals(listOf(R.id.priorityHigh), view.priorityChecked())
        view.button(R.id.priorityLow).performClick()
        assertEquals(listOf(R.id.priorityLow), view.priorityChecked())
    }

    @Test
    fun `due is a 2 x 2 grid of equal-width pills in reading order`() {
        val view = open(TaskSheet.forNew(null, today))
        val grid = view.findViewById<LinearLayout>(R.id.sheetDue)
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, grid.layoutParams.width)
        assertEquals(2, grid.childCount)
        val top = grid.getChildAt(0) as LinearLayout
        val bottom = grid.getChildAt(1) as LinearLayout
        assertEquals(listOf(R.id.dueToday, R.id.dueTomorrow), (0 until top.childCount).map { top.getChildAt(it).id })
        assertEquals(listOf(R.id.duePick, R.id.dueNone), (0 until bottom.childCount).map { bottom.getChildAt(it).id })
        assertEquals(
            listOf("Today", "Tomorrow", "Pick date", "None"),
            listOf(R.id.dueToday, R.id.dueTomorrow, R.id.duePick, R.id.dueNone).map { view.button(it).text.toString() }
        )
        for (id in listOf(R.id.dueToday, R.id.dueTomorrow, R.id.duePick, R.id.dueNone)) {
            val pill = view.button(id)
            val params = pill.layoutParams as LinearLayout.LayoutParams
            assertEquals(0, params.width)
            assertEquals(1f, params.weight, 0f)
            assertEquals(dp(48), params.height)
            assertFalse(pill.isAllCaps)
        }
        // Eight dp between the pills, across and down.
        assertEquals(dp(8), (top.getChildAt(0).layoutParams as LinearLayout.LayoutParams).marginEnd +
            (top.getChildAt(1).layoutParams as LinearLayout.LayoutParams).marginStart)
        assertEquals(dp(8), (bottom.layoutParams as LinearLayout.LayoutParams).topMargin)
    }

    @Test
    fun `a due pill ellipsizes a long date on one line`() {
        val view = open(TaskSheet.forNew(null, today))
        for (id in listOf(R.id.dueToday, R.id.dueTomorrow, R.id.duePick, R.id.dueNone)) {
            assertEquals(1, view.button(id).maxLines)
            assertEquals(TextUtils.TruncateAt.END, view.button(id).ellipsize)
        }
    }

    @Test
    fun `choosing a due pill checks only that pill, in both rows, and None is chosen again by tapping it`() {
        val view = open(TaskSheet.forNew(today, today))
        view.button(R.id.dueNone).performClick()
        assertEquals(listOf(R.id.dueNone), view.dueChecked())
        view.button(R.id.dueTomorrow).performClick()
        assertEquals(listOf(R.id.dueTomorrow), view.dueChecked())
        view.button(R.id.dueTomorrow).performClick()
        assertEquals(listOf(R.id.dueTomorrow), view.dueChecked())
        view.button(R.id.dueToday).performClick()
        assertEquals(listOf(R.id.dueToday), view.dueChecked())
    }

    @Test
    fun `saving a new task returns the chosen title, due day and priority`() {
        val view = open(TaskSheet.forNew(null, today))
        view.findViewById<android.widget.EditText>(R.id.sheetTitle).setText("  Buy milk ")
        view.button(R.id.dueTomorrow).performClick()
        view.button(R.id.priorityLow).performClick()
        val saved = saveAndGet(view)
        assertEquals(TaskSheet.ACTION_SAVE, saved.getString(TaskSheet.RESULT_ACTION))
        assertNull(saved.getString(TaskSheet.ARG_ID))
        assertEquals("Buy milk", saved.getString(TaskSheet.ARG_TITLE))
        assertEquals(TaskDays.plus(today, 1), saved.getString(TaskSheet.ARG_DUE))
        assertEquals("low", saved.getString(TaskSheet.ARG_PRIORITY))
    }

    @Test
    fun `saving with None returns no due day and with Today returns today`() {
        val none = open(TaskSheet.forNew(today, today))
        none.findViewById<android.widget.EditText>(R.id.sheetTitle).setText("A")
        none.button(R.id.dueNone).performClick()
        assertNull(saveAndGet(none).getString(TaskSheet.ARG_DUE))

        val tomorrow = open(TaskSheet.forNew(TaskDays.plus(today, 1), today))
        assertEquals(listOf(R.id.dueTomorrow), tomorrow.dueChecked())
        tomorrow.findViewById<android.widget.EditText>(R.id.sheetTitle).setText("B")
        tomorrow.button(R.id.dueToday).performClick()
        assertEquals(today, saveAndGet(tomorrow).getString(TaskSheet.ARG_DUE))
    }

    @Test
    fun `an empty title does not save and keeps the sheet open`() {
        val view = open(TaskSheet.forNew(null, today))
        result = null
        view.button(R.id.sheetSave).performClick()
        ShadowLooper.idleMainLooper()
        assertNull(result)
        assertNotNull(activity.supportFragmentManager.findFragmentByTag(TaskSheet.TAG))
        assertNotNull(view.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.sheetTitleLayout).error)
    }

    @Test
    fun `editing shows the saved choices with Save changes and a full-width Delete`() {
        val picked = "2031-03-09"
        val view = open(edit(picked, Priority.HIGH))
        assertEquals("Edit task", view.findViewById<android.widget.TextView>(R.id.sheetHeading).text.toString())
        assertEquals("Save changes", view.button(R.id.sheetSave).text.toString())
        assertEquals(View.VISIBLE, view.findViewById<View>(R.id.sheetDelete).visibility)
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, view.findViewById<View>(R.id.sheetDelete).layoutParams.width)
        assertEquals(listOf(R.id.priorityHigh), view.priorityChecked())
        assertEquals(listOf(R.id.duePick), view.dueChecked())
        val expected = DateFormat.getDateInstance(DateFormat.MEDIUM).format(TaskDays.toCalendar(picked).time)
        assertEquals(expected, view.button(R.id.duePick).text.toString())

        val saved = saveAndGet(view)
        assertEquals("t1", saved.getString(TaskSheet.ARG_ID))
        assertEquals(picked, saved.getString(TaskSheet.ARG_DUE))
        assertEquals("high", saved.getString(TaskSheet.ARG_PRIORITY))
        assertEquals("Call dentist", saved.getString(TaskSheet.ARG_TITLE))
    }

    @Test
    fun `editing a task due today checks Today`() {
        assertEquals(listOf(R.id.dueToday), open(edit(today)).dueChecked())
    }

    @Test
    fun `editing a task with no due day checks None and its priority`() {
        val view = open(edit(null, Priority.LOW))
        assertEquals(listOf(R.id.dueNone), view.dueChecked())
        assertEquals(listOf(R.id.priorityLow), view.priorityChecked())
    }

    @Test
    fun `delete in edit mode returns the task id`() {
        val view = open(edit(null))
        result = null
        view.button(R.id.sheetDelete).performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(TaskSheet.ACTION_DELETE, result!!.getString(TaskSheet.RESULT_ACTION))
        assertEquals("t1", result!!.getString(TaskSheet.ARG_ID))
    }

    private fun datePicker(sheet: TaskSheet): MaterialDatePicker<*> =
        sheet.childFragmentManager.findFragmentByTag("date") as MaterialDatePicker<*>

    @Test
    fun `Pick date opens the picker and a confirmed day labels the pill and is saved`() {
        val sheet = TaskSheet.forNew(null, today)
        val view = open(sheet)
        view.findViewById<android.widget.EditText>(R.id.sheetTitle).setText("Pay rent")
        view.button(R.id.duePick).performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(listOf(R.id.duePick), view.dueChecked())
        val picker = datePicker(sheet)
        picker.requireDialog().findViewById<View>(com.google.android.material.R.id.confirm_button).performClick()
        ShadowLooper.idleMainLooper()

        val expected = DateFormat.getDateInstance(DateFormat.MEDIUM).format(TaskDays.toCalendar(today).time)
        assertEquals(expected, view.button(R.id.duePick).text.toString())
        assertEquals(listOf(R.id.duePick), view.dueChecked())
        assertEquals(today, saveAndGet(view).getString(TaskSheet.ARG_DUE))
    }

    @Test
    fun `cancelling the picker with no day picked falls back to None and the plain label`() {
        val sheet = TaskSheet.forNew(today, today)
        val view = open(sheet)
        view.button(R.id.duePick).performClick()
        ShadowLooper.idleMainLooper()
        datePicker(sheet).requireDialog()
            .findViewById<View>(com.google.android.material.R.id.cancel_button).performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(listOf(R.id.dueNone), view.dueChecked())
        assertEquals("Pick date", view.button(R.id.duePick).text.toString())
    }
}
