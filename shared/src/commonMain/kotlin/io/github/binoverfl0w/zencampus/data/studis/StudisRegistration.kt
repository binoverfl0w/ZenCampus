package io.github.binoverfl0w.zencampus.data.studis

import com.fleeksoft.ksoup.nodes.Element
import io.github.binoverfl0w.zencampus.model.StudisOverview
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * One exam date STUDIS offers for a module in "An-/Abmeldung Prüfungen" (step 2), with everything the official page
 * puts into its basket for it. [context] names the module group and module, because a module can sit in more than
 * one group and the student chooses which one counts.
 */
data class StudisExamOption(
    val code: String,
    val context: String,
    val title: String,
    val session: String,
    val parts: List<String>,
    val examiners: List<String>,
    /** `op_ANmelden` to register, `Abmelden` to withdraw: the page's own words, sent back unchanged. */
    val operation: String,
    internal val fields: Map<String, String>,
    internal val examinerValues: List<String>,
    internal val lv: String,
    internal val wahlpflicht: String,
    internal val studiumWahlpflicht: String,
    internal val studium: String,
) {
    val registers: Boolean get() = operation.equals("op_ANmelden", ignoreCase = true)
    /**
     * STUDIS offers withdrawal for an exam the student is registered for; its page writes the operation as `Abmelden`
     * (`op_ABmelden` in its scripts resolves to that word).
     */
    val withdraws: Boolean get() = operation == "Abmelden"
    /** Identifies the same offer on a freshly loaded page: everything that is sent for it. */
    val key: String get() = (listOf("Fachgruppe", "Teilprf", "Studfach", "Prffach", "Prffachver", "Studab", "Studabver",
        "Semesternr", "Terminnr", "Prfang", "Po").map { fields[it].orEmpty() } + examinerValues + listOf(lv, wahlpflicht, studiumWahlpflicht, studium))
        .joinToString("|")
}

enum class StudisRegistrationStatus { SUCCESS, DENIED, UNCERTAIN }

/** What STUDIS answered: [message] is its own wording; [overview] is the re-read after sending, when it worked. */
data class StudisRegistrationResult(val status: StudisRegistrationStatus, val message: String, val overview: StudisOverview?)

internal object StudisRegistrationParser {
    private val fieldNames = listOf("Fachgruppe", "Teilprf", "Studfach", "Prffach", "Prffachver", "Studab", "Studabver",
        "Semesternr", "Terminnr", "Prfang", "Po")
    private val pushPattern = Regex("""pushIntoWarenkorbPrf\(\s*this\s*,\s*'([A-Za-z_]+)'""")

    /** The module links of the registration tree whose module code is [code] (one per module group it sits in). */
    fun moduleLinks(root: Element, code: String): List<FlexNow.Action> {
        val pattern = Regex("""\b${Regex.escape(code)}\b""")
        return root.select("a.studiumAnchor[onclick]").filter { pattern.containsMatchIn(it.text()) }.mapNotNull { link ->
            FlexNow.actions(link).firstOrNull { it.window == "Prf" && it.event == "prffachSelektiertFuerTeilprf" }
        }
    }

    /** The submit form of the basket (`#tanFormPrf`), present on the registration page. */
    fun submitForm(root: Element): FlexNow.Action? =
        root.selectFirst("form#tanFormPrf")?.let(FlexNow::formAction)?.takeIf { it.signed && it.event == "warenkorbAbschickenSelektiert" }

    /**
     * The exam offers of a selected module. An offer whose examiner or part has to be chosen (more than one choice),
     * or whose basket button is unclear, is left out: the app only sends what the page itself would send without a
     * choice.
     */
    fun options(root: Element, code: String): List<StudisExamOption> {
        // STUDIS sends the contents of #containerListeTeilprf (that element is the fragment's target), not the element.
        val container = root.selectFirst("#containerListeTeilprf")
            ?: root.takeIf { it.selectFirst("input#wahlpflicht, div.PrfContainer, p.keineTeilprf") != null } ?: return emptyList()
        val wahlpflicht = container.selectFirst("input#wahlpflicht")?.attr("value").orEmpty()
        val studiumWahlpflicht = container.selectFirst("input#studiumWahlpflicht")?.attr("value").orEmpty()
        // The page reads #studium the same way; when it is missing it sends the word "undefined", and so does the app.
        val studium = container.selectFirst("input#studium")?.attr("value") ?: "undefined"
        val context = container.selectFirst(".prffachKontext")?.text()?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        return container.select("div.PrfContainer").flatMap { exam ->
            val title = exam.selectFirst(".teilprfBezeichner")?.text()?.trim().orEmpty()
            val blocks = exam.select("div.prfangBlock")
            // The basket button sits in a date's own block (withdrawal) or once for the whole exam (registration). A
            // shared button only counts for an exam with a single date; any block with two different buttons is unclear.
            val shared = operations(exam.select("a[onclick]").filter { link -> link.parents().none { it in blocks } })
            blocks.mapNotNull { block ->
                val own = operations(block.select("a[onclick]"))
                val operation = when {
                    own.isNotEmpty() -> own.singleOrNull()
                    blocks.size == 1 -> shared.singleOrNull()
                    else -> null
                } ?: return@mapNotNull null
                val form = block.selectFirst("form.prfangForm") ?: return@mapNotNull null
                val fields = fieldNames.associateWith { name -> form.selectFirst("input[name=$name]")?.attr("value").orEmpty() }
                if (fields["Prfang"].isNullOrBlank() || fields["Prffach"].isNullOrBlank()) return@mapNotNull null
                val checked = block.select("input[name=checked4Anmeldung]")
                if (checked.any { !it.hasAttr("checked") }) return@mapNotNull null
                val parts = checked.mapNotNull { it.attr("id").removePrefix("checkboxTeilprfteil").takeIf(String::isNotBlank) }
                val selects = block.select("select.pruefer")
                if (selects.any { it.select("option").size != 1 }) return@mapNotNull null
                val examinerValues = selects.mapNotNull { select ->
                    select.selectFirst("option")?.attr("value")?.takeIf { value -> value.substringBefore(';') in parts }
                }
                // Every examiner shown must be one that is sent.
                if (examinerValues.size != selects.size) return@mapNotNull null
                StudisExamOption(
                    code = code, context = context, title = title,
                    session = block.selectFirst(".PrfangTermin")?.text()?.removeSuffix("Auswählen")?.replace(Regex("\\s+"), " ")?.trim().orEmpty(),
                    parts = block.select(".TeilprfTeils").map { it.text().trim() },
                    examiners = selects.mapNotNull { it.selectFirst("option")?.text()?.trim() },
                    operation = operation, fields = fields, examinerValues = examinerValues,
                    lv = form.selectFirst("input[name=Lv]")?.attr("value") ?: "-1",
                    wahlpflicht = wahlpflicht, studiumWahlpflicht = studiumWahlpflicht, studium = studium,
                )
            }
        }
    }

    private fun operations(links: List<Element>): Set<String> =
        links.mapNotNull { pushPattern.find(it.attr("onclick"))?.groupValues?.get(1) }.toSet()

    /** The basket entry exactly as the page's `KorbElement` serialises it. */
    fun basketEntry(option: StudisExamOption): String = JsonArray(listOf(JsonObject(linkedMapOf(
        "op" to JsonPrimitive(option.operation),
        "fachgruppe" to JsonPrimitive(option.fields["Fachgruppe"].orEmpty()),
        "teilprf" to JsonPrimitive(option.fields["Teilprf"].orEmpty()),
        "studfach" to JsonPrimitive(option.fields["Studfach"].orEmpty()),
        "prffach" to JsonPrimitive(option.fields["Prffach"].orEmpty()),
        "prffachver" to JsonPrimitive(option.fields["Prffachver"].orEmpty()),
        "studab" to JsonPrimitive(option.fields["Studab"].orEmpty()),
        "studabver" to JsonPrimitive(option.fields["Studabver"].orEmpty()),
        "po" to JsonPrimitive(option.fields["Po"].orEmpty()),
        "semesternr" to JsonPrimitive(option.fields["Semesternr"].orEmpty()),
        "terminnr" to JsonPrimitive(option.fields["Terminnr"].orEmpty()),
        "prfang" to JsonPrimitive(option.fields["Prfang"].orEmpty()),
        "lv" to JsonPrimitive(option.lv),
        "fv" to JsonPrimitive("NA"),
        "pruefer" to JsonArray(option.examinerValues.map(::JsonPrimitive)),
    )))).toString()

    /**
     * STUDIS reports each basket entry with a call `updateWarenkorbPrf(…, prfang, lv, erfolg, bemerkung, persönlicher
     * Text, …)`. Returns (success, message) for [prfang], or null when the answer does not say clearly.
     */
    fun outcome(answer: String, prfang: String): Pair<Boolean, String>? {
        Regex("""updateWarenkorbPrf\s*\(""").findAll(answer).forEach { call ->
            val args = arguments(answer, call.range.last + 1) ?: return@forEach
            if (args.size >= 15 && args[11] == prfang) {
                val message = listOfNotNull(args[14], args.getOrNull(15)).filter { it.isNotBlank() }.joinToString(" ")
                return when (args[13]) { "true" -> true; "false" -> false; else -> return null } to message
            }
        }
        return null
    }

    /** The JavaScript arguments starting at [start] (just after the opening bracket): string and bare literals only. */
    private fun arguments(text: String, start: Int): List<String>? {
        val out = mutableListOf<String>()
        var i = start
        while (i < text.length) {
            while (i < text.length && text[i].isWhitespace()) i++
            if (i >= text.length) return null
            when (val c = text[i]) {
                ')' -> return out
                ',' -> i++
                '\'', '"' -> {
                    val value = StringBuilder(); i++
                    while (i < text.length && text[i] != c) {
                        if (text[i] == '\\' && i + 1 < text.length) { i++ }
                        value.append(text[i]); i++
                    }
                    if (i >= text.length) return null
                    out += value.toString(); i++
                }
                else -> {
                    val end = (i until text.length).firstOrNull { text[it] == ',' || text[it] == ')' } ?: return null
                    out += text.substring(i, end).trim(); i = end
                }
            }
        }
        return null
    }
}
