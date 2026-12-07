package io.github.binoverfl0w.zencampus.data.studis

import io.github.binoverfl0w.zencampus.data.CampusStore
import io.github.binoverfl0w.zencampus.data.ZenLog
import io.github.binoverfl0w.zencampus.model.*
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

/**
 * What the Exams screen shows. [overview] is the last read, possibly from the cache; [sessionExpired] means STUDIS
 * needs a new sign-in before it can be read again.
 */
data class StudisState(
    val connected: Boolean = false,
    val overview: StudisOverview? = null,
    val refreshing: Boolean = false,
    val error: FailureKind? = null,
    val sessionExpired: Boolean = false,
)

/**
 * The STUDIS connection of the signed-in DigiCampus account (the same person signs in to both). The session is
 * kept through [save] and [clear], which the platform backs with its secure storage; the overview is cached in the
 * account's own cache, so it is shown offline and removed with the account.
 */
class StudisRepository(
    /** Where reads run: the app's scope, so leaving the screen does not cancel one half-way. */
    private val scope: kotlinx.coroutines.CoroutineScope,
    private val client: () -> HttpClient,
    private val store: CampusStore,
    private val save: suspend (StudisSession) -> Unit,
    private val clear: suspend () -> Unit,
    private val clock: () -> Long = ::nowMillis,
    private val provider: (StudisSession, suspend (String) -> Unit) -> StudisProvider = { session, rotated ->
        FlexNowStudisProvider(client, session, rotated, clock)
    },
) {
    private val lock = Mutex()
    /**
     * One STUDIS call at a time: the session is one server-side page state, and a read that started before a write
     * must not replace the overview the write read afterwards.
     */
    private val calls = Mutex()
    private var session: StudisSession? = null
    private var account: String? = null
    private val _state = MutableStateFlow(StudisState())
    val state = _state.asStateFlow()
    val authBusy = MutableStateFlow(false)
    val authError = MutableStateFlow<FailureKind?>(null)

    /** The account [scope] now signed in (null when signed out), with the session remembered for it. */
    suspend fun attach(scope: String?, remembered: StudisSession?) = lock.withLock {
        if (scope == account && (remembered == null || remembered == session)) return@withLock
        account = scope
        session = remembered?.takeIf { scope != null }
        val cached = scope?.let { readCache(it) }
        _state.value = StudisState(connected = session != null, overview = cached)
    }

    /**
     * Verifies a STUDIS sign-in from the in-app browser: the session cookies of the STUDIS host, the browser's own
     * User-Agent (STUDIS ties the session to it) and the HTML of the start page the sign-in ended on. Only read
     * events are sent. [explicit] reports a page that is not yet signed in as an error.
     */
    suspend fun connect(cookie: String, userAgent: String, startPage: String, explicit: Boolean,
        clientHints: Map<String, String> = emptyMap()): Boolean {
        val menu = FlexNowStudisProvider.menu(startPage)
        if (cookie.isBlank() || userAgent.isBlank() || menu.isEmpty()) {
            if (explicit) authError.value = FailureKind.AUTHENTICATION
            return false
        }
        authBusy.value = true; authError.value = null
        try {
            val scope = lock.withLock { account } ?: throw CampusException(FailureKind.AUTHENTICATION)
            var candidate = StudisSession(randomId(), cookie, userAgent, menu, clientHints)
            val overview = provider(candidate) { rotated -> candidate = candidate.copy(cookie = rotated) }.overview()
            lock.withLock {
                if (account != scope) return false
                save(candidate)
                session = candidate
                writeCache(scope, overview)
                _state.value = StudisState(connected = true, overview = overview)
            }
            return true
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            val kind = (e as? CampusException)?.kind ?: FailureKind.OFFLINE
            if (explicit || kind != FailureKind.AUTHENTICATION) { ZenLog.warn("studis", "connection failed", e); authError.value = kind }
            return false
        } finally { authBusy.value = false }
    }

    private var reading: kotlinx.coroutines.Job? = null

    /** Starts a read unless one is running; the screen's own lifetime does not limit it. */
    fun requestRefresh() {
        if (reading?.isActive == true) return
        reading = scope.launch { refresh() }
    }

    /** Reads STUDIS again. Returns false when it could not; the state then says why and keeps the last overview. */
    suspend fun refresh(): Boolean {
        val id = lock.withLock { session?.connectionId.takeIf { account != null } } ?: return false
        _state.value = _state.value.copy(refreshing = true, error = null)
        val result = try {
            Result.success(withSession { provider, publish -> publish(provider.overview()) })
        } catch (e: CancellationException) {
            _state.value = _state.value.copy(refreshing = false); throw e
        } catch (e: Exception) { Result.failure(e) }
        result.onFailure { e ->
            val kind = (e as? CampusException)?.kind ?: FailureKind.OFFLINE
            lock.withLock {
                // A failure of a session that was replaced meanwhile says nothing about the new one.
                if (session?.connectionId == id) _state.value = _state.value.copy(refreshing = false, error = kind,
                    sessionExpired = _state.value.sessionExpired || kind == FailureKind.AUTHENTICATION)
            }
        }
        return result.isSuccess
    }

    /** The exam offers of module [code] in STUDIS' registration. Only reads. Throws when STUDIS cannot be read. */
    suspend fun examOptions(code: String): List<StudisExamOption> = withSession { provider, _ -> provider.examOptions(code) }

    /**
     * Registers for (or withdraws from) [option]: one request, sent once, after the student confirmed exactly this. The
     * overview read afterwards replaces the cached one, so the registration shows at once. It runs in the app's scope:
     * once confirmed, leaving the screen (or an Android rotation) does not cut it off half-way.
     */
    suspend fun register(option: StudisExamOption): StudisRegistrationResult = scope.async {
        withSession { provider, publish -> provider.register(option).also { result -> result.overview?.let { publish(it) } } }
    }.await()

    /**
     * Runs [action] with the current session, one STUDIS call at a time, and keeps a cookie STUDIS rotated meanwhile.
     * [action] gets the provider and a function that shows and caches an overview while this session is still the one.
     */
    private suspend fun <T> withSession(action: suspend (StudisProvider, suspend (StudisOverview) -> Unit) -> T): T = calls.withLock {
        val (current, owner) = lock.withLock {
            (session ?: throw CampusException(FailureKind.AUTHENTICATION)) to (account ?: throw CampusException(FailureKind.AUTHENTICATION))
        }
        val publish: suspend (StudisOverview) -> Unit = { overview -> lock.withLock {
            if (account == owner && session?.connectionId == current.connectionId) {
                writeCache(owner, overview); _state.value = StudisState(connected = true, overview = overview)
            }
        } }
        var rotated: String? = null
        try {
            action(provider(current) { rotated = it }, publish)
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            val kind = (e as? CampusException)?.kind ?: FailureKind.OFFLINE
            if (kind == FailureKind.AUTHENTICATION) lock.withLock {
                if (session?.connectionId == current.connectionId) _state.value = _state.value.copy(sessionExpired = true)
            } else ZenLog.warn("studis", "STUDIS call failed: $kind", e)
            throw e
        } finally {
            // Saved even when the call was cancelled: the old cookie may no longer be valid.
            rotated?.takeIf { it != current.cookie }?.let { cookie -> withContext(NonCancellable) {
                lock.withLock {
                    if (session?.connectionId == current.connectionId) { val next = current.copy(cookie = cookie); session = next; runCatching { save(next) } }
                }
            } }
        }
    }

    /** Forgets the STUDIS session and the cached overview. */
    suspend fun disconnect() = lock.withLock {
        runCatching { clear() }.onFailure { ZenLog.warn("studis", "the STUDIS session could not be deleted", it) }
        session = null
        account?.let { store.remove(it, CACHE_KEY) }
        _state.value = StudisState()
        authError.value = null
    }

    /** [disconnect] in the app's scope, for a button: leaving the screen does not stop it half-way. */
    fun requestDisconnect() { scope.launch { disconnect() } }

    private suspend fun readCache(scope: String): StudisOverview? = runCatching {
        store.read(scope, CACHE_KEY)?.let { json.decodeFromString<StudisOverview>(it.payload) }
    }.getOrNull()

    private suspend fun writeCache(scope: String, overview: StudisOverview) {
        runCatching { store.put(scope, CACHE_KEY, json.encodeToString(StudisOverview.serializer(), overview), overview.fetchedAt) }
    }

    private fun randomId(): String = (1..4).joinToString("-") { kotlin.random.Random.nextLong().toULong().toString(16) }

    companion object {
        const val CACHE_KEY = "studis"
        private val json = Json { ignoreUnknownKeys = true }
    }
}
