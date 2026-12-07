package com.volvo960.obdctl.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Service reminders by distance: "change the oil at 315 000" or "every 7 500 km".
 *
 * The car's odometer can't be read over OBD, and the app's own counter starts
 * at install, so the driver types the cluster reading in once and the app keeps
 * an offset; from then on the counted distance moves it along.
 */
class Maintenance(private val store: Store, private val countedKm: () -> Double) {

    interface Store {
        /** Odometer minus counted km; null until the driver has entered a reading. */
        var odometerOffsetKm: Double?
        /** Reminders serialised as JSON. */
        var remindersJson: String
    }

    data class Reminder(
        val id: Long,
        val title: String,
        /** Odometer reading it falls due at. */
        val dueKm: Double,
        /** Repeat interval; null for a one-off. */
        val everyKm: Int?,
        /** The "it's due" alert went out for this [dueKm]. */
        val alerted: Boolean = false,
    )

    private val _reminders = MutableStateFlow(load())
    val reminders: StateFlow<List<Reminder>> = _reminders.asStateFlow()

    /** Bumps on every change, odometer included, for whoever draws this. */
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    fun odometerKm(): Double? = store.odometerOffsetKm?.let { countedKm() + it }

    fun setOdometer(km: Double) {
        store.odometerOffsetKm = km - countedKm()
        _version.value++
    }

    /**
     * First due at [atKm] (an odometer reading) if given, else [inKm] from
     * now, else [everyKm] from now; [everyKm] then repeats it.
     * Returns false if there is nothing to schedule it against.
     */
    fun add(title: String, atKm: Double?, inKm: Int?, everyKm: Int?): Boolean {
        val now = odometerKm() ?: return false
        val due = atKm ?: inKm?.let { now + it } ?: everyKm?.let { now + it } ?: return false
        save(_reminders.value + Reminder(System.currentTimeMillis(), title.trim(), due, everyKm))
        return true
    }

    /**
     * Edits a reminder: due point as in [add]; with no new due point it keeps
     * the old one. The alert re-arms when the due point moves.
     */
    fun update(id: Long, title: String, atKm: Double?, inKm: Int?, everyKm: Int?) {
        val now = odometerKm()
        save(
            _reminders.value.map {
                if (it.id != id) return@map it
                val due = atKm ?: inKm?.let { k -> now?.plus(k) } ?: it.dueKm
                it.copy(title = title.trim(), dueKm = due, everyKm = everyKm, alerted = it.alerted && due == it.dueKm)
            },
        )
    }

    /** Done: a repeating one moves on by its interval from here, a one-off goes. */
    fun done(id: Long) {
        val now = odometerKm() ?: return
        save(
            _reminders.value.mapNotNull {
                when {
                    it.id != id -> it
                    it.everyKm != null -> it.copy(dueKm = now + it.everyKm, alerted = false)
                    else -> null
                }
            },
        )
    }

    fun remove(id: Long) = save(_reminders.value.filter { it.id != id })

    /** km left until due, negative when overdue; null without an odometer. */
    fun remaining(r: Reminder): Double? = odometerKm()?.let { r.dueKm - it }

    /** Reminders that have just fallen due and not been alerted yet; marks them. */
    fun takeNewlyDue(): List<Reminder> {
        val now = odometerKm() ?: return emptyList()
        val due = _reminders.value.filter { !it.alerted && it.dueKm <= now }
        if (due.isNotEmpty()) {
            val ids = due.map { it.id }.toSet()
            save(_reminders.value.map { if (it.id in ids) it.copy(alerted = true) else it })
        }
        return due
    }

    private fun save(list: List<Reminder>) {
        val sorted = list.sortedBy { it.dueKm }
        store.remindersJson = JSONArray().apply {
            sorted.forEach {
                put(
                    JSONObject()
                        .put("id", it.id).put("title", it.title).put("due", it.dueKm)
                        .put("every", it.everyKm ?: 0).put("alerted", it.alerted),
                )
            }
        }.toString()
        _reminders.value = sorted
        _version.value++
    }

    private fun load(): List<Reminder> = runCatching {
        val a = JSONArray(store.remindersJson.ifBlank { "[]" })
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            Reminder(
                o.getLong("id"), o.getString("title"), o.getDouble("due"),
                o.optInt("every", 0).takeIf { it > 0 }, o.optBoolean("alerted", false),
            )
        }.sortedBy { it.dueKm }
    }.getOrDefault(emptyList())
}
