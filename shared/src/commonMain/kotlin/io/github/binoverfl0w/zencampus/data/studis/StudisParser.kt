package io.github.binoverfl0w.zencampus.data.studis

import com.fleeksoft.ksoup.nodes.Element
import io.github.binoverfl0w.zencampus.model.StudisExamRecord
import io.github.binoverfl0w.zencampus.model.StudisOfferedExam
import io.github.binoverfl0w.zencampus.model.StudisPeriod
import kotlinx.datetime.LocalDateTime

/** Reads STUDIS' HTML fragments into models. Pure functions, so the fixtures in the tests cover them fully. */
internal object StudisParser {
    private val moduleCode = Regex("""\b[A-Z]{2,4}-(?:[A-Z]{2,4}-)?\d{3,5}\b""")
    private val credits = Regex("""\((\d{1,3})\s*LP\)""", RegexOption.IGNORE_CASE)
    private val semesterSuffix = Regex("""\(\s*Semester\s*:\s*([^)]*)\)\s*$""")
    private val dateTime = Regex("""(\d{1,2})\.(\d{1,2})\.(\d{4})\s*-\s*(\d{1,2}):(\d{2})""")
    private val nothing = Regex("""\bkeine\b.*\bvorhanden\b|\bno\b.*\b(available|exams?)\b""", RegexOption.IGNORE_CASE)
    private val grade = Regex("""(?<![\d,])([1-5],\d)(?![\d,])""")

    /** "Machine Learning (8 LP) INF-3033 (Machine Learning (8 LP) INF-3033 - Version 1)" → the part before the version. */
    fun withoutVersion(text: String): String {
        val trimmed = text.trim()
        if (!trimmed.endsWith(")")) return trimmed
        var depth = 0
        for (i in trimmed.indices.reversed()) {
            when (trimmed[i]) { ')' -> depth++; '(' -> depth-- }
            if (depth == 0) {
                val group = trimmed.substring(i)
                return if (Regex("""-\s*Version\s*\d+\)$""").containsMatchIn(group)) trimmed.substring(0, i).trim().ifBlank { trimmed } else trimmed
            }
        }
        return trimmed
    }

    /** "Anmeldung: 07.12.2026 - 12:00 Uhr bis 17.12.2026 - 12:00 Uhr" → that window; null when it names no two times. */
    fun period(text: String): StudisPeriod? {
        val times = dateTime.findAll(text).mapNotNull { m ->
            val (day, month, year, hour, minute) = m.destructured
            runCatching { LocalDateTime(year.toInt(), month.toInt(), day.toInt(), hour.toInt(), minute.toInt()) }.getOrNull()
        }.toList()
        return if (times.size >= 2 && times[0] <= times[1]) StudisPeriod(times[0], times[1]) else null
    }

    /** The programmes offered in "Angebotene Prüfungen", each with the call that lists its exam dates. */
    fun offeredProgrammes(root: Element): List<FlexNow.Action> =
        root.select("#listeStudentfach a[onclick]").mapNotNull { link ->
            FlexNow.actions(link).firstOrNull { it.window == "Termine" && it.event == "studfachSelektiert" }
        }

    /** The exam dates of one programme (`#listeStudiengangListe`). */
    fun offeredExams(root: Element): List<StudisOfferedExam> =
        root.select("#listeStudiengangListe > li").flatMap { programmeItem ->
            val programme = programmeItem.selectFirst("> span")?.text()?.trim().orEmpty()
            programmeItem.select("li.teilPrfItemList").flatMap { moduleItem ->
                val moduleText = moduleItem.selectFirst("> span")?.text()?.trim().orEmpty()
                val module = withoutVersion(moduleText)
                moduleItem.select("li.angebotTeilprfListe").mapNotNull { offer ->
                    val label = offer.selectFirst(".angebotTeilprf")?.text()?.trim().orEmpty()
                    if (label.isBlank() && module.isBlank()) return@mapNotNull null
                    val session = semesterSuffix.find(label)?.groupValues?.get(1)?.trim()
                    val title = semesterSuffix.replace(label, "").trim().ifBlank { module }
                    StudisOfferedExam(
                        programme = programme,
                        module = module,
                        title = title,
                        code = moduleCode.find(title)?.value ?: moduleCode.find(moduleText)?.value,
                        credits = (credits.find(title) ?: credits.find(moduleText))?.groupValues?.get(1)?.toIntOrNull(),
                        semester = session?.substringBefore(' ')?.takeIf { it.isNotBlank() },
                        sitting = session?.substringAfter(' ', "")?.trim()?.takeIf { it.isNotBlank() },
                        registration = offer.selectFirst(".anmeldeZeitenAn")?.text()?.let(::period),
                        deregistration = offer.selectFirst(".anmeldeZeitenAb")?.text()?.let(::period),
                    )
                }
            }
        }

    /** The programme form on the student data page (`#StudentfachSelektion`), with every programme ticked. */
    fun studentDataForm(root: Element): FlexNow.Action? {
        val form = root.selectFirst("form#StudentfachSelektion") ?: return null
        val base = FlexNow.formAction(form)
        val programmes = form.select("input[name=studentfaecher]").map { it.attr("value") }.filter { it.isNotBlank() }
        val action = FlexNow.Action(base.params.filterNot { it.first == "studentfaecher" } + programmes.map { "studentfaecher" to it })
        return action.takeIf { it.signed && programmes.isNotEmpty() }
    }

    fun programmeNames(root: Element): List<String> =
        root.select("form#StudentfachSelektion label").map { it.text().substringBefore(" (").trim() }.filter { it.isNotBlank() }

    /**
     * One exam list of the student data page: [listId] is `listePrffachAbgelegtAktuell` for registered exams and
     * `listePrffachAbgelegt` for completed ones. Empty when STUDIS says there are none; null when it shows entries
     * the app cannot read. Each exam is an item with a `span.teilprf`, nested in its module (`span.prffach`), its
     * module group and its programme (`span.studfach_blau`).
     */
    fun examRecords(container: Element?, listId: String): List<StudisExamRecord>? {
        container ?: return null
        val list = container.selectFirst("#$listId")
        if (list == null) {
            val text = container.text().trim()
            return if (text.isEmpty() || nothing.containsMatchIn(text)) emptyList() else null
        }
        val exams = list.select("li").filter { it.selectFirst("> span.teilprf") != null }
        if (exams.isEmpty()) return if (nothing.containsMatchIn(list.text())) emptyList() else null
        return exams.map { exam ->
            val moduleItem = exam.parents().firstOrNull { it.tagName() == "li" && it.selectFirst("> span.prffach") != null }
            val module = moduleItem?.selectFirst("> span.prffach")?.text()?.trim()
            val group = moduleItem?.ownText()?.trim()?.removeSuffix(":")?.trim()?.takeIf { it.isNotBlank() }
            val programme = exam.parents().firstOrNull { it.tagName() == "li" && it.selectFirst("> span.studfach_blau") != null }
                ?.selectFirst("> span.studfach_blau")?.text()?.removePrefix("Studiengang:")?.substringBefore(" (")?.trim().orEmpty()
            val lines = exam.select("> div").map { it.text().replace(Regex("\\s+"), " ").trim() }.filter { it.isNotEmpty() }
            val attemptLine = lines.firstOrNull { it.startsWith("Versuch", ignoreCase = true) || it.startsWith("Attempt", ignoreCase = true) }
            val status = exam.selectFirst("b, strong")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: lines.lastOrNull { it != attemptLine }
            StudisExamRecord(
                programme = programme,
                title = exam.selectFirst("> span.teilprf")!!.text().trim(),
                code = module?.let { moduleCode.find(it)?.value },
                module = module, group = group,
                attempt = attemptLine?.substringBefore(',')?.trim(),
                semester = attemptLine?.substringAfter(',', "")?.trim()?.takeIf { it.isNotBlank() },
                grade = lines.firstNotNullOfOrNull { line -> grade.find(line)?.groupValues?.get(1) },
                credits = module?.let { credits.find(it)?.groupValues?.get(1)?.toIntOrNull() },
                status = status,
            )
        }
    }
}
