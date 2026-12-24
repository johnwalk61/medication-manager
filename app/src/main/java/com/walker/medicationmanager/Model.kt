package com.walker.medicationmanager

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.UUID

enum class Slot(val id: String, val label: String, val icon: String, val defaultHour: Int, val defaultMinute: Int) {
    MORNING("morning", "Morning", "🌅", 8, 0),
    LUNCH("lunch", "Lunch", "☀️", 12, 30),
    EVENING("evening", "Evening", "🌆", 18, 0),
    BEDTIME("bedtime", "Bedtime", "🌙", 22, 0);

    fun time(state: AppState): LocalTime = state.scheduleTimes[id] ?: LocalTime.of(defaultHour, defaultMinute)

    companion object {
        fun fromId(id: String): Slot? = entries.firstOrNull { it.id == id }
    }
}

val FORMS = listOf("Tablet", "Capsule", "Liquid", "Inhaler", "Patch", "Cream / ointment", "Injection", "Drops", "Other")

// Weekdays use JS getDay() numbering (0=Sunday .. 6=Saturday) so the JSON
// backup format stays identical between the web and Android versions.
val WEEKDAY_LABELS = mapOf(0 to "Sun", 1 to "Mon", 2 to "Tue", 3 to "Wed", 4 to "Thu", 5 to "Fri", 6 to "Sat")
val WEEKDAY_FULL = mapOf(0 to "Sunday", 1 to "Monday", 2 to "Tuesday", 3 to "Wednesday", 4 to "Thursday", 5 to "Friday", 6 to "Saturday")
val WEEKDAY_ORDER_MON_FIRST = listOf(1, 2, 3, 4, 5, 6, 0)
fun LocalDate.jsDay(): Int = dayOfWeek.value % 7 // Mon=1..Sat=6, Sun=0
fun isDaily(days: List<Int>): Boolean = days.isEmpty() || days.size >= 7
fun daysShortLabel(days: List<Int>): String =
    if (isDaily(days)) "Every day" else WEEKDAY_ORDER_MON_FIRST.filter { it in days }.joinToString(", ") { WEEKDAY_LABELS[it] ?: "?" }
fun daysLongLabel(days: List<Int>): String =
    if (isDaily(days)) "Every day" else WEEKDAY_ORDER_MON_FIRST.filter { it in days }.joinToString(", ") { WEEKDAY_FULL[it] ?: "?" }

data class Med(
    val id: String = UUID.randomUUID().toString(),
    var name: String = "",
    var dosage: String = "",
    var form: String = "Tablet",
    var slots: List<Slot> = listOf(Slot.MORNING),
    /** JS getDay() numbers 0=Sun..6=Sat. Empty/all-7 means every day (also the default for old backups). */
    var days: List<Int> = (0..6).toList(),
    var instructions: String = "",
    var purpose: String = "",
    var prescriber: String = "",
    var pharmacy: String = "",
    var stock: Int? = null,
    var lowStockAt: Int? = null,
    var startDate: String = "",
    var endDate: String = "",
    var notes: String = "",
    var active: Boolean = true,
    /** Units taken each time (e.g. 2 tablets per dose). */
    var quantityPerDose: Int = 1,
    /** As-needed medication: no fixed schedule, logged on demand. */
    var prn: Boolean = false,
    /** Optional starting half-dose phase: take [halfDoseLabel] for [halfDoseDays]
     *  days from [halfDoseStartDate], then switch to the full dose automatically. */
    var halfDoseEnabled: Boolean = false,
    var halfDoseLabel: String = "1/2 tablet",
    var halfDoseDays: Int = 14,
    var halfDoseStartDate: String = "",
) {
    fun qtySuffix(): String = if (quantityPerDose > 1) " ×$quantityPerDose" else ""

    fun halfDoseStart(): LocalDate? =
        halfDoseStartDate.takeIf { it.isNotBlank() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

    /** First date back on the full dose (halfDoseStart + halfDoseDays). */
    fun halfDoseSwitchDate(): LocalDate? =
        halfDoseStart()?.plusDays(halfDoseDays.coerceAtLeast(1).toLong())

    fun isHalfDoseOn(date: LocalDate = LocalDate.now()): Boolean {
        if (!halfDoseEnabled) return false
        val start = halfDoseStart() ?: return false
        val switch = halfDoseSwitchDate() ?: return false
        return !date.isBefore(start) && date.isBefore(switch)
    }

    /** Fraction of a full dose taken during the half phase, parsed from the label. */
    fun halfDoseFraction(): Double = when {
        halfDoseLabel.contains("1/4") -> 0.25
        halfDoseLabel.contains("3/4") -> 0.75
        else -> 0.5
    }

    fun effectiveQuantityOn(date: LocalDate = LocalDate.now()): Double =
        if (isHalfDoseOn(date)) quantityPerDose * halfDoseFraction() else quantityPerDose.toDouble()

    /** Dose text to show on [date]: the half label during the phase, full dose after. */
    fun displayDosageOn(date: LocalDate = LocalDate.now()): String {
        if (isHalfDoseOn(date)) return halfDoseLabel.trim().ifBlank { "1/2 dose" }
        return listOf(dosage.trim(), qtySuffix().trim()).filter { it.isNotBlank() }.joinToString(" ")
    }

    /** Short phase note for lists, e.g. "✂️ Half dose (1/2 tablet) until Jan 5, then full 10 mg". */
    fun dosePhaseNoteOn(date: LocalDate = LocalDate.now()): String? {
        if (!halfDoseEnabled) return null
        val fmt = DateTimeFormatter.ofPattern("MMM d")
        val switch = halfDoseSwitchDate() ?: return null
        val full = listOf(dosage.trim(), qtySuffix().trim()).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "full dose" }
        return when {
            isHalfDoseOn(date) -> "✂️ Half dose (${halfDoseLabel.trim().ifBlank { "1/2" }}) until ${switch.format(fmt)}, then full $full"
            !date.isBefore(switch) -> "Full dose (switched ${switch.format(fmt)})"
            else -> "✂️ Half dose starts ${halfDoseStart()?.format(fmt) ?: ""}, then full $full"
        }
    }
    fun isLowStock(): Boolean = stock != null && lowStockAt != null && stock!! <= lowStockAt!!
    /** Days from [from] until stock can't cover a full scheduled dose (null = untracked, PRN, or >1 year). */
    fun daysOfStockLeft(from: LocalDate = LocalDate.now()): Int? {
        val initial = stock ?: return null
        if (prn) return null
        var remaining = initial.toDouble()
        var date = from
        for (step in 0..370) {
            val need = slots.count { isScheduledOn(date) } * effectiveQuantityOn(date)
            if (need > 0 && remaining < need) {
                return java.time.temporal.ChronoUnit.DAYS.between(from, date).toInt()
            }
            remaining -= need
            date = date.plusDays(1)
        }
        return null
    }

    fun isScheduledOn(date: LocalDate): Boolean {
        if (prn) return false
        if (!isDaily(days) && date.jsDay() !in days) return false
        val ds = date.toString()
        if (startDate.isNotBlank() && ds < startDate) return false
        if (endDate.isNotBlank() && ds > endDate) return false
        return true
    }
}

data class AppState(
    var meds: MutableList<Med> = mutableListOf(),
    var scheduleTimes: MutableMap<String, LocalTime> = Slot.entries.associate { it.id to LocalTime.of(it.defaultHour, it.defaultMinute) }.toMutableMap(),
    var reminderSlots: MutableMap<String, Boolean> = Slot.entries.associate { it.id to true }.toMutableMap(),
    var remindersOn: Boolean = false,
    var speakReminders: Boolean = false,
    var speakHonorDnd: Boolean = false,
    // key: "YYYY-MM-DD|medId|slotId" -> ISO-8601 timestamp string
    var taken: MutableMap<String, String> = mutableMapOf(),
    // Excused doses (removed from a day's schedule without penalty):
    // key: "YYYY-MM-DD|medId|slotId" -> ISO-8601 timestamp string
    var skipped: MutableMap<String, String> = mutableMapOf(),
    // PRN log: key "YYYY-MM-DD|medId" -> "count|lastIsoTimestamp"
    var prnTaken: MutableMap<String, String> = mutableMapOf(),
) {
    fun prnCount(date: LocalDate, medId: String): Int =
        prnTaken["$date|$medId"]?.substringBefore("|")?.toIntOrNull() ?: 0
    fun prnLastIso(date: LocalDate, medId: String): String? =
        prnTaken["$date|$medId"]?.substringAfter("|", "")?.takeIf { it.isNotBlank() }
    fun logPrn(med: Med, delta: Int, date: LocalDate = LocalDate.now()) {
        val key = "$date|${med.id}"
        val newCount = (prnCount(date, med.id) + delta).coerceAtLeast(0)
        if (newCount == 0) {
            prnTaken.remove(key)
        } else {
            prnTaken[key] = "$newCount|${java.time.Instant.now()}"
            if (delta > 0 && med.stock != null && med.stock!! > 0) {
                med.stock = maxOf(0, med.stock!! - kotlin.math.round(med.effectiveQuantityOn(date) * delta).toInt())
            } else if (delta < 0 && med.stock != null) {
                med.stock = med.stock!! + kotlin.math.round(med.effectiveQuantityOn(date) * (-delta)).toInt()
            }
        }
    }
    fun activeMeds(): List<Med> = meds.filter { it.active }
    fun medsForSlot(slot: Slot, date: LocalDate = LocalDate.now()): List<Med> =
        activeMeds().filter { slot in it.slots && it.isScheduledOn(date) }
    fun takenAt(date: LocalDate, medId: String, slot: Slot): String? = taken["${date}|$medId|${slot.id}"]
    fun isTaken(date: LocalDate, medId: String, slot: Slot): Boolean = takenAt(date, medId, slot) != null
    fun isSkipped(date: LocalDate, medId: String, slot: Slot): Boolean = skipped.containsKey("${date}|$medId|${slot.id}")

    /** Mark a single dose occurrence excused: removed from the day's counts,
     *  reminders and missed lists without penalty (e.g. a med added in the
     *  afternoon whose morning slot is already past). Reversible. */
    fun setSkipped(medId: String, slot: Slot, value: Boolean, date: LocalDate = LocalDate.now()) {
        val key = "$date|$medId|${slot.id}"
        val med = meds.firstOrNull { it.id == medId }
        if (value) {
            if (taken.remove(key) != null && med?.stock != null) {
                med.stock = med.stock!! + kotlin.math.round(med.effectiveQuantityOn(date)).toInt()
            }
            skipped[key] = java.time.Instant.now().toString()
        } else {
            skipped.remove(key)
        }
    }

    /** Meds still actionable for [slot] on [date]: scheduled and not skipped. */
    fun dueMedsForSlot(slot: Slot, date: LocalDate = LocalDate.now()): List<Med> =
        medsForSlot(slot, date).filterNot { isSkipped(date, it.id, slot) }

    fun setTaken(medId: String, slot: Slot, value: Boolean, date: LocalDate = LocalDate.now()) {
        val key = "$date|$medId|${slot.id}"
        val med = meds.firstOrNull { it.id == medId }
        if (value) {
            skipped.remove(key)
            if (key !in taken) {
                taken[key] = java.time.Instant.now().toString()
                if (med?.stock != null && med.stock!! > 0) med.stock = maxOf(0, med.stock!! - kotlin.math.round(med.effectiveQuantityOn(date)).toInt())
            }
        } else {
            if (taken.remove(key) != null && med?.stock != null) med.stock = med.stock!! + kotlin.math.round(med.effectiveQuantityOn(date)).toInt()
        }
    }

    /** Next slot on [date] with untaken meds due: earliest upcoming, else earliest overdue. */
    fun nextDueSlot(date: LocalDate = LocalDate.now()): Slot? {
        val nowMinutes = LocalTime.now().let { it.hour * 60 + it.minute }
        val candidates = Slot.entries.filter { slot ->
            val meds = dueMedsForSlot(slot, date)
            meds.isNotEmpty() && !meds.all { isTaken(date, it.id, slot) }
        }.sortedBy { it.time(this).let { t -> t.hour * 60 + t.minute } }
        if (candidates.isEmpty()) return null
        if (date != LocalDate.now()) return candidates.first()
        return candidates.firstOrNull { it.time(this).let { t -> t.hour * 60 + t.minute } >= nowMinutes }
            ?: candidates.first()
    }

    /** Consecutive perfect days ending today (or yesterday if today isn't complete yet). */
    fun adherenceStreak(): Int {
        var streak = 0
        var date = LocalDate.now()
        val (todayDone, todayTotal, _) = adherence(date)
        if (todayTotal == 0 || todayDone < todayTotal) date = date.minusDays(1)
        for (step in 0..365) {
            val (done, total, _) = adherence(date)
            if (total == 0) { // nothing counted (e.g. everything skipped): neutral day, streak carries on
                date = date.minusDays(1)
                continue
            }
            if (done < total) break
            streak++
            date = date.minusDays(1)
        }
        return streak
    }

    fun adherence(date: LocalDate): Triple<Int, Int, Int?> {
        var total = 0; var done = 0
        for (s in Slot.entries) for (m in medsForSlot(s, date)) {
            if (isSkipped(date, m.id, s)) continue
            total++; if (isTaken(date, m.id, s)) done++
        }
        val pct = if (total == 0) null else (done * 100.0 / total).toInt()
        return Triple(done, total, pct)
    }
}

fun fmtTime(t: LocalTime): String =
    t.format(DateTimeFormatter.ofPattern("h:mm a"))

/** Persists state as JSON in the same schema as the web app's backup
 *  (morning/lunch/evening/bedtime ids, taken keys, etc.), so backups move
 *  freely between the web and Android versions. */
object Store {
    private fun file(ctx: Context) = File(ctx.filesDir, "medication-state.json")

    fun load(ctx: Context): AppState {
        return try {
            val f = file(ctx)
            if (!f.exists()) seed().also { save(ctx, it) } else fromJson(JSONObject(f.readText()))
        } catch (e: Exception) {
            seed()
        }
    }

    fun save(ctx: Context, state: AppState) {
        try { file(ctx).writeText(toJson(state).toString(2)) } catch (e: Exception) { /* storage unavailable */ }
    }

    fun seed(): AppState = AppState(
        meds = mutableListOf(
            Med(name = "Lisinopril (example)", dosage = "10 mg", form = "Tablet", slots = listOf(Slot.MORNING),
                instructions = "One tablet by mouth, with water.", purpose = "Blood pressure — example, replace with your own",
                lowStockAt = 7, notes = "Example medication — edit or delete it."),
            Med(name = "Vitamin D (example)", dosage = "1000 IU", form = "Capsule", slots = listOf(Slot.MORNING, Slot.EVENING),
                instructions = "Take with food.", lowStockAt = 7),
        )
    )

    fun toJson(state: AppState): JSONObject {
        val root = JSONObject()
        root.put("version", 1)
        val meds = JSONArray()
        for (m in state.meds) {
            val o = JSONObject()
            o.put("id", m.id); o.put("name", m.name); o.put("dosage", m.dosage); o.put("form", m.form)
            o.put("slots", JSONArray(m.slots.map { it.id }))
            o.put("days", JSONArray(m.days))
            o.put("instructions", m.instructions); o.put("purpose", m.purpose); o.put("prescriber", m.prescriber)
            o.put("pharmacy", m.pharmacy)
            if (m.stock != null) o.put("stock", m.stock)
            if (m.lowStockAt != null) o.put("lowStockAt", m.lowStockAt)
            o.put("startDate", m.startDate); o.put("endDate", m.endDate); o.put("notes", m.notes); o.put("active", m.active)
            o.put("quantityPerDose", m.quantityPerDose); o.put("prn", m.prn)
            o.put("halfDoseEnabled", m.halfDoseEnabled)
            if (m.halfDoseEnabled) {
                o.put("halfDoseLabel", m.halfDoseLabel); o.put("halfDoseDays", m.halfDoseDays); o.put("halfDoseStartDate", m.halfDoseStartDate)
            }
            meds.put(o)
        }
        root.put("meds", meds)
        val times = JSONObject()
        for ((k, v) in state.scheduleTimes) times.put(k, "%02d:%02d".format(v.hour, v.minute))
        root.put("scheduleTimes", times)
        val rem = JSONObject()
        for ((k, v) in state.reminderSlots) rem.put(k, v)
        root.put("reminderSlots", rem)
        root.put("remindersOn", state.remindersOn)
        root.put("speakReminders", state.speakReminders)
        root.put("speakHonorDnd", state.speakHonorDnd)
        val taken = JSONObject()
        for ((k, v) in state.taken) taken.put(k, v)
        root.put("taken", taken)
        val skipped = JSONObject()
        for ((k, v) in state.skipped) skipped.put(k, v)
        root.put("skipped", skipped)
        val prnTaken = JSONObject()
        for ((k, v) in state.prnTaken) prnTaken.put(k, v)
        root.put("prnTaken", prnTaken)
        return root
    }

    fun fromJson(root: JSONObject): AppState {
        val state = seed()
        state.meds = mutableListOf()
        val meds = root.optJSONArray("meds") ?: JSONArray()
        for (i in 0 until meds.length()) {
            val o = meds.getJSONObject(i)
            val slotsArr = o.optJSONArray("slots") ?: JSONArray()
            val slots = (0 until slotsArr.length()).mapNotNull { Slot.fromId(slotsArr.optString(it)) }
            val daysArr = o.optJSONArray("days")
            val days = if (daysArr == null) (0..6).toList()
                else (0 until daysArr.length()).map { daysArr.optInt(it, -1) }.filter { it in 0..6 }.distinct().sorted()
            state.meds.add(
                Med(
                    id = o.optString("id", UUID.randomUUID().toString()),
                    name = o.optString("name"), dosage = o.optString("dosage"), form = o.optString("form", "Tablet"),
                    slots = if (slots.isEmpty()) listOf(Slot.MORNING) else slots,
                    days = if (days.isEmpty()) (0..6).toList() else days,
                    instructions = o.optString("instructions"), purpose = o.optString("purpose"),
                    prescriber = o.optString("prescriber"), pharmacy = o.optString("pharmacy"),
                    stock = if (o.has("stock") && !o.isNull("stock")) o.optInt("stock") else null,
                    lowStockAt = if (o.has("lowStockAt") && !o.isNull("lowStockAt")) o.optInt("lowStockAt") else null,
                    startDate = o.optString("startDate"), endDate = o.optString("endDate"),
                    notes = o.optString("notes"), active = o.optBoolean("active", true),
                    quantityPerDose = o.optInt("quantityPerDose", 1).coerceAtLeast(1),
                    prn = o.optBoolean("prn", false),
                    halfDoseEnabled = o.optBoolean("halfDoseEnabled", false),
                    halfDoseLabel = o.optString("halfDoseLabel", "1/2 tablet"),
                    halfDoseDays = o.optInt("halfDoseDays", 14).coerceIn(1, 365),
                    halfDoseStartDate = o.optString("halfDoseStartDate", ""),
                )
            )
        }
        val times = root.optJSONObject("scheduleTimes")
        if (times != null) for (s in Slot.entries) {
            val v = times.optString(s.id, "")
            if (v.length == 5) try { state.scheduleTimes[s.id] = LocalTime.parse(v) } catch (e: Exception) { }
        }
        val rem = root.optJSONObject("reminderSlots")
        if (rem != null) for (s in Slot.entries) if (rem.has(s.id)) state.reminderSlots[s.id] = rem.optBoolean(s.id, true)
        state.remindersOn = root.optBoolean("remindersOn", false)
        state.speakReminders = root.optBoolean("speakReminders", false)
        state.speakHonorDnd = root.optBoolean("speakHonorDnd", false)
        val taken = root.optJSONObject("taken")
        if (taken != null) {
            val keys = taken.keys()
            while (keys.hasNext()) { val k = keys.next(); state.taken[k] = taken.optString(k) }
        }
        val skipped = root.optJSONObject("skipped")
        if (skipped != null) {
            val keys = skipped.keys()
            while (keys.hasNext()) { val k = keys.next(); state.skipped[k] = skipped.optString(k) }
        }
        val prnTaken = root.optJSONObject("prnTaken")
        if (prnTaken != null) {
            val keys = prnTaken.keys()
            while (keys.hasNext()) { val k = keys.next(); state.prnTaken[k] = prnTaken.optString(k) }
        }
        return state
    }
}
