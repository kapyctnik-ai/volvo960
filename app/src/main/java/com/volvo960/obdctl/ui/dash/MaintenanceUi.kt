package com.volvo960.obdctl.ui.dash

import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.volvo960.obdctl.R
import com.volvo960.obdctl.data.Maintenance
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/** The ТО plaque and its dialogs: odometer, list, add, done/delete. */
class MaintenanceUi(private val context: Context, private val m: Maintenance) {

    /** Within this many km a reminder shows on the plaque. */
    private val soonKm = 1_000.0

    fun km(v: Double): String = String.format(Locale("ru"), "%,d", v.roundToLong()).replace(' ', ' ')

    fun title(): String = m.odometerKm()?.let { context.getString(R.string.mt_title_odo, km(it)) }
        ?: context.getString(R.string.mt_title)

    /** Plaque text: what is due soon, or how to start. */
    fun summary(): String {
        if (m.odometerKm() == null) return context.getString(R.string.mt_empty_no_odo)
        val list = m.reminders.value
        if (list.isEmpty()) return context.getString(R.string.mt_empty)
        val soon = list.filter { (m.remaining(it) ?: Double.MAX_VALUE) <= soonKm }
        return (soon.ifEmpty { list.take(1) }).joinToString("\n") { line(it) }
    }

    fun isOverdue(): Boolean = m.reminders.value.any { (m.remaining(it) ?: 1.0) <= 0 }

    private fun line(r: Maintenance.Reminder): String {
        val left = m.remaining(r) ?: return r.title
        return if (left <= 0) context.getString(R.string.mt_overdue, r.title, km(abs(left)))
        else context.getString(R.string.mt_left, r.title, km(left))
    }

    fun open() {
        if (m.odometerKm() == null) { askOdometer { open() }; return }
        val list = m.reminders.value
        val items = list.map { r ->
            val sub = buildList {
                add(context.getString(R.string.mt_line_due, km(r.dueKm)))
                r.everyKm?.let { add(context.getString(R.string.mt_line_every, km(it.toDouble()))) }
            }.joinToString(", ")
            "${line(r)}\n$sub"
        }.toTypedArray()
        AlertDialog.Builder(context)
            .setTitle(title())
            .apply {
                if (items.isEmpty()) setMessage(R.string.mt_empty)
                else setItems(items) { _, i -> askItem(list[i]) }
            }
            .setPositiveButton(R.string.mt_add) { _, _ -> askAdd() }
            .setNeutralButton(R.string.mt_odo) { _, _ -> askOdometer { open() } }
            .setNegativeButton(R.string.mt_close, null)
            .show()
    }

    private fun number(hint: Int, value: String = "") = EditText(context).apply {
        inputType = InputType.TYPE_CLASS_NUMBER
        setHint(hint)
        setText(value)
    }

    /** A caption above a field: hints vanish once typed and get cut off on a phone. */
    private fun label(text: Int) = TextView(context).apply {
        setText(text)
        textSize = 13f
        alpha = 0.7f
        setPadding(0, (12 * context.resources.displayMetrics.density).toInt(), 0, 0)
    }

    private fun askOdometer(then: () -> Unit) {
        val input = number(R.string.mt_odo_title, m.odometerKm()?.roundToLong()?.toString().orEmpty())
        AlertDialog.Builder(context)
            .setTitle(R.string.mt_odo_title)
            .setView(wrap(input))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                input.text.toString().toDoubleOrNull()?.let { m.setOdometer(it); then() }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    /** New reminder, or edit [old] when given. */
    private fun askAdd(old: Maintenance.Reminder? = null) {
        val title = EditText(context).apply {
            // No MULTI_LINE flag: Enter goes to the next field; long text still wraps.
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_NEXT
            minLines = 1
            maxLines = 4
            setHorizontallyScrolling(false)
            setHint(R.string.mt_hint_title)
            setText(old?.title.orEmpty())
        }
        val at = number(R.string.mt_hint_km, old?.dueKm?.roundToLong()?.toString().orEmpty())
        val inKm = number(R.string.mt_hint_km)
        val every = number(R.string.mt_hint_km, old?.everyKm?.toString().orEmpty())
        val dialog = AlertDialog.Builder(context)
            .setTitle(if (old == null) R.string.mt_add_title else R.string.mt_edit_title)
            .setView(
                ScrollView(context).apply {
                    addView(
                        wrap(
                            label(R.string.mt_label_title), title,
                            label(R.string.mt_label_at), at,
                            label(R.string.mt_label_in), inKm,
                            label(R.string.mt_label_every), every,
                            TextView(context).apply {
                                setText(R.string.mt_form_note)
                                textSize = 12f
                                alpha = 0.6f
                                setPadding(0, (8 * context.resources.displayMetrics.density).toInt(), 0, 0)
                            },
                        ),
                    )
                },
            )
            // Listener set after show(): a form with nothing to schedule stays open, text kept.
            .setPositiveButton(if (old == null) R.string.mt_add else R.string.mt_save, null)
            .setNegativeButton(R.string.action_cancel) { _, _ -> open() }
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = title.text.toString().ifBlank { "ТО" }
            val atKm = at.text.toString().toDoubleOrNull()
            val everyKm = every.text.toString().toIntOrNull()?.takeIf { it > 0 }
            val inValue = inKm.text.toString().toIntOrNull()?.takeIf { it > 0 }
            if (old != null) {
                m.update(old.id, name, atKm, inValue, everyKm)
            } else if (!m.add(name, atKm, inValue, everyKm)) {
                at.error = context.getString(R.string.mt_need_km)
                at.requestFocus()
                return@setOnClickListener
            }
            dialog.dismiss()
            open()
        }
    }

    private fun askItem(r: Maintenance.Reminder) {
        val every = r.everyKm?.let { "\n" + context.getString(R.string.mt_line_every, km(it.toDouble())) }.orEmpty()
        AlertDialog.Builder(context)
            .setTitle(r.title)
            .setMessage(line(r) + "\n" + context.getString(R.string.mt_line_due, km(r.dueKm)) + every)
            .setPositiveButton(R.string.mt_done) { _, _ -> m.done(r.id); open() }
            .setNegativeButton(R.string.mt_edit) { _, _ -> askAdd(r) }
            .setNeutralButton(R.string.mt_delete) { _, _ -> confirmDelete(r) }
            .setOnCancelListener { open() }
            .show()
    }

    private fun confirmDelete(r: Maintenance.Reminder) {
        AlertDialog.Builder(context)
            .setMessage(context.getString(R.string.mt_delete_q, r.title))
            .setPositiveButton(R.string.mt_delete) { _, _ -> m.remove(r.id); open() }
            .setNegativeButton(R.string.action_cancel) { _, _ -> askItem(r) }
            .show()
    }

    private fun wrap(vararg views: android.view.View) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val pad = (20 * context.resources.displayMetrics.density).toInt()
        setPadding(pad, pad / 2, pad, 0)
        views.forEach { addView(it) }
    }
}
