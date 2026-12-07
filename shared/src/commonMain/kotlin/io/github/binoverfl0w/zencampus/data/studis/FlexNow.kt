package io.github.binoverfl0w.zencampus.data.studis

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Element

/**
 * The FlexNow 2 thin-client protocol STUDIS speaks. Every action is a form POST to `FrontControllerSS` with
 * `reqMode=FN2AJAX`, a `Window`, an `Event` and the `sc1`/`sc2` pair the server signed into the page; the answer is an
 * `XMLMsgClient` document whose `*HTMLParam` elements carry HTML fragments for named parts of the page.
 */
internal object FlexNow {
    /** One fragment of an answer: the page element it replaces (such as `#workColumn`) and its HTML. */
    data class Fragment(val kind: String, val target: String, val html: String)

    /** A call the page offers, with its parameters in the page's own order. */
    data class Action(val params: List<Pair<String, String>>) {
        val window: String? get() = params.firstOrNull { it.first == "Window" }?.second
        val event: String? get() = params.firstOrNull { it.first == "Event" }?.second
        operator fun get(name: String): String? = params.firstOrNull { it.first == name }?.second
        val signed: Boolean get() = window != null && event != null && get("sc1") != null && get("sc2") != null
    }

    private val fragmentPattern = Regex(
        """<(\w+HTMLParam)\b([^>]*)>\s*<!\[CDATA\[(.*?)]]>\s*</\1>""", RegexOption.DOT_MATCHES_ALL)
    private val targetPattern = Regex("""TargetElement\s*=\s*"([^"]*)"""")
    private val loadSimplePattern = Regex("""loadSimple\(\s*'FrontControllerSS'\s*,\s*'([^']*)'""")

    fun isAnswer(body: String): Boolean = body.contains("<XMLMsgClient>")

    fun fragments(body: String): List<Fragment> = fragmentPattern.findAll(body).map { match ->
        Fragment(match.groupValues[1], targetPattern.find(match.groupValues[2])?.groupValues?.get(1).orEmpty(), match.groupValues[3])
    }.toList()

    /** Parses the query string handed to `loadSimple` (already entity-decoded) into an [Action]. */
    fun parseQuery(query: String): Action = Action(query.split('&').mapNotNull { part ->
        val pair = part.split('=', limit = 2)
        if (pair.size == 2 && pair[0].isNotBlank()) pair[0] to pair[1] else null
    })

    /** Every signed `loadSimple('FrontControllerSS', …)` call in the `onclick` handlers under [root]. */
    fun actions(root: Element): List<Action> = root.select("[onclick]").flatMap { element ->
        loadSimplePattern.findAll(element.attr("onclick")).map { parseQuery(it.groupValues[1]) }
    }.filter { it.signed }

    fun action(root: Element, window: String, event: String): Action? =
        actions(root).firstOrNull { it.window == window && it.event == event }

    /** The hidden and checked inputs of a FlexNow form, sent the way `loadFormSimple` serialises it. */
    fun formAction(form: Element): Action = Action(form.select("input[name]").filter { input ->
        when (input.attr("type").lowercase()) {
            "checkbox", "radio" -> input.hasAttr("checked")
            "button", "submit", "image", "file" -> false
            else -> true
        }
    }.map { it.attr("name") to it.attr("value") })

    fun html(fragment: Fragment): Element = Ksoup.parse(fragment.html, "https://studiswebstud.zv.uni-augsburg.de/FN2SSS/").body()
}
