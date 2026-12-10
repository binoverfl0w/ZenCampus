package io.github.binoverfl0w.zencampus.android

import android.annotation.SuppressLint
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.view.WindowManager
import android.webkit.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import io.github.binoverfl0w.zencampus.data.SavedSignInPopup
import io.github.binoverfl0w.zencampus.data.SessionHandoff
import io.github.binoverfl0w.zencampus.data.SignInKind
import io.github.binoverfl0w.zencampus.data.isTrustedSignInUrl
import io.github.binoverfl0w.zencampus.data.studis.FlexNowStudisProvider
import io.github.binoverfl0w.zencampus.model.*
import io.github.binoverfl0w.zencampus.ui.*
import io.github.binoverfl0w.zencampus.ui.design.IconAction
import io.github.binoverfl0w.zencampus.ui.design.LocalWords
import io.github.binoverfl0w.zencampus.ui.design.Symbol
import io.github.binoverfl0w.zencampus.ui.design.ZenButton
import io.github.binoverfl0w.zencampus.ui.design.ZenTheme
import io.github.binoverfl0w.zencampus.ui.services.SavedSignInBar
import kotlin.coroutines.resume
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * The official STUDIS sign-in (university SSO, Microsoft, and sometimes FlexNow's own form) in a WebView. STUDIS ties
 * its session to this WebView's User-Agent and only hands over its start page at the end of the sign-in, so both are
 * passed on with the cookies; nothing else is read from the page.
 */
class StudisLoginActivity : ComponentActivity() {
    private var browser: WebView? = null
    private lateinit var handoff: SessionHandoff

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val container = (application as ZenApplication).container
        handoff = SessionHandoff(lifecycleScope,
            readCookie = { CookieManager.getInstance().getCookie(STUDIS_HOME).orEmpty() },
            verify = { cookie, explicit ->
                val view = browser
                if (view == null || view.url?.startsWith(STUDIS_HOME) != true) {
                    if (explicit) container.studis.authError.value = FailureKind.AUTHENTICATION
                    false
                } else container.connectStudis(cookie, view.settings.userAgentString, view.pageValue("document.documentElement.outerHTML"),
                    explicit, FlexNowStudisProvider.clientHints(view.pageValue(FlexNowStudisProvider.CLIENT_HINTS_SCRIPT)))
            },
            onAuthenticated = { CookieManager.getInstance().flush(); finish() })
        setContent {
            val settings by container.settings.collectAsState()
            val busy by container.studis.authBusy.collectAsState()
            val error by container.studis.authError.collectAsState()
            val words = Words(settings.language == AppLanguage.GERMAN ||
                (settings.language == AppLanguage.SYSTEM && LocalLocale.current.language.startsWith("de")))
            ConfigureSystemBars(window, settings.theme)
            var browserError by remember { mutableStateOf(false) }
            var pageProgress by remember { mutableIntStateOf(0) }
            var currentHost by remember { mutableStateOf("studiswebstud.zv.uni-augsburg.de") }
            var savedPopups by remember { mutableStateOf<List<SavedSignInPopup>>(emptyList()) }
            var completedPage by remember { mutableStateOf<String?>(null) }
            var currentUrl by remember { mutableStateOf("") }
            fun fillSavedSignIn() {
                val page = completedPage ?: return
                val view = browser ?: return
                if (view.url == page) savedPopups.forEach { popup -> popup.scriptForPage(page)?.let { view.evaluateJavascript(it, null) } }
            }
            LaunchedEffect(Unit) {
                container.ready.first { it }
                // STUDIS uses the university Microsoft sign-in, and sometimes FlexNow's own form after it.
                savedPopups = listOf(SignInKind.STUDY, SignInKind.FLEXNOW).mapNotNull { kind ->
                    container.signInSession.openSavedSignIn(lifecycleScope, kind, intent.getBooleanExtra("expired", false),
                        words.service("saved_rejected"), allowAutomaticFill = savedInstanceState == null)
                }
            }
            LaunchedEffect(savedPopups) { fillSavedSignIn() }
            ZenTheme(settings.theme) {
                Scaffold(containerColor = MaterialTheme.colorScheme.background, topBar = {
                    Column(Modifier.statusBarsPadding()) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            IconAction(Symbol.BACK, words.text("back"), { finish() })
                            Text("STUDIS", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                            ZenButton(if (words.german) "Weiter" else "Continue", { handoff.request(userRequested = true) },
                                Modifier.padding(end = 8.dp), enabled = !busy)
                        }
                        Text(currentHost, Modifier.padding(horizontal = 22.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        // The bar for the form on this page: FlexNow's own form or, everywhere else, Microsoft's.
                        (savedPopups.firstOrNull { it.kind.origin(currentUrl) != null } ?: savedPopups.firstOrNull())?.let { popup ->
                            CompositionLocalProvider(LocalWords provides words) {
                                SavedSignInBar(popup, completedPage, ::fillSavedSignIn, Modifier.padding(horizontal = 22.dp))
                            }
                        }
                        if (busy || pageProgress < 100) {
                            if (settings.reduceMotion) Text(words.text("refreshing"), Modifier.padding(horizontal = 22.dp))
                            else if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                            else LinearProgressIndicator(progress = { pageProgress / 100f }, modifier = Modifier.fillMaxWidth())
                        }
                        if (error != null || browserError) Text(
                            if (browserError) words.failure(FailureKind.OFFLINE)
                            else if (error == FailureKind.AUTHENTICATION) {
                                if (words.german) "Melde dich zuerst bei STUDIS an und tippe dann auf Weiter."
                                else "Finish signing in to STUDIS, then tap Continue."
                            } else words.failure(error!!),
                            Modifier.padding(horizontal = 22.dp, vertical = 10.dp),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                    }
                }) { padding ->
                    AndroidView(factory = { context ->
                        @SuppressLint("SetJavaScriptEnabled")
                        val webView = WebView(context).apply {
                            layoutParams = android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
                            this.settings.javaScriptEnabled = true
                            this.settings.domStorageEnabled = true
                            this.settings.allowFileAccess = false
                            this.settings.allowContentAccess = false
                            this.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            this.settings.setGeolocationEnabled(false)
                            this.settings.setSupportMultipleWindows(false)
                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView, newProgress: Int) { pageProgress = newProgress }
                            }
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                    if (isTrustedSignInUrl(request.url.toString())) return false
                                    if (request.isForMainFrame) container.openUrl(request.url.toString())
                                    return true
                                }
                                override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                                    completedPage = null
                                    browserError = false
                                    currentUrl = url
                                    currentHost = Uri.parse(url).host.orEmpty()
                                }
                                override fun onPageFinished(view: WebView, url: String) {
                                    if (!browserError && url == view.url) {
                                        completedPage = url
                                        fillSavedSignIn()
                                    }
                                    if (url.startsWith(STUDIS_HOME)) handoff.request()
                                }
                                override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                                    handler.cancel(); browserError = true
                                }
                                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                                    if (request.isForMainFrame) browserError = true
                                }
                            }
                        }
                        browser = webView
                        webView.loadUrl("$STUDIS_ORIGIN/FN2SSS/")
                        webView
                    }, modifier = Modifier.fillMaxSize().padding(padding))
                }
            }
            BackHandler { if (browser?.canGoBack() == true) browser?.goBack() else finish() }
        }
    }

    override fun onResume() { super.onResume(); if (::handoff.isInitialized) handoff.request() }
    override fun onDestroy() { browser?.stopLoading(); browser?.destroy(); browser = null; super.onDestroy() }
}

/** A JavaScript expression's string value in the page, read on the main thread; empty when there is none. */
private suspend fun WebView.pageValue(expression: String): String = suspendCancellableCoroutine { continuation ->
    evaluateJavascript(expression) { result ->
        val html = runCatching { Json.parseToJsonElement(result ?: "null").jsonPrimitive.contentOrNull }.getOrNull()
        if (continuation.isActive) continuation.resume(html.orEmpty())
    }
}
