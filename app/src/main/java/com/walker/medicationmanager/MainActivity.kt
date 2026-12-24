package com.walker.medicationmanager

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Reminders.scheduleAll(this, Store.load(this))
        setContent { App() }
    }
}

enum class Tab(val label: String, val icon: String) {
    TODAY("Today", "📅"), CALENDAR("Calendar", "🗓️"), MEDS("Meds", "💊"), DOCTOR("Doctor", "🩺"), SETTINGS("Settings", "⏰")
}

/** Optional PIN lock: salted SHA-256 pin stored in plain prefs (hash only, never the pin). */
object AppLock {
    private const val PREFS = "app_lock"
    fun isSet(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains("pin_hash")
    fun setPin(context: Context, pin: String) {
        val salt = java.util.UUID.randomUUID().toString()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("pin_salt", salt).putString("pin_hash", hash(salt, pin)).apply()
    }
    fun removePin(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }
    fun verify(context: Context, pin: String): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val salt = prefs.getString("pin_salt", null) ?: return false
        val expected = prefs.getString("pin_hash", null) ?: return false
        return hash(salt, pin) == expected
    }
    private fun hash(salt: String, pin: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        return digest.digest("$salt:$pin".toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LockScreen(onUnlocked: () -> Unit) {
    val ctx = LocalContext.current
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    Column(
        Modifier.fillMaxSize().statusBarsPadding().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("🔒", style = MaterialTheme.typography.displayMedium)
        Spacer(Modifier.height(8.dp))
        Text("Medication Manager is locked", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(
            value = pin, onValueChange = { pin = it.filter { c -> c.isDigit() }; error = "" },
            label = { Text("Enter PIN") }, singleLine = true,
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword),
            modifier = Modifier.width(220.dp)
        )
        if (error.isNotBlank()) { Spacer(Modifier.height(8.dp)); Text(error, color = MaterialTheme.colorScheme.error) }
        Spacer(Modifier.height(16.dp))
        Button(onClick = {
            if (AppLock.verify(ctx, pin)) onUnlocked() else error = "Incorrect PIN"
        }) { Text("Unlock") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App() {
    val ctx = LocalContext.current
    val state = remember { Store.load(ctx) }
    var tick by remember { mutableIntStateOf(0) }
    val tickValue = tick // read so mutations trigger recomposition
    var tab by remember { mutableStateOf(Tab.TODAY) }
    var editing by remember { mutableStateOf<Med?>(null) }
    var showForm by remember { mutableStateOf(false) }
    var unlocked by remember { mutableStateOf(!AppLock.isSet(ctx)) }
    var appUpdate by remember { mutableStateOf<AppUpdate?>(null) }
    var updateDismissed by remember { mutableStateOf(false) }
    var lastUpdateCheck by remember { mutableLongStateOf(0L) }
    val updateScope = rememberCoroutineScope()
    // Re-check on every resume (throttled to hourly), not just at cold launch,
    // so an already-open app still notices a new release.
    DisposableEffect(Unit) {
        val activity = ctx as? ComponentActivity
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                val now = System.currentTimeMillis()
                if (now - lastUpdateCheck > 3_600_000L) {
                    lastUpdateCheck = now
                    updateScope.launch {
                        val found = UpdateChecker.check(ctx, "medication-manager")
                        if (found != null) { appUpdate = found; updateDismissed = false }
                    }
                }
            }
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }
    if (!unlocked) {
        MaterialTheme(colorScheme = if (androidx.compose.foundation.isSystemInDarkTheme()) darkColorScheme(primary = androidx.compose.ui.graphics.Color(0xFF4CC9A6)) else lightColorScheme(primary = androidx.compose.ui.graphics.Color(0xFF177E5F))) {
            LockScreen(onUnlocked = { unlocked = true })
        }
        return
    }

    fun persist() { Store.save(ctx, state); Reminders.scheduleAll(ctx, state); Reminders.dismissCompletedSlots(ctx, state); MedWidgetProvider.updateAll(ctx); tick++ }

    MaterialTheme(colorScheme = if (androidx.compose.foundation.isSystemInDarkTheme()) darkColorScheme(primary = androidx.compose.ui.graphics.Color(0xFF4CC9A6)) else lightColorScheme(primary = androidx.compose.ui.graphics.Color(0xFF177E5F))) {
        Scaffold(
            topBar = {
                Column(Modifier.fillMaxWidth().statusBarsPadding().padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text("💊 Medication Manager", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Button(onClick = { editing = null; showForm = true }) { Text("＋ Add") }
                    }
                    Text(LocalDate.now().format(DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy")), style = MaterialTheme.typography.bodyMedium)
                    if (state.activeMeds().isNotEmpty()) Text(nextDoseText(state), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                }
            },
            bottomBar = {
                NavigationBar {
                    Tab.entries.forEach { t ->
                        NavigationBarItem(selected = tab == t && !showForm, onClick = { tab = t; showForm = false },
                            icon = { Text(t.icon) }, label = { Text(t.label) })
                    }
                }
            }
        ) { padding ->
            Box(Modifier.padding(padding)) {
                when {
                    showForm -> MedFormScreen(state, editing, onCancel = { showForm = false },
                        onSave = { med ->
                            val existing = state.meds.firstOrNull { it.id == med.id }
                            if (existing != null) {
                                val idx = state.meds.indexOf(existing)
                                state.meds[idx] = med
                            } else state.meds.add(med)
                            persist(); showForm = false
                            Toast.makeText(ctx, "Saved ${med.name}", Toast.LENGTH_SHORT).show()
                        })
                    tab == Tab.TODAY -> TodayScreen(state, tickValue) { persist() }
                    tab == Tab.CALENDAR -> CalendarScreen(state, tickValue) { persist() }
                    tab == Tab.MEDS -> MedsScreen(state, tickValue,
                        onAdd = { editing = null; showForm = true },
                        onEdit = { editing = it; showForm = true }) { persist() }
                    tab == Tab.DOCTOR -> DoctorScreen(state)
                    tab == Tab.SETTINGS -> SettingsScreen(state, tickValue) { persist() }
                }
                if (appUpdate != null && !updateDismissed) {
                    UpdateAvailableDialog(appUpdate!!) { updateDismissed = true }
                }
            }
        }
    }
}

@Composable
fun UpdateAvailableDialog(update: AppUpdate, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Update available: v${update.versionName}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (update.notes.isNotBlank()) Text(update.notes.take(900), style = MaterialTheme.typography.bodySmall)
                if (busy) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text("Downloading…", style = MaterialTheme.typography.bodySmall) }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Button(enabled = !busy, onClick = {
                busy = true; error = null
                scope.launch {
                    try {
                        val file = UpdateChecker.download(ctx, update)
                        val opened = UpdateChecker.openInstaller(ctx, file)
                        if (!opened) Toast.makeText(ctx, "Allow installs from this app, then tap Download & install again.", Toast.LENGTH_LONG).show()
                        onDismiss()
                    } catch (e: Exception) {
                        error = "Download failed: ${e.message}"; busy = false
                    }
                }
            }) { Text(if (busy) "Downloading…" else "Download & install") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Later") } }
    )
}

fun nextDoseText(state: AppState): String {
    val today = LocalDate.now(); val nowM = LocalTime.now().let { it.hour * 60 + it.minute }
    val upcoming = Slot.entries.filter { s ->
        state.medsForSlot(s).isNotEmpty() && !state.medsForSlot(s).all { state.isTaken(today, it.id, s) }
    }.sortedBy { it.time(state).let { t -> t.hour * 60 + t.minute } }
    if (upcoming.isEmpty()) return "🎉 All today's doses taken"
    val nxt = upcoming.firstOrNull { it.time(state).hour * 60 + it.time(state).minute >= nowM } ?: upcoming.first()
    val tomorrow = (nxt.time(state).hour * 60 + nxt.time(state).minute) < nowM
    return "${nxt.icon} Next: ${nxt.label} at ${fmtTime(nxt.time(state))}${if (tomorrow) " (tomorrow)" else ""}"
}

fun slotStatus(state: AppState, slot: Slot): Pair<String, String> {
    val allMeds = state.medsForSlot(slot); val today = LocalDate.now()
    val meds = state.dueMedsForSlot(slot)
    if (meds.isEmpty()) return if (allMeds.isEmpty()) "nothing scheduled" to "" else "all skipped" to "done"
    if (meds.all { state.isTaken(today, it.id, slot) }) return "✓ done" to "done"
    val nowM = LocalTime.now().let { it.hour * 60 + it.minute }
    val tM = slot.time(state).let { it.hour * 60 + it.minute }
    return when {
        nowM >= tM + 120 -> "past due" to "missed"
        nowM >= tM - 30 -> "due now" to "due"
        else -> "at ${fmtTime(slot.time(state))}" to "upcoming"
    }
}

@Composable
fun CalendarScreen(state: AppState, tick: Int, persist: () -> Unit) {
    val tickValue = tick
    var monthOffset by remember { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf(LocalDate.now()) }
    val month = java.time.YearMonth.now().plusMonths(monthOffset.toLong())
    val today = LocalDate.now()

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { monthOffset-- }) { Text("‹", style = MaterialTheme.typography.headlineMedium) }
            Text(month.format(DateTimeFormatter.ofPattern("MMMM yyyy")), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            TextButton(onClick = { monthOffset = 0; selected = LocalDate.now() }) { Text("Today") }
            IconButton(onClick = { monthOffset++ }) { Text("›", style = MaterialTheme.typography.headlineMedium) }
        }
        Row(Modifier.fillMaxWidth()) {
            listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun").forEach {
                Text(it, modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
            }
        }
        val leadingBlanks = month.atDay(1).dayOfWeek.value - 1
        val cells: List<LocalDate?> = List(leadingBlanks) { null } + (1..month.lengthOfMonth()).map { month.atDay(it) }
        cells.chunked(7).forEach { week ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                week.forEach { date ->
                    if (date == null) {
                        Spacer(Modifier.weight(1f).height(48.dp))
                    } else {
                        val (done, total, pct) = state.adherence(date)
                        val dotColor = when {
                            date.isAfter(today) || total == 0 -> androidx.compose.ui.graphics.Color.Gray
                            pct == 100 -> androidx.compose.ui.graphics.Color(0xFF177E5F)
                            pct == 0 -> androidx.compose.ui.graphics.Color(0xFFDC2626)
                            else -> androidx.compose.ui.graphics.Color(0xFFF59E0B)
                        }
                        Box(
                            Modifier.weight(1f).height(48.dp)
                                .background(if (date == selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface, androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                                .clickable { selected = date },
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("${date.dayOfMonth}", fontWeight = if (date == today) FontWeight.Bold else FontWeight.Normal, style = MaterialTheme.typography.bodyMedium)
                                Box(Modifier.size(8.dp).background(dotColor, androidx.compose.foundation.shape.CircleShape))
                                @Suppress("UNUSED_EXPRESSION") done
                            }
                        }
                    }
                }
                repeat(7 - week.size) { Spacer(Modifier.weight(1f).height(48.dp)) }
            }
        }
        Text("● all taken   ● partial   ● none taken   ● future/nothing", style = MaterialTheme.typography.bodySmall)

        // Selected day detail
        val (done, total, pct) = state.adherence(selected)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(selected.format(DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy")), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(if (total == 0) "Nothing scheduled this day." else "$done/$total taken${pct?.let { " ($it%)" } ?: ""}", style = MaterialTheme.typography.bodyMedium)
                if (selected == today) Text("You can check doses off here too.", style = MaterialTheme.typography.bodySmall)
                Slot.entries.forEach { slot ->
                    val dayMeds = state.medsForSlot(slot, selected)
                    if (dayMeds.isNotEmpty()) {
                        Text("${slot.icon} ${slot.label}", fontWeight = FontWeight.Bold)
                        dayMeds.forEach { med ->
                            val taken = state.isTaken(selected, med.id, slot)
                            val skipped = state.isSkipped(selected, med.id, slot)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (selected == today) {
                                    Checkbox(checked = taken, onCheckedChange = { state.setTaken(med.id, slot, it, selected); persist() })
                                    Text("${med.name} — ${med.displayDosageOn(selected)}", style = if (taken) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge, color = if (skipped) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
                                } else {
                                    Text("${if (taken) "✓" else "○"} ${med.name} — ${med.displayDosageOn(selected)} (${med.form})${if (skipped) " · skipped" else ""}", style = MaterialTheme.typography.bodyMedium, color = if (skipped) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
                                }
                                Spacer(Modifier.width(6.dp))
                                OutlinedButton(onClick = { state.setSkipped(med.id, slot, !skipped, selected); persist() }) {
                                    Text(if (skipped) "Unskip" else "Skip")
                                }
                            }
                        }
                    }
                }
                val prnToday = state.activeMeds().filter { it.prn && it.isScheduledOn(selected) || it.prn }
                val prnCountTotal = prnToday.sumOf { state.prnCount(selected, it.id) }
                if (prnCountTotal > 0) {
                    Text("💊 As-needed taken ${prnCountTotal}× this day", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        @Suppress("UNUSED_EXPRESSION") tickValue
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
fun TodayScreen(state: AppState, tick: Int, persist: () -> Unit) {
    val today = LocalDate.now()
    val (doneToday, totalToday, _) = state.adherence(today)
    var tot7 = 0; var done7 = 0
    for (i in 0..6) { val (d, t, _) = state.adherence(today.minusDays(i.toLong())); done7 += d; tot7 += t }
    val pct7 = if (tot7 == 0) null else (done7 * 100 / tot7)
    val refills = state.activeMeds().filter { it.isLowStock() }
    // Per-slot expand/collapse overrides; absent = default (collapsed when the
    // slot is complete or empty, expanded otherwise).
    val expandedOverrides = remember { mutableStateMapOf<String, Boolean>() }

    LazyColumn(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatCard("$doneToday/$totalToday", "taken today", Modifier.weight(1f))
                StatCard(pct7?.let { "$it%" } ?: "—", "7-day adherence", Modifier.weight(1f))
                StatCard("${refills.size}", "refills soon", Modifier.weight(1f))
                StatCard("${state.activeMeds().size}", "active meds", Modifier.weight(1f))
            }
            if (totalToday > 0) {
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(progress = { if (totalToday == 0) 0f else doneToday.toFloat() / totalToday }, modifier = Modifier.fillMaxWidth())
            }
            val streak = state.adherenceStreak()
            if (streak > 0) {
                Spacer(Modifier.height(6.dp))
                Text("🔥 $streak-day perfect streak", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
            }
            if (refills.isNotEmpty()) {
                val fmt = DateTimeFormatter.ofPattern("MMM d")
                val refillText = refills.joinToString("\n") { med ->
                    val days = med.daysOfStockLeft(today)
                    if (days != null) {
                        val runsOut = today.plusDays(days.toLong())
                        "⚠ ${med.name}: ${med.stock} left — runs out ~${runsOut.format(fmt)} (order by ${runsOut.minusDays(5).format(fmt)})"
                    } else {
                        "⚠ ${med.name} (${med.stock} left)"
                    }
                }
                Text(refillText, color = MaterialTheme.colorScheme.error)
            }
        }
        item {
            val nextSlot = state.nextDueSlot(today)
            if (nextSlot != null) {
                val remaining = state.medsForSlot(nextSlot).filterNot { state.isTaken(today, it.id, nextSlot) }
                val overdue = nextSlot.time(state) < LocalTime.now()
                Card(
                    modifier = Modifier.fillMaxWidth().clickable { expandedOverrides[nextSlot.id] = true }
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            if (overdue) "⏰ Due now — ${nextSlot.label}" else "⏭ Up next — ${nextSlot.label} at ${fmtTime(nextSlot.time(state))}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            remaining.joinToString(", ") { "${it.name}${if (it.dosage.isNotBlank()) " ${it.dosage}" else ""}" },
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Button(onClick = { remaining.forEach { state.setTaken(it.id, nextSlot, true) }; persist() }) {
                            Text("✓ Mark all taken")
                        }
                    }
                }
            }
        }
        item {
            val yesterday = today.minusDays(1)
            val missed = Slot.entries.flatMap { slot ->
                state.medsForSlot(slot, yesterday)
                    .filter { !state.isTaken(yesterday, it.id, slot) && !state.isSkipped(yesterday, it.id, slot) }
                    .map { slot to it }
            }
            if (missed.isNotEmpty()) {
                Card(
                    Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "⏰ Missed yesterday",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        missed.forEach { (slot, med) ->
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        "${med.name}${if (med.dosage.isNotBlank()) " — ${med.dosage}" else ""}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                    Text(
                                        "${slot.label} · ${fmtTime(slot.time(state))}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                }
                                OutlinedButton(onClick = { state.setTaken(med.id, slot, true, yesterday); persist() }) {
                                    Text("Took late")
                                }
                                Spacer(Modifier.width(6.dp))
                                OutlinedButton(onClick = { state.setSkipped(med.id, slot, true, yesterday); persist() }) {
                                    Text("Skip")
                                }
                            }
                        }
                    }
                }
            }
        }
        if (state.activeMeds().isEmpty()) {
            item { Text("No medications yet. Tap “＋ Add” to add your first one and assign it to Morning, Lunch, Evening, or Bedtime.", Modifier.padding(16.dp)) }
        }
        items(Slot.entries.toList()) { slot ->
            val meds = state.medsForSlot(slot)
            val dueMeds = state.dueMedsForSlot(slot)
            val (statusText, _) = slotStatus(state, slot)
            val done = meds.count { state.isTaken(today, it.id, slot) }
            val allTaken = dueMeds.isNotEmpty() && done == dueMeds.size
            val expanded = expandedOverrides[slot.id] ?: (!allTaken && meds.isNotEmpty())
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable { expandedOverrides[slot.id] = !expanded }
                    ) {
                        Text(if (expanded) "▾" else "▸", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.width(6.dp))
                        Text("${slot.icon} ${slot.label}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.width(8.dp))
                        Text("🕗 ${fmtTime(slot.time(state))} · $statusText · $done/${dueMeds.size} taken${if (meds.size > dueMeds.size) " · ${meds.size - dueMeds.size} skipped" else ""}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        if (dueMeds.isNotEmpty() && done < dueMeds.size) {
                            Button(onClick = { dueMeds.forEach { state.setTaken(it.id, slot, true) }; persist() }) { Text("✓ Take all") }
                        } else if (meds.isNotEmpty()) {
                            OutlinedButton(onClick = { meds.forEach { state.setTaken(it.id, slot, false) }; persist() }) { Text("Uncheck all") }
                        }
                    }
                    if (expanded) {
                        if (meds.isEmpty()) Text("Nothing scheduled.", style = MaterialTheme.typography.bodyMedium)
                        if (dueMeds.any { !state.isTaken(today, it.id, slot) }) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                OutlinedButton(onClick = {
                                    dueMeds.filterNot { state.isTaken(today, it.id, slot) }
                                        .forEach { state.setSkipped(it.id, slot, true) }
                                    persist()
                                }) { Text("Skip untaken") }
                            }
                        }
                        meds.forEach { med ->
                            val taken = state.isTaken(today, med.id, slot)
                            val takenAt = state.takenAt(today, med.id, slot)
                            val skipped = state.isSkipped(today, med.id, slot)
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                Checkbox(checked = taken, onCheckedChange = { state.setTaken(med.id, slot, it); persist() })
                                Column(Modifier.weight(1f)) {
                                    Text("${med.name}${med.displayDosageOn().let { if (it.isNotBlank()) " — $it" else "" }} (${med.form})",
                                        fontWeight = FontWeight.SemiBold,
                                        style = if (taken || skipped) MaterialTheme.typography.bodyMedium.copy(textDecoration = androidx.compose.ui.text.style.TextDecoration.LineThrough) else MaterialTheme.typography.bodyLarge, color = if (skipped) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
                                    val detail = buildString {
                                        if (med.instructions.isNotBlank()) append(med.instructions)
                                        if (taken && takenAt != null) append(" · taken ${try { LocalTime.parse(takenAt.substring(11, 19)).format(DateTimeFormatter.ofPattern("h:mm a")) } catch (e: Exception) { "" }}")
                                        if (skipped) append(" · skipped")
                                        if (med.isLowStock()) append("  ⚠ ${med.stock} left — refill soon")
                                    }
                                    if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall)
                                }
                                Spacer(Modifier.width(6.dp))
                                OutlinedButton(onClick = { state.setSkipped(med.id, slot, !skipped); persist() }) {
                                    Text(if (skipped) "Unskip" else "Skip")
                                }
                            }
                        }
                    }
                }
            }
        }
        val prnToday = state.activeMeds().filter { it.prn }
        if (prnToday.isNotEmpty()) {
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("💊 As-needed (PRN)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text("Log each use as you take it — these aren't on a schedule and get no reminders.", style = MaterialTheme.typography.bodySmall)
                        prnToday.forEach { med ->
                            val count = state.prnCount(today, med.id)
                            val lastIso = state.prnLastIso(today, med.id)
                            val lastLabel = lastIso?.let {
                                runCatching { java.time.format.DateTimeFormatter.ofPattern("h:mm a").withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.parse(it)) }.getOrNull()
                            }
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.weight(1f)) {
                                    Text("${med.name}${med.displayDosageOn().let { if (it.isNotBlank()) " — $it" else "" }} (${med.form})", fontWeight = FontWeight.SemiBold)
                                    Text(buildString {
                                        append("Taken ${count}× today")
                                        if (lastLabel != null) append(" · last $lastLabel")
                                        if (med.instructions.isNotBlank()) append(" · ${med.instructions}")
                                    }, style = MaterialTheme.typography.bodySmall)
                                }
                                Button(onClick = { state.logPrn(med, 1); persist() }) { Text("Take now") }
                                if (count > 0) {
                                    Spacer(Modifier.width(6.dp))
                                    OutlinedButton(onClick = { state.logPrn(med, -1); persist() }) { Text("Undo") }
                                }
                            }
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
fun StatCard(value: String, label: String, modifier: Modifier = Modifier) {
    Card(modifier) {
        Column(Modifier.padding(12.dp)) {
            Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(label, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
fun MedsScreen(state: AppState, tick: Int, onAdd: () -> Unit, onEdit: (Med) -> Unit, persist: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var showInactive by remember { mutableStateOf(false) }
    var toDelete by remember { mutableStateOf<Med?>(null) }
    val ctx = LocalContext.current
    val list = state.meds.filter { showInactive || it.active }
        .filter { !query.isNotBlank() || listOf(it.name, it.dosage, it.purpose, it.instructions).any { s -> s.contains(query, true) } }
        .sortedBy { it.name.lowercase() }

    Column(Modifier.fillMaxSize().padding(12.dp)) {
        OutlinedTextField(query, { query = it }, label = { Text("Search name, dose, or purpose") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(showInactive, { showInactive = it }); Text("Show inactive / paused")
            Spacer(Modifier.weight(1f))
            Button(onClick = onAdd) { Text("＋ Add medication") }
        }
        if (list.isEmpty()) Text("No medications match.", Modifier.padding(16.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(list) { med ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text("${med.name}${med.displayDosageOn().let { if (it.isNotBlank()) " — $it" else "" }} (${med.form})${if (med.prn) " · PRN" else ""}", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                        Text(if (med.prn) "💊 As needed (PRN)" else med.slots.joinToString("  ") { "${it.icon} ${it.label}" })
                        val meta = listOfNotNull(
                            daysLongLabel(med.days).takeIf { !med.prn && !isDaily(med.days) }?.let { "Days: $it" },
                            med.purpose.takeIf { it.isNotBlank() }?.let { "For: $it" },
                            med.instructions.takeIf { it.isNotBlank() },
                            med.dosePhaseNoteOn(),
                            med.prescriber.takeIf { it.isNotBlank() }?.let { "Dr: $it" },
                            med.pharmacy.takeIf { it.isNotBlank() }?.let { "Pharmacy: $it" },
                            med.stock?.let { qty ->
                                val dosesPerDay = med.slots.size * med.quantityPerDose * (if (isDaily(med.days)) 1.0 else med.days.size / 7.0)
                                val daysLeft = if (dosesPerDay > 0.0 && qty > 0) "≈ ${(qty / dosesPerDay).toInt()} days left" else null
                                listOfNotNull("$qty on hand", daysLeft).joinToString(" · ") + if (med.isLowStock()) " ⚠ refill soon" else ""
                            },
                            med.startDate.takeIf { it.isNotBlank() }?.let { "From $it" },
                            med.endDate.takeIf { it.isNotBlank() }?.let { "Until $it" },
                        ).joinToString(" · ")
                        if (meta.isNotBlank()) Text(meta, style = MaterialTheme.typography.bodySmall)
                        if (med.notes.isNotBlank()) Text("📝 ${med.notes}", style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { onEdit(med) }) { Text("Edit") }
                            OutlinedButton(onClick = { med.active = !med.active; persist(); Toast.makeText(ctx, if (med.active) "${med.name} resumed" else "${med.name} paused", Toast.LENGTH_SHORT).show() }) { Text(if (med.active) "Pause" else "Resume") }
                            OutlinedButton(onClick = { toDelete = med }) { Text("Delete") }
                        }
                    }
                }
            }
        }
    }
    toDelete?.let { med ->
        AlertDialog(onDismissRequest = { toDelete = null },
            title = { Text("Delete ${med.name}?") }, text = { Text("Its dose history will also be removed.") },
            confirmButton = { TextButton(onClick = {
                state.meds.removeAll { it.id == med.id }
                state.taken.keys.removeAll { it.split("|").getOrNull(1) == med.id }
                toDelete = null; persist()
            }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Cancel") } })
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MedFormScreen(state: AppState, existing: Med?, onCancel: () -> Unit, onSave: (Med) -> Unit) {
    var name by remember(existing?.id) { mutableStateOf(existing?.name ?: "") }
    var dosage by remember(existing?.id) { mutableStateOf(existing?.dosage ?: "") }
    var form by remember(existing?.id) { mutableStateOf(existing?.form ?: "Tablet") }
    var formMenu by remember { mutableStateOf(false) }
    var slots by remember(existing?.id) { mutableStateOf((existing?.slots ?: listOf(Slot.MORNING)).toMutableStateList()) }
    var days by remember(existing?.id) { mutableStateOf(((existing?.days?.takeIf { it.isNotEmpty() }) ?: (0..6).toList()).toMutableStateList()) }
    var instructions by remember(existing?.id) { mutableStateOf(existing?.instructions ?: "") }
    var purpose by remember(existing?.id) { mutableStateOf(existing?.purpose ?: "") }
    var prescriber by remember(existing?.id) { mutableStateOf(existing?.prescriber ?: "") }
    var pharmacy by remember(existing?.id) { mutableStateOf(existing?.pharmacy ?: "") }
    var stock by remember(existing?.id) { mutableStateOf(existing?.stock?.toString() ?: "") }
    var lowStockAt by remember(existing?.id) { mutableStateOf(existing?.lowStockAt?.toString() ?: "") }
    var startDate by remember(existing?.id) { mutableStateOf(existing?.startDate ?: "") }
    var endDate by remember(existing?.id) { mutableStateOf(existing?.endDate ?: "") }
    var notes by remember(existing?.id) { mutableStateOf(existing?.notes ?: "") }
    var quantity by remember(existing?.id) { mutableStateOf((existing?.quantityPerDose ?: 1).toString()) }
    var prn by remember(existing?.id) { mutableStateOf(existing?.prn ?: false) }
    var halfEnabled by remember(existing?.id) { mutableStateOf(existing?.halfDoseEnabled ?: false) }
    var halfLabel by remember(existing?.id) { mutableStateOf(existing?.halfDoseLabel ?: "1/2 tablet") }
    var halfDays by remember(existing?.id) { mutableStateOf((existing?.halfDoseDays ?: 14).toString()) }
    var halfStart by remember(existing?.id) {
        mutableStateOf(
            existing?.halfDoseStartDate?.takeIf { it.isNotBlank() }
                ?: existing?.startDate?.takeIf { it.isNotBlank() }
                ?: LocalDate.now().toString()
        )
    }
    var error by remember { mutableStateOf("") }
    var showMore by remember { mutableStateOf(existing != null) }
    var lookingUp by remember { mutableStateOf(false) }
    val formScope = rememberCoroutineScope()
    val formContext = LocalContext.current

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(if (existing != null) "Edit medication" else "Quick add a medication", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        OutlinedTextField(name, { name = it }, label = { Text("Medication name *") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(dosage, { dosage = it }, label = { Text("Dose / strength") }, placeholder = { Text("e.g. 10 mg") }, modifier = Modifier.weight(1f), singleLine = true)
            Box(Modifier.weight(1f)) {
                OutlinedButton(onClick = { formMenu = true }, modifier = Modifier.fillMaxWidth()) { Text(form) }
                DropdownMenu(expanded = formMenu, onDismissRequest = { formMenu = false }) {
                    FORMS.forEach { f -> DropdownMenuItem(text = { Text(f) }, onClick = { form = f; formMenu = false }) }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = prn, onCheckedChange = { prn = it })
            Text("💊 As-needed (PRN) — no fixed schedule", fontWeight = FontWeight.SemiBold)
        }
        if (prn) Text("This med won't appear in the schedule or reminders — log each use from the “As-needed” section on Today.", style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(quantity, { quantity = it.filter { c -> c.isDigit() } }, label = { Text("Quantity per dose (e.g. 2)") }, modifier = Modifier.width(200.dp), singleLine = true)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = halfEnabled, onCheckedChange = { halfEnabled = it })
            Text("✂️ Start on a half dose, then switch to full", fontWeight = FontWeight.SemiBold)
        }
        if (halfEnabled) {
            Text(
                "Reminders, Today, Calendar and the doctor list show the half amount during the phase. It switches to the full dose automatically on the switch date — no edit needed.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(halfLabel, { halfLabel = it }, label = { Text("Half dose") }, placeholder = { Text("1/2 tablet") }, modifier = Modifier.weight(1f), singleLine = true)
                OutlinedTextField(halfDays, { halfDays = it.filter { c -> c.isDigit() } }, label = { Text("For days") }, placeholder = { Text("14") }, modifier = Modifier.weight(1f), singleLine = true)
            }
            OutlinedTextField(halfStart, { halfStart = it }, label = { Text("Half-dose start date") }, placeholder = { Text("YYYY-MM-DD") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            val switchPreview = remember(halfStart, halfDays) {
                val daysNum = halfDays.toIntOrNull()
                val startDate = runCatching { LocalDate.parse(halfStart.trim()) }.getOrNull()
                if (daysNum != null && daysNum >= 1 && startDate != null) startDate.plusDays(daysNum.toLong()) else null
            }
            if (switchPreview != null) {
                Text(
                    "Switches to full dose on ${switchPreview.format(DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy"))}",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold
                )
            } else {
                Text(
                    "Enter the start date as YYYY-MM-DD and days ≥ 1 to preview the switch date.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
        Text("Take at", fontWeight = FontWeight.Bold)
        Slot.entries.forEach { slot ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = slot in slots, onCheckedChange = { checked ->
                    if (checked) { if (slot !in slots) slots.add(slot) } else slots.remove(slot)
                })
                Text("${slot.icon} ${slot.label}")
            }
        }
        Text("Days to take", fontWeight = FontWeight.Bold)
        Text(if (isDaily(days.toList())) "Every day" else "Only on: ${daysLongLabel(days.toList())}", style = MaterialTheme.typography.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            WEEKDAY_ORDER_MON_FIRST.forEach { day ->
                FilterChip(selected = day in days, onClick = {
                    if (day in days) days.remove(day) else days.add(day)
                }, label = { Text(WEEKDAY_LABELS[day] ?: "?") })
            }
        }
        OutlinedTextField(instructions, { instructions = it }, label = { Text("Instructions") }, placeholder = { Text("e.g. Take with food. One tablet.") }, modifier = Modifier.fillMaxWidth(), minLines = 2)
        TextButton(onClick = { showMore = !showMore }) { Text(if (showMore) "Less details ▴" else "More details (purpose, prescriber, refills…) ▾") }
        if (showMore) {
            OutlinedTextField(purpose, { purpose = it }, label = { Text("What is it?") }, modifier = Modifier.fillMaxWidth(), minLines = 3)
            OutlinedButton(
                enabled = !lookingUp,
                onClick = {
                    val queryName = name.trim()
                    if (queryName.isBlank()) {
                        error = "Enter a medication name first, then look up its description."
                        return@OutlinedButton
                    }
                    lookingUp = true
                    formScope.launch {
                        val result = DrugLookup.lookupPurpose(formContext, queryName)
                        lookingUp = false
                        if (result != null) {
                            purpose = result
                            error = ""
                        } else {
                            error = "No description found for “$queryName”. Type it manually."
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (lookingUp) "Looking up…" else "🔍 Look up description") }
            Text(
                "Fills “What is it?” with a short description of the med — FDA label indications/description (openFDA) first, falling back to Wikipedia. Review and edit before saving.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedTextField(prescriber, { prescriber = it }, label = { Text("Prescribed by") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            OutlinedTextField(pharmacy, { pharmacy = it }, label = { Text("Pharmacy") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(stock, { stock = it.filter { c -> c.isDigit() } }, label = { Text("Quantity on hand") }, modifier = Modifier.weight(1f), singleLine = true)
                OutlinedTextField(lowStockAt, { lowStockAt = it.filter { c -> c.isDigit() } }, label = { Text("Warn me when below") }, modifier = Modifier.weight(1f), singleLine = true)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(startDate, { startDate = it }, label = { Text("Start date") }, placeholder = { Text("YYYY-MM-DD") }, modifier = Modifier.weight(1f), singleLine = true)
                OutlinedTextField(endDate, { endDate = it }, label = { Text("End date (if any)") }, placeholder = { Text("YYYY-MM-DD") }, modifier = Modifier.weight(1f), singleLine = true)
            }
            OutlinedTextField(notes, { notes = it }, label = { Text("Notes") }, modifier = Modifier.fillMaxWidth(), minLines = 2)
        }
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = {
                if (name.isBlank()) { error = "Please enter a medication name."; return@Button }
                if (!prn && slots.isEmpty()) { error = "Pick at least one time of day (Morning, Lunch, Evening, or Bedtime) — or tick “As-needed (PRN)”. "; return@Button }
                if (!prn && days.isEmpty()) { error = "Pick at least one day to take it (or leave all days selected for every day)."; return@Button }
                if (halfEnabled) {
                    if (runCatching { LocalDate.parse(halfStart.trim()) }.getOrNull() == null) { error = "Half-dose start date must be YYYY-MM-DD."; return@Button }
                    if ((halfDays.toIntOrNull() ?: 0) < 1) { error = "Half-dose days must be at least 1."; return@Button }
                }
                val med = (existing ?: Med()).apply {
                    this.name = name.trim(); this.dosage = dosage.trim(); this.form = form
                    this.slots = Slot.entries.filter { it in slots }
                    this.days = days.sorted()
                    this.quantityPerDose = (quantity.toIntOrNull() ?: 1).coerceIn(1, 99)
                    this.prn = prn
                    this.instructions = instructions.trim(); this.purpose = purpose.trim(); this.prescriber = prescriber.trim()
                    this.pharmacy = pharmacy.trim()
                    this.stock = stock.toIntOrNull(); this.lowStockAt = lowStockAt.toIntOrNull()
                    this.startDate = startDate.trim(); this.endDate = endDate.trim(); this.notes = notes.trim()
                    this.halfDoseEnabled = halfEnabled
                    this.halfDoseLabel = halfLabel.trim().ifBlank { "1/2 tablet" }
                    this.halfDoseDays = (halfDays.toIntOrNull() ?: 14).coerceIn(1, 365)
                    this.halfDoseStartDate = halfStart.trim().ifBlank { this.startDate.ifBlank { LocalDate.now().toString() } }
                }
                // New med (or newly added slots): today's already-past slots can't
                // be taken in the past — excuse them automatically instead of
                // counting them as missed.
                if (!med.prn) {
                    val todayDate = LocalDate.now()
                    if (med.isScheduledOn(todayDate)) {
                        val slotsToExcuse = if (existing == null) med.slots
                            else med.slots.filter { it !in existing.slots }
                        slotsToExcuse.forEach { slot ->
                            if (slot.time(state) < LocalTime.now()) {
                                state.setSkipped(med.id, slot, true, todayDate)
                            }
                        }
                    }
                }
                onSave(med)
            }) { Text(if (existing != null) "Save changes" else "Add medication") }
            if (existing != null) OutlinedButton(onClick = onCancel) { Text("Cancel edit") }
            else OutlinedButton(onClick = onCancel) { Text("Cancel") }
        }
        Spacer(Modifier.height(24.dp))
    }
}

fun doctorText(state: AppState): String {
    val meds = state.activeMeds().sortedBy { it.name.lowercase() }
    val sb = StringBuilder()
    sb.appendLine("Current Medications — ${LocalDate.now()}")
    sb.appendLine()
    if (meds.isEmpty()) sb.appendLine("No active medications.")
    for (m in meds) {
        sb.append("• ${m.name}")
        val doseText = m.displayDosageOn()
        if (doseText.isNotBlank()) sb.append(" $doseText")
        sb.append(" (${m.form}) — ")
        m.dosePhaseNoteOn()?.let { sb.append("$it — ") }
        if (m.prn) {
            sb.append("As needed (PRN)")
        } else {
            sb.append(m.slots.joinToString(", ") { "${it.label} ${fmtTime(state.scheduleTimes[it.id] ?: LocalTime.of(it.defaultHour, it.defaultMinute))}" })
            if (!isDaily(m.days)) sb.append(" — ${daysLongLabel(m.days)} only")
        }
        if (m.purpose.isNotBlank()) sb.append(" — for ${m.purpose}")
        if (m.instructions.isNotBlank()) sb.append(" — ${m.instructions}")
        sb.appendLine()
    }
    sb.appendLine()
    sb.appendLine("Also taking (over-the-counter / supplements): ______________________________")
    return sb.toString()
}

fun doctorCsv(state: AppState): String {
    fun q(v: String) = "\"" + v.replace("\"", "\"\"") + "\""
    val rows = mutableListOf(listOf("Medication", "Dose", "Form", "When", "Days", "Purpose", "Prescribed by", "Pharmacy", "Instructions", "On hand").joinToString(",") { q(it) })
    for (m in state.activeMeds()) {
        rows.add(listOf(m.name, m.dosage + m.qtySuffix(), m.form, if (m.prn) "As needed (PRN)" else m.slots.joinToString("; ") { it.label }, if (m.prn) "As needed" else daysLongLabel(m.days), m.purpose, m.prescriber, m.pharmacy, m.instructions, m.stock?.toString() ?: "").joinToString(",") { q(it) })
    }
    return rows.joinToString("\n")
}

@Composable
fun DoctorScreen(state: AppState) {
    val ctx = LocalContext.current
    val text = doctorText(state)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("For My Doctor", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text("A clean summary of everything you're currently taking. Copy it into a portal message, share it, or save the CSV for your appointment.", style = MaterialTheme.typography.bodyMedium)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Adherence — last 14 days", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                val streak = state.adherenceStreak()
                if (streak > 0) {
                    Text(
                        "🔥 Current streak: $streak day${if (streak == 1) "" else "s"}",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                val chartToday = LocalDate.now()
                for (offset in 13 downTo 0) {
                    val date = chartToday.minusDays(offset.toLong())
                    val (done, total, pct) = state.adherence(date)
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            date.format(DateTimeFormatter.ofPattern("EEE MMM d")),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.width(86.dp)
                        )
                        LinearProgressIndicator(
                            progress = { if (total == 0) 0f else done.toFloat() / total },
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(if (total == 0) "—" else "$done/$total · $pct%", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Text(text, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(onClick = {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("medications", text))
                Toast.makeText(ctx, "Copied — ready to paste.", Toast.LENGTH_SHORT).show()
            }, modifier = Modifier.weight(1f)) { Text("Copy as text") }
            OutlinedButton(onClick = {
                val send = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text); putExtra(Intent.EXTRA_SUBJECT, "My current medications") }
                ctx.startActivity(Intent.createChooser(send, "Share medication list"))
            }, modifier = Modifier.weight(1f)) { Text("Share") }
        }
        OutlinedButton(onClick = {
            try {
                val dir = File(ctx.cacheDir, "shared"); dir.mkdirs()
                val f = File(dir, "medications-for-doctor.csv"); f.writeText(doctorCsv(state))
                val uri = FileProvider.getUriForFile(ctx, "com.walker.medicationmanager.fileprovider", f)
                val send = Intent(Intent.ACTION_SEND).apply { type = "text/csv"; putExtra(Intent.EXTRA_STREAM, uri); putExtra(Intent.EXTRA_SUBJECT, "My medications (CSV)"); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                ctx.startActivity(Intent.createChooser(send, "Share CSV"))
            } catch (e: Exception) { Toast.makeText(ctx, "Could not create CSV: ${e.message}", Toast.LENGTH_LONG).show() }
        }, modifier = Modifier.fillMaxWidth()) { Text("Share / save as CSV") }
        Spacer(Modifier.height(16.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(state: AppState, tick: Int, persist: () -> Unit) {
    val ctx = LocalContext.current
    var pickingSlot by remember { mutableStateOf<Slot?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var pendingRestore by remember { mutableStateOf<AppState?>(null) }
    var showPinDialog by remember { mutableStateOf(false) }
    var showRemovePinDialog by remember { mutableStateOf(false) }
    var pinIsSet by remember { mutableStateOf(AppLock.isSet(ctx)) }
    var manualUpdate by remember { mutableStateOf<AppUpdate?>(null) }
    val settingsScope = rememberCoroutineScope()

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        Toast.makeText(ctx, if (granted) "Notifications enabled ✓" else "Notifications not granted — reminders may not show.", Toast.LENGTH_LONG).show()
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            try {
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(Store.toJson(state).toString(2).toByteArray()) }
                Toast.makeText(ctx, "Backup exported (${state.meds.size} medications, ${state.taken.size} dose records).", Toast.LENGTH_LONG).show()
            } catch (e: Exception) { Toast.makeText(ctx, "Export failed: ${e.message}", Toast.LENGTH_LONG).show() }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                val txt = ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.readText() ?: throw IllegalArgumentException("empty")
                // Parse only — the user confirms the count dialog before anything is replaced.
                pendingRestore = Store.fromJson(JSONObject(txt))
            } catch (e: Exception) { Toast.makeText(ctx, "That file doesn't look like a medication backup.", Toast.LENGTH_LONG).show() }
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("⏰ Reminders", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text("Set a reminder time for each schedule. Reminders are off until you turn them on below. Exact timing needs the “Alarms & reminders” permission on newer Android.", style = MaterialTheme.typography.bodyMedium)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Reminders on", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Switch(checked = state.remindersOn, onCheckedChange = { state.remindersOn = it; persist() })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Speak reminders aloud", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Switch(checked = state.speakReminders, onCheckedChange = { state.speakReminders = it; persist() })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Respect Do Not Disturb", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Switch(checked = state.speakHonorDnd, onCheckedChange = { state.speakHonorDnd = it; persist() })
        }
        Text(
            "When a reminder fires, your device's voice announces the slot and medication names. Uses system text-to-speech — no extra permission needed. With Respect Do Not Disturb on, it only speaks while DND is off.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OutlinedButton(
            onClick = { Reminders.speak(ctx, "Time for your Morning medications.") },
            modifier = Modifier.fillMaxWidth()
        ) { Text("Test voice") }
        Slot.entries.forEach { slot ->
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("${slot.icon} ${slot.label}", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = { pickingSlot = slot }) { Text(fmtTime(slot.time(state))) }
                    Spacer(Modifier.width(8.dp))
                    Switch(checked = state.reminderSlots[slot.id] == true, onCheckedChange = { state.reminderSlots[slot.id] = it; persist() })
                }
                Text("  ${state.medsForSlot(slot).size} medication(s) scheduled", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 12.dp, bottom = 8.dp))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                if (Build.VERSION.SDK_INT >= 33) permLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                else if (Build.VERSION.SDK_INT >= 31 && !Reminders.canScheduleExact(ctx)) openExactAlarmSettings(ctx)
                else Toast.makeText(ctx, "Notifications are allowed ✓", Toast.LENGTH_SHORT).show()
            }, modifier = Modifier.weight(1f)) { Text("Enable notifications") }
            OutlinedButton(onClick = { openExactAlarmSettings(ctx) }, modifier = Modifier.weight(1f)) { Text("Exact alarms") }
        }
        OutlinedButton(onClick = {
            Reminders.showNotification(ctx, Slot.MORNING, state.medsForSlot(Slot.MORNING), isTest = true)
            Toast.makeText(ctx, "Test reminder sent — check your notifications.", Toast.LENGTH_SHORT).show()
        }, modifier = Modifier.fillMaxWidth()) { Text("Send a test reminder") }
        if (Build.VERSION.SDK_INT >= 31 && !Reminders.canScheduleExact(ctx)) {
            Text("Note: exact alarms aren't allowed yet, so reminders use inexact timing until you grant it above.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }

        HorizontalDivider()
        Text("📈 Adherence — last 14 days", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        val days = (13 downTo 0).map { LocalDate.now().minusDays(it.toLong()) }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            items(days) { d ->
                val (done, total, pct) = state.adherence(d)
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.width(18.dp).height(if (pct == null) 4.dp else maxOf(4, pct).dp)
                        .padding(0.dp)) {}
                    // simple bar using a filled box via height spacer trick below
                    Box(Modifier.width(18.dp).height(70.dp), contentAlignment = Alignment.BottomCenter) {
                        Box(Modifier.width(18.dp).height(if (pct == null) 4.dp else maxOf(4, pct * 70 / 100).dp))
                    }
                    Text("${d.dayOfMonth}", style = MaterialTheme.typography.labelSmall)
                    Text(if (total == 0) "—" else "$pct%", style = MaterialTheme.typography.labelSmall)
                    @Suppress("UNUSED_EXPRESSION") done
                }
            }
        }
        days.reversed().take(7).forEach { d ->
            val (done, total, pct) = state.adherence(d)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(d.format(DateTimeFormatter.ofPattern("EEE, MMM d")))
                Text(if (total == 0) "nothing scheduled" else "$done/$total taken ($pct%)")
            }
        }

        HorizontalDivider()
        Text("🔄 Updates", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text("The app checks GitHub Releases on launch/resume. You can also check manually:", style = MaterialTheme.typography.bodyMedium)
        OutlinedButton(onClick = {
            Toast.makeText(ctx, "Checking GitHub for updates…", Toast.LENGTH_SHORT).show()
            settingsScope.launch {
                when (val outcome = UpdateChecker.checkVerbose(ctx, "medication-manager")) {
                    is UpdateChecker.UpdateCheckOutcome.Found -> manualUpdate = outcome.update
                    is UpdateChecker.UpdateCheckOutcome.UpToDate ->
                        Toast.makeText(ctx, "You're up to date (v${UpdateChecker.installedVersion(ctx)}; latest is v${outcome.latestTag})", Toast.LENGTH_LONG).show()
                    is UpdateChecker.UpdateCheckOutcome.Failed ->
                        Toast.makeText(ctx, outcome.message, Toast.LENGTH_LONG).show()
                }
            }
        }, modifier = Modifier.fillMaxWidth()) { Text("Check for updates") }
        manualUpdate?.let { upd -> UpdateAvailableDialog(upd) { manualUpdate = null } }

        HorizontalDivider()
        Text("🔒 App lock", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text(if (pinIsSet) "A PIN is required to open the app." else "No PIN set — the app opens immediately. Set one to keep medication details private.", style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { showPinDialog = true }, modifier = Modifier.weight(1f)) { Text(if (pinIsSet) "Change PIN" else "Set PIN") }
            if (pinIsSet) OutlinedButton(onClick = { showRemovePinDialog = true }, modifier = Modifier.weight(1f)) { Text("Remove PIN") }
        }

        HorizontalDivider()
        Text("💾 Backup & Restore", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text("Everything is stored only on this device. Export a backup file (or share it to yourself/another device), and use Restore to bring it back — restoring replaces the current medications, history, and settings after you confirm. The file uses the same format as the web app, so you can move data between them.", style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { exportLauncher.launch("medication-backup-${LocalDate.now()}.json") }, modifier = Modifier.weight(1f)) { Text("Export backup") }
            OutlinedButton(onClick = { importLauncher.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f)) { Text("Restore backup") }
        }
        OutlinedButton(onClick = {
            try {
                val dir = File(ctx.cacheDir, "shared"); dir.mkdirs()
                val f = File(dir, "medication-backup-${LocalDate.now()}.json")
                f.writeText(Store.toJson(state).toString(2))
                val uri = FileProvider.getUriForFile(ctx, "com.walker.medicationmanager.fileprovider", f)
                val send = Intent(Intent.ACTION_SEND).apply { type = "application/json"; putExtra(Intent.EXTRA_STREAM, uri); putExtra(Intent.EXTRA_SUBJECT, "Medication Manager backup"); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                ctx.startActivity(Intent.createChooser(send, "Share backup file"))
            } catch (e: Exception) { Toast.makeText(ctx, "Could not create backup: ${e.message}", Toast.LENGTH_LONG).show() }
        }, modifier = Modifier.fillMaxWidth()) { Text("Share backup file") }
        OutlinedButton(onClick = { confirmClear = true }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Delete all data") }
        val appVersion = remember {
            try {
                val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
                val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
                "Medication Manager v${pi.versionName} ($code)"
            } catch (e: Exception) { "Medication Manager" }
        }
        Text(appVersion, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
        Text("Developed by John Walker", style = MaterialTheme.typography.bodySmall)
        Text("Stored locally on this device — nothing is sent anywhere. Not medical advice; always follow your prescriber's instructions.", style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(20.dp))
    }

    pickingSlot?.let { slot ->
        val initial = slot.time(state)
        val tpState = rememberTimePickerState(initialHour = initial.hour, initialMinute = initial.minute, is24Hour = false)
        AlertDialog(onDismissRequest = { pickingSlot = null },
            title = { Text("${slot.icon} ${slot.label} reminder") },
            text = { TimePicker(state = tpState) },
            confirmButton = { TextButton(onClick = {
                state.scheduleTimes[slot.id] = LocalTime.of(tpState.hour, tpState.minute)
                pickingSlot = null; persist()
                Toast.makeText(ctx, "${slot.label} reminder set for ${fmtTime(slot.time(state))}.", Toast.LENGTH_SHORT).show()
            }) { Text("Set") } },
            dismissButton = { TextButton(onClick = { pickingSlot = null }) { Text("Cancel") } })
    }
    if (confirmClear) {
        AlertDialog(onDismissRequest = { confirmClear = false },
            title = { Text("Delete all data?") }, text = { Text("All medications, history, and settings will be removed. This cannot be undone — export a backup first if unsure.") },
            confirmButton = { TextButton(onClick = {
                state.meds.clear(); state.taken.clear(); confirmClear = false; persist()
            }) { Text("Delete all") } },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } })
    }
    if (showPinDialog) {
        var currentPin by remember { mutableStateOf("") }
        var newPin by remember { mutableStateOf("") }
        var confirmPin by remember { mutableStateOf("") }
        var pinError by remember { mutableStateOf("") }
        val pinKeyboard = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword)
        AlertDialog(
            onDismissRequest = { showPinDialog = false },
            title = { Text(if (pinIsSet) "Change PIN" else "Set PIN") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (pinIsSet) OutlinedTextField(currentPin, { currentPin = it.filter { c -> c.isDigit() } }, label = { Text("Current PIN") }, singleLine = true, visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(), keyboardOptions = pinKeyboard)
                    OutlinedTextField(newPin, { newPin = it.filter { c -> c.isDigit() } }, label = { Text("New PIN (4+ digits)") }, singleLine = true, visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(), keyboardOptions = pinKeyboard)
                    OutlinedTextField(confirmPin, { confirmPin = it.filter { c -> c.isDigit() } }, label = { Text("Confirm new PIN") }, singleLine = true, visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(), keyboardOptions = pinKeyboard)
                    if (pinError.isNotBlank()) Text(pinError, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    when {
                        pinIsSet && !AppLock.verify(ctx, currentPin) -> pinError = "Current PIN is incorrect."
                        newPin.length < 4 -> pinError = "PIN must be at least 4 digits."
                        newPin != confirmPin -> pinError = "New PINs don't match."
                        else -> {
                            AppLock.setPin(ctx, newPin); pinIsSet = true; showPinDialog = false
                            Toast.makeText(ctx, "PIN set — you'll be asked for it on launch.", Toast.LENGTH_LONG).show()
                        }
                    }
                }) { Text("Save PIN") }
            },
            dismissButton = { TextButton(onClick = { showPinDialog = false }) { Text("Cancel") } }
        )
    }
    if (showRemovePinDialog) {
        var currentPin by remember { mutableStateOf("") }
        var pinError by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showRemovePinDialog = false },
            title = { Text("Remove PIN") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Enter your current PIN to turn the app lock off.")
                    OutlinedTextField(currentPin, { currentPin = it.filter { c -> c.isDigit() } }, label = { Text("Current PIN") }, singleLine = true, visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(), keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword))
                    if (pinError.isNotBlank()) Text(pinError, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (AppLock.verify(ctx, currentPin)) {
                        AppLock.removePin(ctx); pinIsSet = false; showRemovePinDialog = false
                        Toast.makeText(ctx, "PIN removed.", Toast.LENGTH_SHORT).show()
                    } else pinError = "Incorrect PIN."
                }) { Text("Remove PIN") }
            },
            dismissButton = { TextButton(onClick = { showRemovePinDialog = false }) { Text("Cancel") } }
        )
    }
    pendingRestore?.let { imported ->
        AlertDialog(onDismissRequest = { pendingRestore = null },
            title = { Text("Restore this backup?") },
            text = { Text("This backup contains ${imported.meds.size} medication(s) (${imported.activeMeds().size} active) and ${imported.taken.size} dose record(s), with reminders ${if (imported.remindersOn) "on" else "off"}.\n\nRestoring replaces your current ${state.meds.size} medication(s) and history. This cannot be undone — export a backup of the current data first if unsure.") },
            confirmButton = { TextButton(onClick = {
                state.meds = imported.meds; state.scheduleTimes = imported.scheduleTimes
                state.reminderSlots = imported.reminderSlots; state.remindersOn = imported.remindersOn; state.taken = imported.taken; state.prnTaken = imported.prnTaken
                pendingRestore = null; persist()
                Toast.makeText(ctx, "Backup restored (${imported.meds.size} medications).", Toast.LENGTH_LONG).show()
            }) { Text("Restore") } },
            dismissButton = { TextButton(onClick = { pendingRestore = null }) { Text("Cancel") } })
    }
}

fun openExactAlarmSettings(ctx: Context) {
    if (Build.VERSION.SDK_INT >= 31) {
        try {
            val i = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${ctx.packageName}"))
            ctx.startActivity(i); return
        } catch (e: Exception) { }
    }
    Toast.makeText(ctx, "Exact alarms: check Settings → Apps → Medication Manager → Alarms & reminders.", Toast.LENGTH_LONG).show()
}
