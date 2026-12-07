package io.github.binoverfl0w.zencampus.data.studis

import com.fleeksoft.ksoup.Ksoup
import io.github.binoverfl0w.zencampus.data.services.campusHtml
import io.github.binoverfl0w.zencampus.model.*
import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.*
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.statement.HttpResponse
import io.ktor.http.*
import io.github.binoverfl0w.zencampus.data.ZenLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import kotlinx.serialization.Serializable

interface StudisProvider {
    /** Reads the offered exams and the registered and completed exams. Never changes anything in STUDIS. */
    suspend fun overview(): StudisOverview
    /** The exam offers STUDIS shows for the module [code] in "An-/Abmeldung Prüfungen". Only reads. */
    suspend fun examOptions(code: String): List<StudisExamOption> = emptyList()
    /**
     * Sends one registration (or withdrawal) for [option], once: the only call that changes anything in STUDIS. A
     * failure after sending is reported as uncertain and never retried.
     */
    suspend fun register(option: StudisExamOption): StudisRegistrationResult =
        StudisRegistrationResult(StudisRegistrationStatus.DENIED, "", null)
}

/**
 * A verified STUDIS sign-in. STUDIS ties its session to the browser that signed in: its exact [userAgent] and, for
 * Chromium-based browsers, its `sec-ch-ua` client hint. The app keeps both ([clientHints] holds the `sec-ch-ua…`
 * headers that browser sends) and repeats them with every call. The start page cannot be loaded again (a GET sends the browser back to
 * the sign-in), so [menu] keeps the signed menu calls from the page the sign-in handed over, as `loadSimple` query
 * strings; they stay valid for the session. Neither contains personal data.
 */
@Serializable data class StudisSession(
    val connectionId: String, val cookie: String, val userAgent: String, val menu: List<String>,
    val clientHints: Map<String, String> = emptyMap(),
)

/**
 * Reads STUDIS with the session cookies the official sign-in left on the STUDIS host (`JSESSIONID` for `/FN2SSS` and
 * the Shibboleth `_shibsession_…` cookie), only to [STUDIS_HOME]. It sends the read events it lists and, in [register],
 * the one basket submit; a redirect, a sign-in page or a FlexNow redirect instruction means the session has ended.
 */
class FlexNowStudisProvider(
    private val client: () -> HttpClient, private val session: StudisSession,
    private val onCookieChanged: suspend (String) -> Unit = {}, private val clock: () -> Long = ::nowMillis,
) : StudisProvider {
    private val mutex = Mutex()
    private val cookies = session.cookie.split(';').mapNotNull {
        val p = it.trim().split('=', limit = 2); if (p.size == 2 && p[0].isNotBlank()) p[0] to p[1] else null
    }.toMap().toMutableMap()
    private val menu = session.menu.map(FlexNow::parseQuery).filter { it.signed }

    fun sessionCookie(): String = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }

    override suspend fun overview(): StudisOverview = withContext(Dispatchers.Default) { mutex.withLock { readOverview() } }

    private suspend fun readOverview(): StudisOverview {
        val offered = readOffered()
        val (programmes, registered, passed) = readStudentData()
        return StudisOverview(programmes.ifEmpty { offered.map { it.programme }.distinct() }, offered, registered, passed, clock(), STUDIS_FORMAT)
    }

    override suspend fun examOptions(code: String): List<StudisExamOption> = withContext(Dispatchers.Default) { mutex.withLock {
        val page = send(menuCall("Navigation", "pruefungenAnAbSelektiert")).map(FlexNow::html)
        val links = page.flatMap { StudisRegistrationParser.moduleLinks(it, code) }.distinctBy { it.params }
        links.flatMap { select -> send(select).flatMap { StudisRegistrationParser.options(FlexNow.html(it), code) } }
    } }

    override suspend fun register(option: StudisExamOption): StudisRegistrationResult = withContext(Dispatchers.Default) { mutex.withLock {
        // Load the registration page and the module again, so STUDIS is where the official page would be when sending;
        // the submit then goes out on the connection these reads just used.
        val page = send(menuCall("Navigation", "pruefungenAnAbSelektiert")).map(FlexNow::html)
        val submit = page.firstNotNullOfOrNull(StudisRegistrationParser::submitForm) ?: throw CampusException(FailureKind.INVALID_RESPONSE)
        val select = page.flatMap { StudisRegistrationParser.moduleLinks(it, option.code) }
            .firstOrNull { it["wahlpflicht"].orEmpty() == option.wahlpflicht }
        val fresh = select?.let { send(it) }?.flatMap { StudisRegistrationParser.options(FlexNow.html(it), option.code) }
            ?.firstOrNull { it.key == option.key && it.operation == option.operation }
        if (fresh == null) ZenLog.info("studis", "not sent: the offer changed")
        fresh ?: return@withLock StudisRegistrationResult(StudisRegistrationStatus.DENIED, "", null)
        val request = FlexNow.Action(listOf("korbelemente" to StudisRegistrationParser.basketEntry(fresh)) + submit.params +
            listOf("studiumWahlpflicht" to fresh.studiumWahlpflicht, "studium" to fresh.studium, "wahlpflicht" to fresh.wahlpflicht))
        val answer = try { sendOnce(request) } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                ZenLog.warn("studis", "registration answer unclear", e)
                return@withLock StudisRegistrationResult(StudisRegistrationStatus.UNCERTAIN, "", readAfter())
            }
        val outcome = StudisRegistrationParser.outcome(answer, fresh.fields["Prfang"].orEmpty())
        StudisRegistrationResult(when (outcome?.first) {
            true -> StudisRegistrationStatus.SUCCESS
            false -> StudisRegistrationStatus.DENIED
            null -> StudisRegistrationStatus.UNCERTAIN
        }, outcome?.second.orEmpty(), readAfter())
    } }

    private suspend fun readAfter(): StudisOverview? = try { readOverview() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    private fun menuCall(window: String, event: String) =
        menu.firstOrNull { it.window == window && it.event == event } ?: throw CampusException(FailureKind.INVALID_RESPONSE)

    private suspend fun readOffered(): List<StudisOfferedExam> {
        val list = menuCall("Termine", "termineSelektiert")
        val programmes = send(list).flatMap { StudisParser.offeredProgrammes(FlexNow.html(it)) }
        return programmes.flatMap { action -> send(action).flatMap { StudisParser.offeredExams(FlexNow.html(it)) } }
    }

    private suspend fun readStudentData(): Triple<List<String>, List<StudisExamRecord>?, List<StudisExamRecord>?> {
        val open = menuCall("Studentendaten", "studentendatenSelektiert")
        val page = send(open).map(FlexNow::html)
        val form = page.firstNotNullOfOrNull(StudisParser::studentDataForm) ?: throw CampusException(FailureKind.INVALID_RESPONSE)
        val programmes = page.flatMap(StudisParser::programmeNames)
        val data = send(form)
        fun part(target: String) = data.firstOrNull { it.target.startsWith(target) }?.let(FlexNow::html)
        return Triple(programmes,
            StudisParser.examRecords(part("#containerWorkDatenPrfAktuell"), "listePrffachAbgelegtAktuell"),
            StudisParser.examRecords(part("#containerWorkDatenPrfAbgelegt"), "listePrffachAbgelegt"))
    }

    private suspend fun send(action: FlexNow.Action): List<FlexNow.Fragment> {
        require(action.event in READ_EVENTS) { "STUDIS event ${action.event} is not a read" }
        // STUDIS closes idle connections after a few seconds, and the apps never repeat a POST on their own so that a
        // write cannot go out twice. A read can be repeated: one that lost its connection is tried once more.
        val body = try { post(action) } catch (e: IOException) {
            if (e is HttpRequestTimeoutException || e is SocketTimeoutException || e is ConnectTimeoutException) throw e
            ZenLog.info("studis", "${action.event} lost its connection; reading once more")
            post(action)
        }
        return FlexNow.fragments(body)
    }

    /** The registration submit: sent once, its raw answer returned for the outcome. */
    private suspend fun sendOnce(action: FlexNow.Action): String {
        require(action.event == SUBMIT_EVENT) { "STUDIS event ${action.event} is not the registration submit" }
        return post(action)
    }

    private suspend fun post(action: FlexNow.Action): String {
        val response = client().post(STUDIS_HOME) {
            headers()
            header("X-Requested-With", "XMLHttpRequest")
            setBody(FormDataContent(Parameters.build {
                append("reqMode", "FN2AJAX")
                action.params.forEach { (name, value) -> append(name, value) }
            }))
        }
        val body = checked(response)
        if (!FlexNow.isAnswer(body)) throw CampusException(FailureKind.INVALID_RESPONSE)
        if (body.contains("<RedirectParam")) {
            ZenLog.info("studis", "STUDIS ended the session")
            throw CampusException(FailureKind.AUTHENTICATION)
        }
        return body
    }

    private fun HttpRequestBuilder.headers() {
        header(HttpHeaders.Cookie, sessionCookie())
        header(HttpHeaders.UserAgent, session.userAgent)
        session.clientHints.filterKeys { it in CLIENT_HINTS }.forEach { (name, value) -> header(name, value) }
        header(HttpHeaders.Accept, "text/html, application/xml, text/xml")
    }

    private suspend fun checked(response: HttpResponse): String {
        response.headers.getAll(HttpHeaders.SetCookie).orEmpty().forEach { header ->
            val pair = header.substringBefore(';').split('=', limit = 2)
            if (pair.size == 2 && pair[0].matches(Regex("[A-Za-z0-9_-]{1,160}"))) {
                if (pair[1].isBlank() || header.contains("Max-Age=0", true)) cookies.remove(pair[0]) else cookies[pair[0]] = pair[1]
            }
        }
        onCookieChanged(sessionCookie())
        val status = response.status.value
        if (status in 300..399 || status == 401 || status == 403) {
            ZenLog.info("studis", "STUDIS redirected (HTTP $status)")
            throw CampusException(FailureKind.AUTHENTICATION, httpStatus = status)
        }
        if (status >= 500) throw CampusException(FailureKind.SERVER, httpStatus = status)
        if (status !in 200..299) throw CampusException(FailureKind.INVALID_RESPONSE, httpStatus = status)
        val body = try { response.campusHtml() } catch (e: CancellationException) { throw e }
            catch (e: Exception) { throw CampusException(FailureKind.OFFLINE, e) }
        if (body.contains("SAMLRequest") || body.contains("SAMLResponse")) {
            ZenLog.warn("studis", "answered with a sign-in page")
            throw CampusException(FailureKind.AUTHENTICATION)
        }
        return body
    }

    companion object {
        /** The client hints a Chromium browser sends with every request; STUDIS checks `sec-ch-ua`. */
        val CLIENT_HINTS = setOf("sec-ch-ua", "sec-ch-ua-mobile", "sec-ch-ua-platform")

        /**
         * JavaScript the sign-in browser evaluates on the STUDIS page: a JSON object of the client hints it sends, built
         * from `navigator.userAgentData` exactly as Chromium writes the headers; `{}` in browsers without them.
         */
        const val CLIENT_HINTS_SCRIPT = "JSON.stringify(navigator.userAgentData ? {" +
            "'sec-ch-ua': navigator.userAgentData.brands.map(b => '\"' + b.brand + '\";v=\"' + b.version + '\"').join(', ')," +
            "'sec-ch-ua-mobile': navigator.userAgentData.mobile ? '?1' : '?0'," +
            "'sec-ch-ua-platform': '\"' + navigator.userAgentData.platform + '\"'} : {})"

        /** The hints from [CLIENT_HINTS_SCRIPT]'s JSON, keeping only known names and header-safe values. */
        fun clientHints(json: String): Map<String, String> = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(json).let { it as kotlinx.serialization.json.JsonObject }
                .mapNotNull { (name, value) ->
                    val text = (value as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
                    if (name in CLIENT_HINTS && text != null && text.length <= 300 && text.all { it in ' '..'~' }) name to text else null
                }.toMap()
        }.getOrDefault(emptyMap())

        /** The signed menu calls of a STUDIS start page (the HTML the sign-in ends on); empty when it is not one. */
        fun menu(startPage: String): List<String> {
            val doc = Ksoup.parse(startPage, STUDIS_HOME)
            val nav = doc.selectFirst("#containerNav") ?: return emptyList()
            return FlexNow.actions(nav).filter { it.event in MENU_EVENTS }
                .map { action -> action.params.joinToString("&") { "${it.first}=${it.second}" } }.distinct()
        }

        private val MENU_EVENTS = setOf("termineSelektiert", "studentendatenSelektiert", "pruefungenAnAbSelektiert")

        /** The only events this reader sends; all of them only display data. */
        val READ_EVENTS = setOf("termineSelektiert", "studfachSelektiert", "studentendatenSelektiert", "anzeigenFuerStudfaecherSelektiert",
            "pruefungenAnAbSelektiert", "prffachSelektiertFuerTeilprf")
        /** The one event that changes STUDIS: submitting the basket ("Verbindlich an- oder abmelden"). */
        const val SUBMIT_EVENT = "warenkorbAbschickenSelektiert"
    }
}
