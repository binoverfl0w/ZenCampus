package io.github.binoverfl0w.zencampus.ui.study

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.binoverfl0w.zencampus.data.studis.StudisExamOption
import io.github.binoverfl0w.zencampus.data.studis.StudisRegistrationResult
import io.github.binoverfl0w.zencampus.data.studis.StudisRegistrationStatus
import io.github.binoverfl0w.zencampus.data.studis.StudisState
import io.github.binoverfl0w.zencampus.model.*
import io.github.binoverfl0w.zencampus.ui.Words
import io.github.binoverfl0w.zencampus.ui.design.*
import io.github.binoverfl0w.zencampus.ui.exam
import kotlin.time.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toLocalDateTime

/** How often opening the screen reads STUDIS again. */
private const val EXAMS_STALE_MILLIS = 10 * 60_000L

/**
 * Exams from STUDIS: the registration window, offered exams for the student's DigiCampus courses, registrations,
 * results and every exam on offer. Read-only; STUDIS is changed only through the confirmed registration flow.
 */
@Composable
fun ExamsScreen(
    state: StudisState, courses: List<Course>, connecting: Boolean, now: Long,
    onConnect: () -> Unit, onRefresh: () -> Unit, onOpenStudis: () -> Unit, onDisconnect: () -> Unit,
    loadOptions: suspend (String) -> List<StudisExamOption> = { emptyList() },
    register: suspend (StudisExamOption) -> StudisRegistrationResult = { StudisRegistrationResult(StudisRegistrationStatus.DENIED, "", null) },
) {
    val words = LocalWords.current
    val overview = state.overview
    // Read again when the data is old, or when it came from an older version of the reader (after an app update).
    val stale = overview == null || !overview.current || now - overview.fetchedAt > EXAMS_STALE_MILLIS
    // Keyed on staleness too: data that ages while the screen is open, or a cache from an older reader, is read again.
    LaunchedEffect(state.connected, state.sessionExpired, stale) {
        if (state.connected && !state.sessionExpired && !state.refreshing && stale) onRefresh()
    }
    val campusNow = Instant.fromEpochMilliseconds(now).toLocalDateTime(CAMPUS_ZONE)
    val registeredCodes = overview?.registered.orEmpty().mapNotNull { it.code }.toSet()
    // Registered exams are listed under Registered; the suggestions only show what is still to do.
    val suggestions = remember(overview, courses) {
        overview?.let { suggestExams(it.offered, courses) }.orEmpty().filter { it.exam.code !in registeredCodes }
    }
    var showAll by rememberSaveable { mutableStateOf(false) }
    // The exam a dialog is open for, and whether it withdraws (true) or registers (false).
    var registering by remember { mutableStateOf<Pair<StudisOfferedExam, Boolean>?>(null) }
    val canRegister = state.connected && !state.sessionExpired
    fun action(exam: StudisOfferedExam): (() -> Unit)? = when {
        exam.code != null && exam.code in registeredCodes -> null
        canRegister && exam.code != null && exam.registration?.isOpen(campusNow) == true -> ({ registering = exam to false })
        else -> null
    }
    LazyColumn(Modifier.fillMaxSize().testTag("exams-scroll"), contentPadding = PaddingValues(horizontal = Zen.gutter, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            ScreenTitle(words.exam("title"), words.exam("body"))
            overview?.let { Spacer(Modifier.height(8.dp)); SmallLabel(words.exam("updated").fill(words.age(it.fetchedAt, now))) }
        }
        if (!state.connected) item {
            ZenPanel(Modifier.fillMaxWidth().testTag("exams-connect")) {
                Text(words.exam("connect"), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(6.dp)); SmallLabel(words.exam("connect_body"))
                Spacer(Modifier.height(12.dp))
                ZenButton(words.exam(if (connecting) "connecting" else "connect"), onConnect, style = ButtonStyle.PRIMARY, enabled = !connecting)
            }
        } else if (state.sessionExpired) item {
            ZenPanel(Modifier.fillMaxWidth().testTag("exams-expired")) {
                SmallLabel(words.exam("expired"))
                Spacer(Modifier.height(10.dp))
                ZenButton(words.exam("sign_in_again"), onConnect, style = ButtonStyle.PRIMARY, enabled = !connecting)
            }
        } else if (state.error != null) item {
            SmallLabel(words.exam("load_failed"), MaterialTheme.colorScheme.error)
        }
        if (overview != null) {
            registrationWindow(overview.offered, campusNow)?.let { (open, at) -> item {
                ZenPanel(Modifier.fillMaxWidth().testTag("exams-window")) {
                    Text(words.exam(if (open) "window_open" else "window_upcoming").fill(words.dateTime(at)),
                        style = MaterialTheme.typography.titleMedium)
                }
            } }
            if (suggestions.isNotEmpty()) {
                item { SectionTitle(words.exam("from_courses")); SmallLabel(words.exam("from_courses_body")) }
                item(key = "exams-suggested") { Column {
                    suggestions.forEachIndexed { index, suggestion ->
                        OfferedExamRow(suggestion.exam, GroupPosition.of(index, suggestions.size), campusNow,
                            suggestion.courses.joinToString(" · ") { it.title }, false, action(suggestion.exam))
                    }
                } }
            }
            item { SectionTitle(words.exam("registered")) }
            item(key = "exams-registered") {
                RecordList(overview.registered, words.exam("registered_none")) { record ->
                    // Withdrawal while STUDIS' withdrawal window for that exam is open, from the offer with the same module code.
                    val offer = overview.offered.firstOrNull { it.code != null && it.code == record.code }
                    if (canRegister && offer != null && offer.deregistration?.isOpen(campusNow) == true) ({ registering = offer to true }) else null
                }
            }
            item { SectionTitle(words.exam("results")) }
            item(key = "exams-results") { RecordList(overview.passed, words.exam("results_none")) { null } }
            item { SectionTitle(words.exam("offered"), if (overview.offered.size > 5) words.exam(if (showAll) "show_less" else "show_all")
                .fill(overview.offered.size) else null) { showAll = !showAll } }
            item(key = "exams-offered") { Column {
                val shown = if (showAll) overview.offered else overview.offered.take(5)
                if (shown.isEmpty()) SmallLabel(words.exam("offered_none"))
                shown.forEachIndexed { index, exam ->
                    OfferedExamRow(exam, GroupPosition.of(index, shown.size), campusNow, exam.programme, exam.code in registeredCodes, action(exam))
                }
            } }
        }
        if (state.connected || overview != null) item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ZenLink(words.exam("open_studis"), onOpenStudis)
                if (state.connected) ZenLink(words.exam("disconnect"), onDisconnect)
            }
        }
    }
    // Outside the list: a lazy list only composes the items on screen, so a dialog item there could stay unbuilt.
    RegistrationHost(registering, campusNow, loadOptions, register, onOpenStudis) { registering = null }
}

@Composable
private fun RegistrationHost(pending: Pair<StudisOfferedExam, Boolean>?, now: LocalDateTime, loadOptions: suspend (String) -> List<StudisExamOption>,
    register: suspend (StudisExamOption) -> StudisRegistrationResult, onOpenStudis: () -> Unit, onDismiss: () -> Unit) {
    val words = LocalWords.current
    val (exam, withdraw) = pending ?: return
    // Registering names the withdrawal deadline; withdrawing names until when one can register again.
    val window = if (withdraw) exam.registration else exam.deregistration
    ExamRegistrationDialog(exam, window?.takeIf { now < it.closes }?.let { words.dateTime(it.closes) }, withdraw,
        loadOptions, register, onOpenStudis, onDismiss)
}

@Composable
private fun OfferedExamRow(exam: StudisOfferedExam, position: GroupPosition, now: LocalDateTime, overline: String,
    registered: Boolean = false, onRegister: (() -> Unit)? = null) {
    val words = LocalWords.current
    val facts = listOfNotNull(exam.code, exam.credits?.let { words.exam("credits").fill(it) },
        listOfNotNull(exam.semester, exam.sitting).joinToString(" ").takeIf { it.isNotBlank() }).joinToString(" · ")
    val window = exam.registration?.let { period ->
        "${words.exam("registration")} ${when {
            period.isOpen(now) -> words.exam("until").fill(words.dateTime(period.closes))
            now < period.opens -> words.dateTime(period.opens)
            else -> words.dateTime(period.closes)
        }}"
    }.orEmpty()
    ZenListItem(position) {
        ZenIconTile(if (registered) Symbol.CHECK else Symbol.TASK)
        ZenListText(exam.title.removeCode(exam.code), facts, if (registered) words.exam("registered_badge") else window,
            Modifier.weight(1f), overline = overline)
        if (onRegister != null) ZenButton(words.exam("register"), onRegister, Modifier.testTag("exam-register-${exam.code}"))
    }
}

@Composable
private fun RecordList(records: List<StudisExamRecord>?, none: String, action: (StudisExamRecord) -> (() -> Unit)?) {
    val words = LocalWords.current
    when {
        records == null -> SmallLabel(words.exam("unreadable"))
        records.isEmpty() -> SmallLabel(none)
        else -> Column { records.forEachIndexed { index, record ->
            ZenListItem(GroupPosition.of(index, records.size)) {
                ZenIconTile(if (record.grade != null) Symbol.CHECK else Symbol.CLOCK)
                ZenListText(record.title.removeCode(record.code),
                    listOfNotNull(record.code, record.attempt, record.semester).joinToString(" · "),
                    record.grade ?: record.status.orEmpty(), Modifier.weight(1f), overline = record.group ?: record.programme)
                action(record)?.let { ZenButton(words.exam("withdraw"), it, Modifier.testTag("exam-withdraw-${record.code}"), style = ButtonStyle.OUTLINE) }
            }
        } }
    }
}

/** The current window (open, closes) or the next one (upcoming, opens), from the exams STUDIS offers. */
internal fun registrationWindow(offered: List<StudisOfferedExam>, now: LocalDateTime): Pair<Boolean, LocalDateTime>? {
    val periods = offered.mapNotNull { it.registration }
    periods.filter { it.isOpen(now) }.maxByOrNull { it.closes }?.let { return true to it.closes }
    return periods.filter { it.opens > now }.minByOrNull { it.opens }?.let { false to it.opens }
}

private fun String.removeCode(code: String?): String =
    if (code == null) this else replace(code, "").replace(Regex("\\s{2,}"), " ").trim().ifBlank { this }

private fun Words.dateTime(value: LocalDateTime): String =
    "${formatDate(value.date)}, ${value.hour.toString().padStart(2, '0')}:${value.minute.toString().padStart(2, '0')}"

private fun String.fill(value: Any): String = replace(if (value is Int) "%d" else "%s", value.toString())
