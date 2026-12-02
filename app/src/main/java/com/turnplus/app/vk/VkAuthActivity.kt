package com.turnplus.app.vk

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Message
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import com.turnplus.app.ui.theme.TurnplusTheme
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Официальная авторизация через WebView VK:
 * 1) Сначала вход в сессию на m.vk.ru/login (обход ошибки VK ID «Unknown method passed [3]»
 *    при прямом заходе на oauth.vk.com без remixsid).
 * 2) После получения сессии — обмен на OAuth access_token через oauth.vk.com/authorize.
 * Приложение не запрашивает пароль в собственной форме.
 */
@OptIn(ExperimentalMaterial3Api::class)
class VkAuthActivity : ComponentActivity() {

    companion object {
        private const val TAG = "VkAuthFlow"
        const val EXTRA_ERROR = "vk_auth_error"

        fun createIntent(context: Context): Intent =
            Intent(context, VkAuthActivity::class.java)

        private val AUTH_HEADERS = mapOf(
            "Accept-Language" to "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7",
        )

        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private const val LOGIN_ERROR_WATCHER_JS = """
            (function() {
                if (window.__turnplus_login_err_watch) return;
                window.__turnplus_login_err_watch = true;
                function check() {
                    try {
                        var t = (document.body && document.body.innerText) || '';
                        if (t.toLowerCase().indexOf('unknown method') !== -1) {
                            window.TurnplusVkAuth.onLoginPageError('Unknown method passed');
                        }
                    } catch(e) {}
                }
                setInterval(check, 800);
                if (document.documentElement) {
                    new MutationObserver(check).observe(document.documentElement,
                        {childList:true, subtree:true, characterData:true});
                }
                check();
            })();
        """
    }

    private enum class AuthPhase { LOGIN, TOKEN }

    private val handledToken = AtomicBoolean(false)
    private var phase = AuthPhase.LOGIN
    private var loginAttempt = 0
    private var handledErrorForAttempt = -1
    private var pageLoadingState by mutableStateOf(true)
    private var finalizingState by mutableStateOf(false)
    private var webViewRef: WebView? = null

    private fun loginStartUrl(attempt: Int): String = when (attempt) {
        0 -> "https://m.vk.ru/login"
        1 -> "https://m.vk.ru/"
        else -> "https://vk.ru/login"
    }

    private fun applyWebSettings(webView: WebView, attempt: Int) {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_DEFAULT
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = if (attempt >= 2) {
                DESKTOP_USER_AGENT
            } else {
                WebSettings.getDefaultUserAgent(this@VkAuthActivity)
            }
        }
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)
    }

    private fun isOnVkLoginFlow(url: String?): Boolean {
        val low = url.orEmpty().lowercase()
        return ((low.contains("id.vk.com") || low.contains("id.vk.ru")) &&
            (low.contains("authorize") || low.contains("login") || low.contains("auth"))) ||
            low.contains("m.vk.ru/login") ||
            low.contains("m.vk.com/login") ||
            low.contains("vk.ru/login") ||
            low.contains("vk.com/login")
    }

    private fun retryLoginOnError(reason: String) {
        if (phase != AuthPhase.LOGIN || handledToken.get()) return
        if (handledErrorForAttempt == loginAttempt) return
        handledErrorForAttempt = loginAttempt

        if (loginAttempt >= 2) {
            setResult(
                Activity.RESULT_CANCELED,
                Intent().putExtra(EXTRA_ERROR, "Ошибка входа: $reason"),
            )
            finish()
            return
        }

        loginAttempt++
        VkOAuthClient.clearWebViewCookies()
        val wv = webViewRef ?: return
        applyWebSettings(wv, loginAttempt)
        wv.evaluateJavascript("window.__turnplus_login_err_watch=false;", null)
        wv.loadUrl(loginStartUrl(loginAttempt), AUTH_HEADERS)
    }

    private fun transitionToTokenPhaseIfLoggedIn(view: WebView?, url: String?) {
        if (phase != AuthPhase.LOGIN || handledToken.get()) return
        val hasSid = VkOAuthClient.hasVkSessionCookies()
        val inLoginFlow = isOnVkLoginFlow(url)
        Log.d(TAG, "checkLogin url=${url?.substringBefore('?')} hasSid=$hasSid inLoginFlow=$inLoginFlow")
        if (!hasSid || inLoginFlow) return

        phase = AuthPhase.TOKEN
        finalizingState = true
        runCatching { CookieManager.getInstance().flush() }

        lifecycleScope.launch {
            val silent = VkOAuthClient.tryRefreshTokenViaCookies(applicationContext)
            Log.d(TAG, "tryRefreshTokenViaCookies ok=${silent != null}")
            if (silent != null) {
                finishWithToken(silent.first, silent.second)
            } else {
                finalizingState = false
                view?.loadUrl(VkOAuthClient.buildAuthorizeUrl(), AUTH_HEADERS)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )

        val alreadyLoggedIn = VkOAuthClient.hasVkSessionCookies()
        phase = if (alreadyLoggedIn) AuthPhase.TOKEN else AuthPhase.LOGIN
        val initialUrl = if (alreadyLoggedIn) {
            VkOAuthClient.buildAuthorizeUrl()
        } else {
            loginStartUrl(0)
        }

        setContent {
            TurnplusTheme {
                val pageLoading = pageLoadingState
                val finalizing = finalizingState

                Scaffold(
                    topBar = {
                        TopAppBar(
                            title = {
                                Text(
                                    text = if (finalizing) "Подключаем аккаунт…" else "Вход через аккаунт",
                                    style = MaterialTheme.typography.titleMedium,
                                )
                            },
                            navigationIcon = {
                                IconButton(onClick = {
                                    setResult(Activity.RESULT_CANCELED)
                                    finish()
                                }) {
                                    Icon(Icons.Outlined.Close, contentDescription = "Закрыть")
                                }
                            },
                        )
                    },
                ) { padding ->
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(padding),
                    ) {
                        if (pageLoading || finalizing) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        Box(modifier = Modifier.fillMaxSize()) {
                            AndroidView(
                                modifier = Modifier.fillMaxSize(),
                                factory = { ctx ->
                                    WebView(ctx).apply {
                                        layoutParams = ViewGroup.LayoutParams(
                                            ViewGroup.LayoutParams.MATCH_PARENT,
                                            ViewGroup.LayoutParams.MATCH_PARENT,
                                        )
                                        applyWebSettings(this, loginAttempt)

                                        addJavascriptInterface(
                                            object {
                                                @JavascriptInterface
                                                fun onLoginPageError(message: String) {
                                                    runOnUiThread {
                                                        retryLoginOnError(message)
                                                    }
                                                }
                                            },
                                            "TurnplusVkAuth",
                                        )

                                        webChromeClient = object : WebChromeClient() {
                                            override fun onCreateWindow(
                                                view: WebView,
                                                isDialog: Boolean,
                                                isUserGesture: Boolean,
                                                resultMsg: Message,
                                            ): Boolean {
                                                val transport = resultMsg.obj as WebView.WebViewTransport
                                                transport.webView = view
                                                resultMsg.sendToTarget()
                                                return true
                                            }

                                            override fun onJsAlert(
                                                view: WebView?,
                                                url: String?,
                                                message: String?,
                                                result: JsResult?,
                                            ): Boolean {
                                                val msg = message.orEmpty()
                                                if (msg.contains("Unknown method", ignoreCase = true)) {
                                                    retryLoginOnError(msg)
                                                    result?.cancel()
                                                    return true
                                                }
                                                return false
                                            }

                                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                                if (newProgress >= 90) {
                                                    pageLoadingState = false
                                                }
                                            }
                                        }

                                        webViewClient = object : WebViewClient() {
                                            override fun shouldOverrideUrlLoading(
                                                view: WebView?,
                                                request: WebResourceRequest?,
                                            ): Boolean {
                                                val url = request?.url?.toString().orEmpty()
                                                if (url.startsWith("intent://") || url.startsWith("vk://")) {
                                                    return true
                                                }
                                                return handlePossibleRedirectUrl(url)
                                            }

                                            override fun onPageStarted(
                                                view: WebView?,
                                                url: String?,
                                                favicon: Bitmap?,
                                            ) {
                                                pageLoadingState = true
                                                if (!url.isNullOrBlank()) {
                                                    handlePossibleRedirectUrl(url)
                                                }
                                            }

                                            override fun doUpdateVisitedHistory(
                                                view: WebView?,
                                                url: String?,
                                                isReload: Boolean,
                                            ) {
                                                if (!url.isNullOrBlank()) {
                                                    if (handlePossibleRedirectUrl(url)) return
                                                    if (phase == AuthPhase.LOGIN) {
                                                        transitionToTokenPhaseIfLoggedIn(view, url)
                                                    }
                                                }
                                            }

                                            override fun onPageFinished(view: WebView?, url: String?) {
                                                pageLoadingState = false
                                                Log.d(TAG, "onPageFinished phase=$phase url=${url?.substringBefore('?')}")
                                                if (!url.isNullOrBlank() && handlePossibleRedirectUrl(url)) {
                                                    return
                                                }
                                                if (phase == AuthPhase.LOGIN) {
                                                    view?.evaluateJavascript(LOGIN_ERROR_WATCHER_JS, null)
                                                    transitionToTokenPhaseIfLoggedIn(view, url)
                                                }
                                            }
                                        }
                                        webViewRef = this
                                        loadUrl(initialUrl, AUTH_HEADERS)
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    private fun handlePossibleRedirectUrl(url: String): Boolean {
        val tokenPair = VkOAuthClient.extractTokenData(url)
        if (tokenPair != null) {
            finishWithToken(tokenPair.first, tokenPair.second)
            return true
        }
        if ((url.startsWith(VkOAuthClient.REDIRECT_URI) || url.startsWith(VkOAuthClient.LEGACY_REDIRECT_URI)) &&
            url.contains("error=")
        ) {
            if (handledToken.compareAndSet(false, true)) {
                setResult(
                    Activity.RESULT_CANCELED,
                    Intent().putExtra(EXTRA_ERROR, "Авторизация отменена"),
                )
                finish()
            }
            return true
        }
        return false
    }

    private fun finishWithToken(token: String, userId: String) {
        if (!handledToken.compareAndSet(false, true)) return
        finalizingState = true
        lifecycleScope.launch {
            val profile = VkOAuthClient.fetchUserProfile(token, userId)
            VkCallPoolStore(applicationContext).setAccountConnected(
                userId = profile.userId,
                displayName = profile.displayName,
                accessToken = token,
            )
            runCatching { CookieManager.getInstance().flush() }
            setResult(Activity.RESULT_OK)
            finish()
        }
    }

    override fun onDestroy() {
        webViewRef?.apply {
            stopLoading()
            destroy()
        }
        webViewRef = null
        super.onDestroy()
    }
}
