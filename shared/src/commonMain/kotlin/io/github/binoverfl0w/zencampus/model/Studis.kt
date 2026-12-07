package io.github.binoverfl0w.zencampus.model

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.Serializable

/** STUDIS, the university's exam administration (FlexNow 2 student self-service). */
const val STUDIS_ORIGIN = "https://studiswebstud.zv.uni-augsburg.de"
const val STUDIS_HOME = "$STUDIS_ORIGIN/FN2SSS/FrontControllerSS"

/** A registration or deregistration window as STUDIS states it, in campus time; the end is exclusive. */
@Serializable data class StudisPeriod(val opens: LocalDateTime, val closes: LocalDateTime) {
    fun isOpen(now: LocalDateTime): Boolean = now >= opens && now < closes
}

/**
 * One exam date STUDIS offers for a degree programme ("Angebotene Prüfungen"). [code] and [credits] are read from the
 * module title when it carries them; [semester] is STUDIS' own label such as "WS26/27".
 */
@Serializable data class StudisOfferedExam(
    val programme: String,
    val module: String,
    val title: String,
    val code: String? = null,
    val credits: Int? = null,
    val semester: String? = null,
    /** "Regulärer Termin", "Wiederholungstermin" and so on, as STUDIS words it. */
    val sitting: String? = null,
    val registration: StudisPeriod? = null,
    val deregistration: StudisPeriod? = null,
)

/**
 * A registered or completed exam from the student data page. Only the exam itself is kept: STUDIS shows the
 * student's address, phone numbers and date of birth on the same page, and the app never reads or stores those.
 */
@Serializable data class StudisExamRecord(
    val programme: String,
    val title: String,
    val code: String? = null,
    /** The module the exam belongs to ("Mathematical Methods in Data Science A (8 LP) MTH-4270"). */
    val module: String? = null,
    /** The module group it counts in ("A: Core Data Science Methods (32 LP Pflicht)"). */
    val group: String? = null,
    /** "Versuch 1": which attempt this is. */
    val attempt: String? = null,
    val semester: String? = null,
    /** The grade as STUDIS prints it ("1,7", "bestanden"); null while it is not published. */
    val grade: String? = null,
    val credits: Int? = null,
    /** STUDIS' own status words, kept for display. */
    val status: String? = null,
)

/**
 * What the app reads from STUDIS. A null list means STUDIS showed something the app could not read, so the
 * screen says so instead of claiming there is nothing; an empty list means STUDIS itself said there is nothing.
 */
@Serializable data class StudisOverview(
    val programmes: List<String>,
    val offered: List<StudisOfferedExam>,
    val registered: List<StudisExamRecord>?,
    val passed: List<StudisExamRecord>?,
    val fetchedAt: Long,
    /** The reader that produced it ([STUDIS_FORMAT]); a cache from an older reader is read again at once. */
    val format: Int = 0,
) {
    val current: Boolean get() = format >= STUDIS_FORMAT
}

/** Raised whenever reading STUDIS changes in a way that makes cached overviews incomplete. */
const val STUDIS_FORMAT = 1

/** An offered exam that belongs to a DigiCampus course the student is taking, with those courses. */
data class StudisSuggestion(val exam: StudisOfferedExam, val courses: List<Course>)

/**
 * The offered exams whose module code is the number of one of [courses]: DigiCampus numbers a course with its
 * module code ("INF-3031"), and exercises share their lecture's number. Courses without a module code (language
 * courses, for example) never match. Order follows [offered].
 */
fun suggestExams(offered: List<StudisOfferedExam>, courses: List<Course>): List<StudisSuggestion> {
    fun key(code: String) = code.trim().uppercase().takeIf { STUDIS_MODULE_CODE.matches(it) }
    val byCode = courses.groupBy { key(it.number) }.filterKeys { it != null }
    return offered.mapNotNull { exam -> exam.code?.let(::key)?.let(byCode::get)?.let { StudisSuggestion(exam, it) } }
}

private val STUDIS_MODULE_CODE = Regex("""[A-Z]{2,4}-(?:[A-Z]{2,4}-)?\d{3,5}""")
