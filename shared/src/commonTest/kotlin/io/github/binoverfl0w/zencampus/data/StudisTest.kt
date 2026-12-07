package io.github.binoverfl0w.zencampus.data

import io.github.binoverfl0w.zencampus.data.studis.FlexNow
import io.github.binoverfl0w.zencampus.data.studis.FlexNowStudisProvider
import io.github.binoverfl0w.zencampus.data.studis.StudisParser
import io.github.binoverfl0w.zencampus.data.studis.StudisSession
import io.github.binoverfl0w.zencampus.data.studis.StudisRegistrationStatus
import io.github.binoverfl0w.zencampus.model.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import kotlin.test.*
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDateTime

/** Fixtures follow STUDIS' real markup (FlexNow 2, December 2026) with fake tokens and no personal data. */
class StudisTest {
    private fun answer(vararg parts: Pair<String, String>) = """<?xml version="1.0" encoding="utf-8"?>
        <XMLMsgClient>${parts.joinToString("") { (target, html) ->
            """<WorkHTMLParam TargetElement="$target" PreFunc="" PostFunc="postFunction();" InsertMode1="replace" InsertMode2="fade">
            <![CDATA[<script type="text/javascript">function postFunction(){}</script>$html]]></WorkHTMLParam>"""
        }}<InfoHTMLParam TargetElement="#containerInfo #messageContent" InsertMode1="replace" InsertMode2="fade"><![CDATA[ ]]></InfoHTMLParam>
        </XMLMsgClient>"""

    private val home = """<html><body><div id="containerNav"><ul>
        <li><a class="selectable" href="javascript:void(0)" onclick="scrollToTop(); fillCachePrf(); fillCacheLv();
            loadSimple('FrontControllerSS','Window=Studentendaten&amp;Event=studentendatenSelektiert&amp;sc1=101&amp;sc2=AA01',true, 1, '#containerInfo');">Studierendendaten</a></li>
        <li><a class="selectable" href="javascript:void(0)" onclick="scrollToTop();
            loadSimple('FrontControllerSS','Window=Navigation&amp;Event=pruefungenAnAbSelektiert&amp;sc1=102&amp;sc2=AA02',true, 1, '#containerInfo');">An-/Abmeldung Prüfungen</a></li>
        <li><a class="selectable" href="javascript:void(0)" onclick="scrollToTop();fillCachePrf(); fillCacheLv();
            loadSimple('FrontControllerSS','Window=Termine&amp;Event=termineSelektiert&amp;sc1=103&amp;sc2=AA03',true, 1, '#containerInfo');">Angebotene Prüfungen</a></li>
        </ul></div></body></html>"""

    private val programmes = """<div id="listeStudentfach"><ul id="">
        <li class="teilnehmer"><a href="javascript:void(0)" onClick="loadSimple('FrontControllerSS','Window=Termine&amp;Event=studfachSelektiert&amp;sc1=104&amp;sc2=AA04&amp;studfach=MaDSc',true, 1)">Master Data Science</a></li>
        </ul></div><div id="containerWorkTerminListe"></div>"""

    private val offered = """<div id="listePrfang"><ul id="listeStudiengangListe">
        <li><span class="studfach_blau">Master Data Science</span><ul id="lvTeilprfs">
          <li class="teilPrfItemList"><span>Advanced Deep Learning (8LP) INF-0293 (Advanced Deep Learning (8 LP) INF-0293 - Version 1)</span><ul class="detailList">
            <li class="angebotTeilprfListe">
              <div class="angebotTeilprf" style="color:darkgrey;">INF-0293 Advanced Deep Learning (8LP) (Semester : WS26/27 Regulärer Termin) </div>
              <div class="anmeldeZeitenAn">Anmeldung: 07.12.2026 - 12:00 Uhr bis 17.12.2026 - 12:00 Uhr</div>
              <div class="anmeldeZeitenAb">Abmeldung: 07.12.2026 - 12:00 Uhr bis 17.12.2026 - 12:00 Uhr</div>
            </li></ul></li>
          <li class="teilPrfItemList"><span>Algebraische Geometrie (Algebraische Geometrie I (8 LP) MTH-1488 - Version 1)</span><ul class="detailList">
            <li class="angebotTeilprfListe">
              <div class="angebotTeilprf" style="color:darkgrey;">Algebraische Geometrie I (8 LP) MTH-1488 (Semester : WS26/27 Regulärer Termin) </div>
              <div class="anmeldeZeitenAn">Anmeldung: 07.12.2026 - 12:00 Uhr bis 17.12.2026 - 12:00 Uhr</div>
            </li></ul></li>
        </ul></li></ul></div>"""

    private val studentDataPage = """<div class="contentContainer"><form id="StudentfachSelektion">
          <input type="hidden" name="Window" value="Studentendaten" />
          <input type="hidden" name="Event" value="anzeigenFuerStudfaecherSelektiert" />
          <input type="hidden" name="sc1" value="105"/>
          <input type="hidden" name="sc2" value="AA05"/>
          <div class="labelledInput"><label for="MaDSc_1">Master Data Science (immatrikuliert)</label><input type="checkbox" name="studentfaecher" value="MaDSc" id="MaDSc_1" checked="checked" data-immatrikuliert="true"/></div>
        </form><a href="javascript:void(0)" class="btn" onClick="loadFormSimple('#StudentfachSelektion','FrontControllerSS',true,1);"><span>Allg. Daten und Prüfungen laden</span></a></div>"""

    /** The real answer also carries the student's address and phone numbers; the reader must ignore that part. */
    private val studentData = answer(
        "#containerWorkDatenAllgemein .contentContainer" to """<table class="grid"><tr><td>Adresse</td><td>Musterweg 1</td></tr></table>""",
        "#containerWorkDatenPrfAbgelegt .contentContainer" to """<div id="prfContainer">keine abgelegten Prüfungen vorhanden</div>""",
        "#containerWorkDatenPrfAktuell .contentContainer" to """<div id="prfContainer">keine angemeldeten Prüfungen vorhanden</div>""",
    )

    @Test fun answersSplitIntoFragmentsByTarget() {
        val fragments = FlexNow.fragments(studentData)
        assertEquals(listOf("#containerWorkDatenAllgemein .contentContainer", "#containerWorkDatenPrfAbgelegt .contentContainer",
            "#containerWorkDatenPrfAktuell .contentContainer", "#containerInfo #messageContent"), fragments.map { it.target })
        assertEquals("WorkHTMLParam", fragments.first().kind)
        assertTrue(fragments[1].html.contains("keine abgelegten Prüfungen"))
    }

    private val agent = "Mozilla/5.0 (Linux; Android 15; wv) AppleWebKit/537.36 Chrome/152.0 Mobile Safari/537.36"
    private fun session(cookie: String = "JSESSIONID=abc; _shibsession_x=def") =
        StudisSession("c1", cookie, agent, FlexNowStudisProvider.menu(home))

    @Test fun theHandedOverStartPageGivesTheSignedMenu() {
        assertEquals(listOf("Window=Studentendaten&Event=studentendatenSelektiert&sc1=101&sc2=AA01",
            "Window=Navigation&Event=pruefungenAnAbSelektiert&sc1=102&sc2=AA02",
            "Window=Termine&Event=termineSelektiert&sc1=103&sc2=AA03"), FlexNowStudisProvider.menu(home))
        assertEquals(emptyList(), FlexNowStudisProvider.menu("<html><body><form id='loginForm'></form></body></html>"))
    }

    @Test fun menuCallsKeepTheirSignedParameters() {
        val doc = com.fleeksoft.ksoup.Ksoup.parse(home).body()
        val termine = FlexNow.action(doc, "Termine", "termineSelektiert")
        assertEquals(listOf("Window" to "Termine", "Event" to "termineSelektiert", "sc1" to "103", "sc2" to "AA03"), termine?.params)
        assertNull(FlexNow.action(doc, "Prf", "warenkorbAbschickenSelektiert"))
        assertEquals(3, FlexNow.actions(doc).size)
    }

    @Test fun offeredExamsKeepCodesCreditsSittingsAndWindows() {
        val exams = StudisParser.offeredExams(FlexNow.html(FlexNow.fragments(answer("#containerWorkTerminListe" to offered)).first()))
        assertEquals(2, exams.size)
        val deep = exams[0]
        assertEquals("Master Data Science", deep.programme)
        assertEquals("Advanced Deep Learning (8LP) INF-0293", deep.module)
        assertEquals("INF-0293 Advanced Deep Learning (8LP)", deep.title)
        assertEquals("INF-0293", deep.code)
        assertEquals(8, deep.credits)
        assertEquals("WS26/27", deep.semester)
        assertEquals("Regulärer Termin", deep.sitting)
        val window = StudisPeriod(LocalDateTime(2026, 12, 7, 12, 0), LocalDateTime(2026, 12, 17, 12, 0))
        assertEquals(window, deep.registration)
        assertEquals(window, deep.deregistration)
        assertTrue(window.isOpen(LocalDateTime(2026, 12, 7, 12, 0)))
        assertFalse(window.isOpen(LocalDateTime(2026, 12, 7, 11, 59)))
        assertFalse(window.isOpen(LocalDateTime(2026, 12, 17, 12, 0)))
        assertEquals("MTH-1488", exams[1].code)
        assertNull(exams[1].deregistration)
    }

    @Test fun periodsNeedTwoOrderedTimes() {
        assertNull(StudisParser.period("Anmeldung: 07.12.2026 - 12:00 Uhr"))
        assertNull(StudisParser.period("Anmeldung: 17.12.2026 - 12:00 Uhr bis 07.12.2026 - 12:00 Uhr"))
        assertNull(StudisParser.period("Anmeldung: 31.02.2026 - 12:00 Uhr bis 07.03.2026 - 12:00 Uhr"))
    }

    @Test fun studentDataFormTicksEveryProgramme() {
        val root = FlexNow.html(FlexNow.fragments(answer("#workColumn" to studentDataPage)).first())
        val form = StudisParser.studentDataForm(root)
        assertEquals(listOf("Window" to "Studentendaten", "Event" to "anzeigenFuerStudfaecherSelektiert", "sc1" to "105",
            "sc2" to "AA05", "studentfaecher" to "MaDSc"), form?.params)
        assertEquals(listOf("Master Data Science"), StudisParser.programmeNames(root))
    }

    @Test fun emptyExamListsAreEmptyAndUnknownMarkupIsUnreadable() {
        val parts = FlexNow.fragments(studentData).associate { it.target to FlexNow.html(it) }
        assertEquals(emptyList(), StudisParser.examRecords(parts["#containerWorkDatenPrfAktuell .contentContainer"], "listePrffachAbgelegtAktuell"))
        assertEquals(emptyList(), StudisParser.examRecords(parts["#containerWorkDatenPrfAbgelegt .contentContainer"], "listePrffachAbgelegt"))
        val strange = FlexNow.html(FlexNow.Fragment("WorkHTMLParam", "x", "<div id='prfContainer'><p>Etwas Neues</p></div>"))
        assertNull(StudisParser.examRecords(strange, "listePrffachAbgelegt"))
        assertNull(StudisParser.examRecords(null, "listePrffachAbgelegt"))
    }

    @Test fun overviewSendsOnlyReadEventsWithTheSessionCookies() = runTest {
        val sent = mutableListOf<String>()
        val http = HttpClient(MockEngine { request ->
            assertEquals("studiswebstud.zv.uni-augsburg.de", request.url.host)
            assertEquals("/FN2SSS/FrontControllerSS", request.url.encodedPath)
            assertEquals("JSESSIONID=abc; _shibsession_x=def", request.headers[HttpHeaders.Cookie])
            assertEquals(agent, request.headers[HttpHeaders.UserAgent])
            assertEquals(HttpMethod.Post, request.method)
            val form = parseQueryString(((request.body as OutgoingContent.ByteArrayContent).bytes()).decodeToString())
            assertEquals("FN2AJAX", form["reqMode"])
            sent += form["Event"]!!
            val body = when (form["Event"]) {
                "termineSelektiert" -> answer("#workColumn" to programmes)
                "studfachSelektiert" -> { assertEquals("MaDSc", form["studfach"]); answer("#containerWorkTerminListe" to offered) }
                "studentendatenSelektiert" -> answer("#workColumn" to studentDataPage)
                "anzeigenFuerStudfaecherSelektiert" -> { assertEquals(listOf("MaDSc"), form.getAll("studentfaecher")); studentData }
                else -> error("unexpected ${form["Event"]}")
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "text/xml"))
        }) { followRedirects = false }
        val overview = FlexNowStudisProvider({ http }, session(), clock = { 42L }).overview()
        assertEquals(listOf("termineSelektiert", "studfachSelektiert", "studentendatenSelektiert", "anzeigenFuerStudfaecherSelektiert"), sent)
        assertTrue(sent.all { it in FlexNowStudisProvider.READ_EVENTS })
        assertEquals(listOf("Master Data Science"), overview.programmes)
        assertEquals(2, overview.offered.size)
        assertEquals(emptyList(), overview.registered)
        assertEquals(emptyList(), overview.passed)
        assertEquals(42L, overview.fetchedAt)
    }

    @Test fun endedSessionsAreAuthenticationFailures() = runTest {
        val cases = listOf(
            respondFor(HttpStatusCode.Found, "", headersOf(HttpHeaders.Location, "/FN2AUTH/login.jsp")),
            respondFor(HttpStatusCode.OK, "<form method='post'><input name='SAMLRequest' value='x'></form>", headersOf(HttpHeaders.ContentType, "text/html")),
            respondFor(HttpStatusCode.OK, "<?xml version=\"1.0\"?><XMLMsgClient><RedirectParam>/FN2AUTH/login.jsp</RedirectParam></XMLMsgClient>",
                headersOf(HttpHeaders.ContentType, "text/xml")),
        )
        for (respond in cases) {
            val http = HttpClient(MockEngine { respond(this) }) { followRedirects = false }
            val failure = assertFailsWith<CampusException> { FlexNowStudisProvider({ http }, session("JSESSIONID=old")).overview() }
            assertEquals(FailureKind.AUTHENTICATION, failure.kind)
        }
        val noMenu = HttpClient(MockEngine { error("no request without a menu") })
        assertEquals(FailureKind.INVALID_RESPONSE, assertFailsWith<CampusException> {
            FlexNowStudisProvider({ noMenu }, StudisSession("c1", "JSESSIONID=x", agent, emptyList())).overview() }.kind)
    }

    @Test fun rotatedCookiesAreKept() = runTest {
        var reported = ""
        val http = HttpClient(MockEngine {
            respond(answer("#workColumn" to "<p>nothing</p>"), headers = headersOf(
                HttpHeaders.ContentType to listOf("text/xml"), HttpHeaders.SetCookie to listOf("JSESSIONID=new; Path=/FN2SSS; Secure; HttpOnly")))
        }) { followRedirects = false }
        val provider = FlexNowStudisProvider({ http }, session("JSESSIONID=old; _shibsession_x=keep"), onCookieChanged = { reported = it })
        runCatching { provider.overview() }
        assertEquals("JSESSIONID=new; _shibsession_x=keep", provider.sessionCookie())
        assertEquals(provider.sessionCookie(), reported)
    }

    @Test fun digiCampusCourseNumbersSuggestTheirExams() {
        fun exam(code: String?) = StudisOfferedExam("Master Data Science", "m", "t", code = code)
        val offered = listOf(exam("INF-3031"), exam("INF-0476"), exam("INF-0293"), exam(null), exam("MTH-4270"))
        val courses = listOf(Course("a", "Algorithms & Data Engineering", number = "INF-3031"),
            Course("b", "Übung: Mathematical Methods in Data Science A", number = "mth-4270 "),
            Course("c", "Mathematical Methods in Data Science A", number = "MTH-4270"),
            Course("d", "Deutsch als Fremdsprache A2", number = ""),
            Course("e", "Seminar", number = "2026-SEM"))
        val suggestions = suggestExams(offered, courses)
        assertEquals(listOf("INF-3031", "MTH-4270"), suggestions.map { it.exam.code })
        assertEquals(listOf("b", "c"), suggestions[1].courses.map { it.id })
    }

    @Test fun theBrowsersClientHintsTravelWithTheSession() = runTest {
        val hints = FlexNowStudisProvider.clientHints("""{"sec-ch-ua":"\"Not?A_Brand\";v=\"24\", \"Chromium\";v=\"152\"",
            "sec-ch-ua-mobile":"?0","sec-ch-ua-platform":"\"Linux\"","cookie":"stolen=1","sec-ch-ua-model":"x\ny"}""")
        assertEquals(setOf("sec-ch-ua", "sec-ch-ua-mobile", "sec-ch-ua-platform"), hints.keys)
        assertEquals(emptyMap(), FlexNowStudisProvider.clientHints("{}"))
        assertEquals(emptyMap(), FlexNowStudisProvider.clientHints("not json"))
        assertEquals(emptyMap(), FlexNowStudisProvider.clientHints("""{"sec-ch-ua":"bad\nvalue"}"""))
        val http = HttpClient(MockEngine { request ->
            assertEquals("\"Not?A_Brand\";v=\"24\", \"Chromium\";v=\"152\"", request.headers["sec-ch-ua"])
            assertEquals("\"Linux\"", request.headers["sec-ch-ua-platform"])
            assertNull(request.headers["cookie"]?.takeIf { "stolen" in it })
            respond(answer("#workColumn" to "<p>nothing</p>"), headers = headersOf(HttpHeaders.ContentType, "text/xml"))
        }) { followRedirects = false }
        runCatching { FlexNowStudisProvider({ http }, session().copy(clientHints = hints)).overview() }
    }

    @Test fun flexNowSavedSignInsOnlyFillFlexNowsOwnForm() {
        assertEquals(STUDIS_ORIGIN, SignInKind.FLEXNOW.origin("https://studiswebstud.zv.uni-augsburg.de/FN2AUTH/login.jsp"))
        for (page in listOf("https://studiswebstud.zv.uni-augsburg.de/FN2SSS/FrontControllerSS",
            "http://studiswebstud.zv.uni-augsburg.de/FN2AUTH/login.jsp", "https://studiswebstud.zv.uni-augsburg.de:8443/FN2AUTH/login.jsp",
            "https://evil.example/FN2AUTH/login.jsp", "https://login.microsoftonline.com/FN2AUTH/login.jsp"))
            assertNull(SignInKind.FLEXNOW.origin(page), page)
        assertNull(SignInKind.STUDY.origin("https://studiswebstud.zv.uni-augsburg.de/FN2AUTH/login.jsp"))
        // Entries are stored under the bare origin; saving checks it the same way.
        assertEquals(STUDIS_ORIGIN, SignInKind.FLEXNOW.origin(SignInKind.FLEXNOW.defaultSite))
        val store = SavedSignInStore({ null }, { _, _ -> }, { })
        kotlinx.coroutines.test.runTest {
            assertEquals(SignInKind.FLEXNOW, store.save(SignInKind.FLEXNOW, STUDIS_ORIGIN, "abcd1234", "secret", null).kind)
        }
        val script = flexNowSignInScript(STUDIS_ORIGIN, "t", "user", "pa\"</script>", "Rejected")
        assertTrue("/FN2AUTH/FN2AuthServlet" in script && "form#loginForm" in script)
        assertTrue("let password = \"pa\\\"\\u003c/script>\";" in script, "the password is a JSON string literal")
    }

    private val registrationPage = """<div id="containerWorkPrffachListe"><ul id="listePrffach"><li class="titel_studfach"><span class="studfach_blau">Studiengang: Master Data Science</span><ul>
        <li class="titel_studabver"><ul class="fachgruppe">
          <li class="closed expandable"><span id="Belegung">B: Advanced Data Science Methods (36 LP)</span><ul>
            <li id="d4e298"><a class="studiumAnchor" href="javascript:void(0)" onClick="deselectAllPrffachSelectsBut(this);loadSimple('FrontControllerSS','Window=Prf&amp;Event=prffachSelektiertFuerTeilprf&amp;sc1=201&amp;sc2=BB01&amp;wahlpflicht=1;2;MaDSc;21265;1;9004;1&amp;jumpid=d4e298',true, 1)">Advanced Deep Learning (8 LP) INF-0293 - Version 1 - Modul: INF-0293</a></li>
            <li id="d4e340"><a class="studiumAnchor" href="javascript:void(0)" onClick="deselectAllPrffachSelectsBut(this);loadSimple('FrontControllerSS','Window=Prf&amp;Event=prffachSelektiertFuerTeilprf&amp;sc1=201&amp;sc2=BB01&amp;wahlpflicht=1;2;MaDSc;21267;1;9004;1&amp;jumpid=d4e340',true, 1)">Advanced Machine Learning and Computer Vision (5LP) INF-0367 - Version 1 - Modul: INF-0367</a></li>
          </ul></li></ul></li></ul></li></ul></div>
        <div id="containerWorkWarenkorbPrf"><form id="tanFormPrf">
          <input type="hidden" name="Window" value="Prf" /><input type="hidden" name="Event" value="warenkorbAbschickenSelektiert" />
          <input type="hidden" name="sc1" value="202"/><input type="hidden" name="sc2" value="BB02"/></form></div>"""

    /** As STUDIS sends it: the contents of #containerListeTeilprf, which is the fragment's target. */
    private val examOffers = """<script type="text/javascript">function postFunction(){}</script>
        <input type="hidden" name="studiumWahlpflicht" id="studiumWahlpflicht" value="wahlpflicht">
        <input type="hidden" name="wahlpflicht" id="wahlpflicht" value="1;2;MaDSc;21265;1;9004;1">
        <ul id="listeTeilprfsPrfangs"><p class="prffachKontext"><span> B: Advanced Data Science Methods (36 LP)</span> - Advanced Deep Learning (8 LP) INF-0293 - Version 1 - INF-0293</p>
        <li><div class="PrfContainer"><p class="teilprfBezeichner">Advanced Deep Learning (8LP) INF-0293</p><div class="prfangs"><ul><li>
          <div class="prfangBlock first selected"><form name="prfangForm" class="prfangForm">
            <input type="hidden" name="sc1" value="203"><input type="hidden" name="sc2" value="BB03">
            <input type="hidden" name="Fachgruppe" value="2"><input type="hidden" name="Teilprf" value="1"><input type="hidden" name="Studfach" value="MaDSc"><input type="hidden" name="Prffach" value="21265"><input type="hidden" name="Prffachver" value="1"><input type="hidden" name="Studab" value="9004"><input type="hidden" name="Studabver" value="1"><input type="hidden" name="Semesternr" value="84"><input type="hidden" name="Terminnr" value="1"><input type="hidden" name="Prfang" value="142872"><input type="hidden" name="WahlPrio" value=""><input type="hidden" name="Po" value="1"></form>
            <div class="primaryData"><p id="PrfangTermin" class="PrfangTermin"><span>Prüfung:</span> WS26/27 - <span class="Termin"></span>: Regulärer Termin<a class="btn2 hidden"><span>Auswählen</span></a></p>
            <table class="selectTeilprfTeilNormal"><tbody><tr class="wahlTeilprfTeilPruefer">
              <td><input id="checkboxTeilprfteil1" type="checkbox" name="checked4Anmeldung" checked="" disabled="" style="visibility:hidden"></td>
              <td><span class="TeilprfTeils">Modulprüfung</span></td><td> - </td><td><span class="pruefer">Prüfer:: </span></td>
              <td id="prfwahl"><select class="pruefer prueferwahl" id="pruefer1" name="pruefer1"><option value="1;113" selected="">Muster, Prof. Dr. Erika</option></select></td>
            </tr></tbody></table></div></div></li></ul></div>
          <div class="secondaryDataDisplay"><div class="buttons"><a href="javascript:void(0)" class="btn btnteilprf" onclick="if(!checkInBasket(this,'Anmelden','x')) return; pushIntoWarenkorbPrf(this,'op_ANmelden','Anmelden','d4e298','','','','1');"><span>Anmeldung in den Prüfungskorb legen</span></a></div></div>
        </div></li></ul>"""


    @Test fun registrationSendsExactlyTheOfficialBasketOnce() = runTest {
        val writes = mutableListOf<Parameters>()
        var answer = "<?xml version=\"1.0\"?><XMLMsgClient><ScriptOnlyParam1 TargetElement=\"body\"><![CDATA[<script>" +
            "updateWarenkorbPrf('MaDSc','0000000','MaDSc','9004','1','2','21265','1','1','84','1','142872','-1','true','Anmeldung erfolgreich','','x','y','z','Weiter','1');" +
            "</script>]]></ScriptOnlyParam1></XMLMsgClient>"
        val http = HttpClient(MockEngine { request ->
            val form = parseQueryString(((request.body as OutgoingContent.ByteArrayContent).bytes()).decodeToString())
            val body = when (form["Event"]) {
                "pruefungenAnAbSelektiert" -> answer("#workColumn" to registrationPage)
                "prffachSelektiertFuerTeilprf" -> { assertEquals("1;2;MaDSc;21265;1;9004;1", form["wahlpflicht"]); answer("#containerWorkTeilprfs #containerListeTeilprf" to examOffers) }
                "warenkorbAbschickenSelektiert" -> { writes += form; answer }
                "termineSelektiert" -> answer("#workColumn" to programmes)
                "studfachSelektiert" -> answer("#containerWorkTerminListe" to offered)
                "studentendatenSelektiert" -> answer("#workColumn" to studentDataPage)
                "anzeigenFuerStudfaecherSelektiert" -> studentData
                else -> error("unexpected ${form["Event"]}")
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "text/xml"))
        }) { followRedirects = false }
        val provider = FlexNowStudisProvider({ http }, session())
        val options = provider.examOptions("INF-0293")
        assertTrue(writes.isEmpty(), "reading the offers sends nothing")
        val option = options.single()
        assertEquals("Advanced Deep Learning (8LP) INF-0293", option.title)
        assertEquals("Prüfung: WS26/27 - : Regulärer Termin", option.session)
        assertEquals(listOf("Muster, Prof. Dr. Erika"), option.examiners)
        assertTrue(option.registers)
        assertTrue(option.context.startsWith("B: Advanced Data Science Methods"))
        val result = provider.register(option)
        assertEquals(StudisRegistrationStatus.SUCCESS, result.status)
        assertEquals("Anmeldung erfolgreich", result.message)
        assertNotNull(result.overview)
        val sent = writes.single()
        assertEquals("""[{"op":"op_ANmelden","fachgruppe":"2","teilprf":"1","studfach":"MaDSc","prffach":"21265","prffachver":"1","studab":"9004","studabver":"1","po":"1","semesternr":"84","terminnr":"1","prfang":"142872","lv":"-1","fv":"NA","pruefer":["1;113"]}]""",
            sent["korbelemente"])
        assertEquals(listOf("Prf", "202", "BB02", "wahlpflicht", "undefined", "1;2;MaDSc;21265;1;9004;1"),
            listOf(sent["Window"], sent["sc1"], sent["sc2"], sent["studiumWahlpflicht"], sent["studium"], sent["wahlpflicht"]))

        answer = answer.replace("'true','Anmeldung erfolgreich'", "'false','Anmeldefrist abgelaufen'")
        assertEquals(StudisRegistrationStatus.DENIED, provider.register(option).status)
        answer = "<XMLMsgClient><WorkHTMLParam TargetElement=\"x\"><![CDATA[<p>?</p>]]></WorkHTMLParam></XMLMsgClient>"
        assertEquals(StudisRegistrationStatus.UNCERTAIN, provider.register(option).status)
        assertEquals(3, writes.size, "each registration is sent once, never repeated")
    }

    @Test fun anOfferThatNeedsAChoiceOrHasGoneIsNotSent() = runTest {
        val choice = examOffers.replace("""<option value="1;113" selected="">Muster, Prof. Dr. Erika</option>""",
            """<option value="1;113">Muster, Prof. Dr. Erika</option><option value="1;114">Beispiel, Dr. Max</option>""")
        assertTrue(io.github.binoverfl0w.zencampus.data.studis.StudisRegistrationParser.options(
            FlexNow.html(FlexNow.Fragment("WorkHTMLParam", "x", choice)), "INF-0293").isEmpty())
        var offers = examOffers
        var wrote = false
        val http = HttpClient(MockEngine { request ->
            val form = parseQueryString(((request.body as OutgoingContent.ByteArrayContent).bytes()).decodeToString())
            if (form["Event"] == "warenkorbAbschickenSelektiert") wrote = true
            respond(when (form["Event"]) {
                "pruefungenAnAbSelektiert" -> answer("#workColumn" to registrationPage)
                else -> answer("#containerWorkTeilprfs #containerListeTeilprf" to offers)
            }, headers = headersOf(HttpHeaders.ContentType, "text/xml"))
        }) { followRedirects = false }
        val provider = FlexNowStudisProvider({ http }, session())
        val option = provider.examOptions("INF-0293").single()
        offers = examOffers.replace("142872", "999999")
        assertEquals(StudisRegistrationStatus.DENIED, provider.register(option).status)
        assertFalse(wrote, "nothing is sent when the offer changed")
    }

    @Test fun registeredExamsKeepTheirModuleGroupAttemptAndStatus() {
        // The real shape, after a registration through the app (December 2026).
        val html = """<div id="prfContainer"><ul id="listePrffachAbgelegtAktuell">
          <li><span class="studfach_blau">Studiengang: Master Data Science (Fachsemester: 1, Prüfungssemester: 1)</span>
            <div>Prüfungsordnung: <span class="studfach">PO (ab WiSe 2025/26)</span></div>
            <div>Status: <span class="studfach">immatrikuliert</span> - Abschluss: <span class="studfach">Kein Abschluss erworben</span></div>
            <ul><li><span class="studabver">Master</span> (ab WiSe 25/26, zugelassen)<br><ul>
              <li>A: Core Data Science Methods (32 LP Pflicht): <span class="prffach">Mathematical Methods in Data Science A (8 LP) MTH-4270</span><ul>
                <li><img src="/FN2HtmlLib/art/icon_unbekannt.gif"><span class="teilprf">Advanced Mathematical Methods of Data Science A</span><div style="margin-left:25px"></div>
                  <div style="margin-left:25px">Versuch 1, WS26/27</div><div style="margin-left:25px"><b>angemeldet </b></div></li>
              </ul></li></ul></li></ul></li></ul></div>"""
        val record = StudisParser.examRecords(FlexNow.html(FlexNow.Fragment("WorkHTMLParam", "x", html)), "listePrffachAbgelegtAktuell")!!.single()
        assertEquals("Master Data Science", record.programme)
        assertEquals("Advanced Mathematical Methods of Data Science A", record.title)
        assertEquals("MTH-4270", record.code)
        assertEquals("Mathematical Methods in Data Science A (8 LP) MTH-4270", record.module)
        assertEquals("A: Core Data Science Methods (32 LP Pflicht)", record.group)
        assertEquals("Versuch 1", record.attempt)
        assertEquals("WS26/27", record.semester)
        assertEquals("angemeldet", record.status)
        assertEquals(8, record.credits)
        assertNull(record.grade)
    }

    @Test fun withdrawalSendsTheWithdrawOperationOnce() = runTest {
        // A registered exam offers withdrawal with the same basket call; custvalues.js sets op_ABmelden = "Abmelden".
        val withdrawOffers = examOffers.replace("class=\"btn btnteilprf\" onclick=\"if(!checkInBasket(this,'Anmelden','x')) return; pushIntoWarenkorbPrf(this,'op_ANmelden','Anmelden'",
            "class=\"btn btnteilprf btnabmelden\" onclick=\"if(!checkInBasket(this,'Abmelden','x')) return; pushIntoWarenkorbPrf(this,'Abmelden','Abmelden'")
            .replace("Anmeldung in den Prüfungskorb legen", "Abmeldung in den Prüfungskorb legen")
            .replace("prfangBlock first selected", "prfangBlock angemeldet first")
        assertTrue(withdrawOffers.contains("pushIntoWarenkorbPrf(this,'Abmelden'"))
        val writes = mutableListOf<Parameters>()
        val http = HttpClient(MockEngine { request ->
            val form = parseQueryString(((request.body as OutgoingContent.ByteArrayContent).bytes()).decodeToString())
            val body = when (form["Event"]) {
                "pruefungenAnAbSelektiert" -> answer("#workColumn" to registrationPage)
                "prffachSelektiertFuerTeilprf" -> answer("#containerWorkTeilprfs #containerListeTeilprf" to withdrawOffers)
                "warenkorbAbschickenSelektiert" -> { writes += form
                    "<XMLMsgClient><ScriptOnlyParam1 TargetElement=\"body\"><![CDATA[<script>updateWarenkorbPrf('MaDSc','0','MaDSc','9004','1','2','21265','1','1','84','1','142872','-1','true','Abmelden war erfolgreich','','x','y','z','Weiter','1');</script>]]></ScriptOnlyParam1></XMLMsgClient>" }
                else -> answer("#workColumn" to "<p>nothing</p>")
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "text/xml"))
        }) { followRedirects = false }
        val provider = FlexNowStudisProvider({ http }, session())
        val option = provider.examOptions("INF-0293").single()
        assertTrue(option.withdraws)
        assertFalse(option.registers)
        val result = provider.register(option)
        assertEquals(StudisRegistrationStatus.SUCCESS, result.status)
        assertEquals("Abmelden war erfolgreich", result.message)
        assertTrue(writes.single()["korbelemente"]!!.startsWith("""[{"op":"Abmelden","""))
    }

    @Test fun aReadThatLostItsConnectionIsTriedOnceMoreButTheSubmitIsNot() = runTest {
        val sent = mutableListOf<String>()
        var dropNext = setOf("pruefungenAnAbSelektiert", "warenkorbAbschickenSelektiert")
        val http = HttpClient(MockEngine { request ->
            val form = parseQueryString(((request.body as OutgoingContent.ByteArrayContent).bytes()).decodeToString())
            val event = form["Event"]!!
            sent += event
            // STUDIS closed the idle connection: the first try of each of these breaks before any answer.
            if (event in dropNext) { dropNext = dropNext - event; throw kotlinx.io.IOException("unexpected end of stream") }
            val body = when (event) {
                "pruefungenAnAbSelektiert" -> answer("#workColumn" to registrationPage)
                "prffachSelektiertFuerTeilprf" -> answer("#containerWorkTeilprfs #containerListeTeilprf" to examOffers)
                else -> answer("#workColumn" to "<p>nothing</p>")
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "text/xml"))
        }) { followRedirects = false }
        val provider = FlexNowStudisProvider({ http }, session())
        val option = provider.examOptions("INF-0293").single()
        assertEquals(listOf("pruefungenAnAbSelektiert", "pruefungenAnAbSelektiert", "prffachSelektiertFuerTeilprf"), sent)
        sent.clear()
        val result = provider.register(option)
        assertEquals(StudisRegistrationStatus.UNCERTAIN, result.status)
        assertEquals(1, sent.count { it == "warenkorbAbschickenSelektiert" })
    }

    @Test fun unclearOffersAndAnswersFailClosed() {
        fun parse(html: String) = io.github.binoverfl0w.zencampus.data.studis.StudisRegistrationParser.options(
            FlexNow.html(FlexNow.Fragment("WorkHTMLParam", "x", html)), "INF-0293")
        assertEquals(1, parse(examOffers).size)
        // Two dates under one shared basket button: which one the page would send depends on a choice.
        val block = Regex("""<div class="prfangBlock[\s\S]*?</table></div></div>""").find(examOffers)!!.value
        assertEquals(emptyList(), parse(examOffers.replace(block, block + block.replace("142872", "142873"))))
        // An examiner shown for a part that is not ticked would not be sent.
        assertEquals(emptyList(), parse(examOffers.replace("checkboxTeilprfteil1", "checkboxTeilprfteil2")))
        val answer = "updateWarenkorbPrf('MaDSc','0','MaDSc','9004','1','2','21265','1','1','84','1','142872','-1','%s','Text','');"
        val parser = io.github.binoverfl0w.zencampus.data.studis.StudisRegistrationParser
        assertEquals(true, parser.outcome(answer.replace("%s", "true"), "142872")?.first)
        assertEquals(false, parser.outcome(answer.replace("%s", "false"), "142872")?.first)
        assertNull(parser.outcome(answer.replace("%s", "maybe"), "142872"), "an unknown answer is uncertain, not denied")
    }

    @Test fun aWriteIsNotUndoneByAnEarlierReadAndOutlivesTheScreen() = runTest {
        val before = StudisOverview(listOf("MaDSc"), emptyList(), emptyList(), emptyList(), 1, STUDIS_FORMAT)
        val after = before.copy(registered = listOf(StudisExamRecord("MaDSc", "Exam", "INF-0293", status = "angemeldet")), fetchedAt = 2)
        val readGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var sent = 0
        val fake = object : io.github.binoverfl0w.zencampus.data.studis.StudisProvider {
            override suspend fun overview(): StudisOverview { readGate.await(); return before }
            override suspend fun register(option: io.github.binoverfl0w.zencampus.data.studis.StudisExamOption) =
                io.github.binoverfl0w.zencampus.data.studis.StudisRegistrationResult(StudisRegistrationStatus.SUCCESS, "", after).also { sent++ }
        }
        val app = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() +
            kotlinx.coroutines.test.StandardTestDispatcher(testScheduler))
        val repository = io.github.binoverfl0w.zencampus.data.studis.StudisRepository(app, { error("no network") }, MemoryStore(),
            save = {}, clear = {}, provider = { _, _ -> fake })
        repository.attach("account", session())
        val option = io.github.binoverfl0w.zencampus.data.studis.StudisExamOption("INF-0293", "", "Exam", "", emptyList(), emptyList(),
            "op_ANmelden", emptyMap(), emptyList(), "-1", "", "", "undefined")
        repository.requestRefresh()
        testScheduler.runCurrent()
        // The dialog sends while the read is still running, then the screen goes away (a rotation).
        val screen = launch { repository.register(option) }
        testScheduler.runCurrent()
        screen.cancel()
        readGate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(1, sent)
        assertEquals(after, repository.state.value.overview, "the read from before the write does not replace its result")
        app.cancel()
    }

    private fun respondFor(status: HttpStatusCode, body: String, headers: Headers): MockRequestHandleScope.() -> HttpResponseData =
        { respond(body, status, headers) }
}
