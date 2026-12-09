package app.novavpn.ui.firefox

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import app.novavpn.core.firefox.Fx
import app.novavpn.core.firefox.FxSignIn
import app.novavpn.core.firefox.fxSignInErrorText
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassCircleButton
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.LocalGlassLook
import com.example.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import kotlin.coroutines.resume

private const val FX_UA = "Mozilla/5.0 (Android 14; Mobile; rv:145.0) Gecko/145.0 Firefox/145.0"

private fun fxLoginUrl(email: String): String {
    val b = Uri.Builder().scheme("https").authority("accounts.firefox.com").path("/")
        .appendQueryParameter("context", "fx_desktop_v3")
        .appendQueryParameter("service", "sync")
        .appendQueryParameter("action", "email")
    if (email.isNotEmpty()) b.appendQueryParameter("email", email)
    return b.build().toString()
}

private const val FX_HOOK_JS = """
(function () {
  if (window.__novaFxHooked) return;
  window.__novaFxHooked = true;
  var send = function (o) { try { NovaFx.postMessage(JSON.stringify(o)); } catch (e) {} };
  var onChannel = function (e) {
    var d = e.detail;
    if (typeof d === 'string') { try { d = JSON.parse(d); } catch (x) { return; } }
    if (d && d.message) send({ kind: 'webchannel', detail: d });
  };
  window.addEventListener('WebChannelMessageToChrome', onChannel);
  document.addEventListener('WebChannelMessageToChrome', onChannel);
  window.__novaReply = function (id, messageId, command, data) {
    var detail = { id: id, message: { messageId: messageId, command: command, data: data } };
    window.dispatchEvent(new CustomEvent('WebChannelMessageToContent', { detail: detail }));
    document.dispatchEvent(new CustomEvent('WebChannelMessageToContent', { detail: detail }));
  };
})();
"""

private fun fxTrustedHost(url: String?): Boolean {
    val host = try { Uri.parse(url ?: "").host?.lowercase() } catch (_: Exception) { null } ?: return false
    return host == "accounts.firefox.com" || host.endsWith(".accounts.firefox.com")
}

private val FX_TOKEN = Regex("^[0-9a-f]{64}$")

private class FxaBridge(private val onMessage: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun postMessage(json: String) {
        main.post { onMessage(json) }
    }
}

private suspend fun setViewProxy(ctx: Context, address: String?): Boolean {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return false
    return suspendCancellableCoroutine { cont ->
        val exec = ContextCompat.getMainExecutor(ctx)
        val done = Runnable { if (cont.isActive) cont.resume(true) }
        try {
            if (address.isNullOrEmpty()) {
                ProxyController.getInstance().clearProxyOverride(exec, done)
            } else {
                ProxyController.getInstance().setProxyOverride(
                    ProxyConfig.Builder().addProxyRule(address).build(),
                    exec,
                    done
                )
            }
        } catch (_: Exception) {
            if (cont.isActive) cont.resume(false)
        }
    }
}

private fun jsValue(v: Any?): String = when (v) {
    is String -> JSONObject.quote(v)
    is Number, is Boolean -> v.toString()
    else -> "null"
}

private class FxBrowserState {
    @Volatile var web: WebView? = null
    @Volatile var pageUrl: String? = null
    @Volatile var typedEmail: String = ""
    @Volatile var followId: String? = null
    @Volatile var followFinished: Boolean = false
    @Volatile var proxyOpened: Boolean = false
    @Volatile var proxySet: Boolean = false
    @Volatile var disposed: Boolean = false
    var onSession: (String, String) -> Unit = { _, _ -> }
    private var lastToken: String = ""

    fun acceptToken(t: String): Boolean {
        if (t == lastToken) return false
        lastToken = t
        return true
    }
}

private fun handleChannel(state: FxBrowserState, raw: String) {
    if (state.disposed || !fxTrustedHost(state.pageUrl)) return
    val m = try { JSONObject(raw) } catch (_: Exception) { return }
    if (m.optString("kind") != "webchannel") return
    val detail = m.optJSONObject("detail") ?: return
    val id = detail.optString("id")
    val message = detail.optJSONObject("message") ?: return
    if (id.isEmpty()) return
    val command = message.optString("command")
    val messageId = message.opt("messageId")

    fun reply(data: JSONObject) {
        val js = "window.__novaReply(${JSONObject.quote(id)}, ${jsValue(messageId)}, ${JSONObject.quote(command)}, $data)"
        state.web?.evaluateJavascript(js, null)
    }

    when (command) {
        "fxaccounts:fxa_status" -> reply(JSONObject().put("capabilities", JSONObject()).put("signedInUser", JSONObject.NULL))
        "fxaccounts:can_link_account" -> reply(JSONObject().put("ok", true))
        "fxaccounts:login", "fxaccounts:oauth_login" -> {
            val data = message.optJSONObject("data") ?: return
            val token = data.optString("sessionToken").ifEmpty { data.optString("token") }
            if (!FX_TOKEN.matches(token)) return
            if (!state.acceptToken(token)) return
            state.onSession(data.optString("email"), token)
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun FxBrowserPage(
    email: String,
    back: () -> Unit,
    onDone: () -> Unit
) {
    val ctx = LocalContext.current
    val look = LocalGlassLook.current
    val scope = rememberCoroutineScope()

    var ready by remember { mutableStateOf(false) }
    var noProxy by remember { mutableStateOf(false) }
    var pageLoading by remember { mutableStateOf(true) }
    var pageError by remember { mutableStateOf(false) }
    var following by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<FxSignIn?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var followKey by remember { mutableStateOf<String?>(null) }

    val state = remember { FxBrowserState() }
    state.typedEmail = email

    BackHandler(enabled = true) { back() }

    LaunchedEffect(Unit) {
        val addr = Fx.withApi(ctx) { it.openSignInProxy() }
        if (addr != null) {
            state.proxyOpened = true
            state.proxySet = setViewProxy(ctx, addr)
        }
        noProxy = !state.proxySet
        ready = true
    }

    LaunchedEffect(followKey) {
        val id = followKey ?: return@LaunchedEffect
        while (true) {
            delay(1000)
            val n = Fx.withApi(ctx) { it.signInGetWithDiag(id).first } ?: continue
            if (id != state.followId) return@LaunchedEffect
            if (n.step == "done") {
                state.followFinished = true
                onDone()
                return@LaunchedEffect
            }
            if (n.step == "failed" || n.step == "cancelled") {
                state.followFinished = true
                following = false
                error = n
                return@LaunchedEffect
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            state.disposed = true
            val id = state.followId
            val finished = state.followFinished
            val proxyOpened = state.proxyOpened
            val proxySet = state.proxySet
            val app = ctx.applicationContext
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                if (id != null && !finished) Fx.peek()?.signInCancel(id)
                if (proxyOpened) Fx.peek()?.closeSignInProxy()
            }
            if (proxySet) {
                CoroutineScope(SupervisorJob() + Dispatchers.Main).launch { setViewProxy(app, null) }
            }
            try {
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
                WebStorage.getInstance().deleteAllData()
            } catch (_: Exception) {}
        }
    }

    fun gotSession(sessionEmail: String, token: String) {
        val address = sessionEmail.ifBlank { state.typedEmail }
        if (address.isBlank()) {
            error = FxSignIn("", "failed", "", ctx.getString(R.string.fx_e_failed), "", "")
            return
        }
        state.followId?.let { old ->
            if (!state.followFinished) {
                scope.launch { Fx.withApi(ctx) { it.signInCancel(old) } }
            }
        }
        state.followFinished = false
        error = null
        scope.launch {
            val r = Fx.withApi(ctx) { it.signInBrowser(address, token) }
            if (state.disposed) {
                if (r != null && r.id.isNotEmpty()) Fx.peek()?.signInCancel(r.id)
                return@launch
            }
            if (r == null || r.step == "failed" || r.id.isEmpty()) {
                error = r ?: FxSignIn("", "failed", "", ctx.getString(R.string.fx_core_failed), "", "")
                following = false
            } else {
                state.followId = r.id
                followKey = r.id
                following = true
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            GlassCircleButton(
                icon = GlassIcons.ChevronLeft,
                contentDescription = stringResource(R.string.common_cancel),
                onClick = back
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = stringResource(R.string.fx_browser_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = look.textPrimary
            )
        }

        when {
            error != null -> {
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = fxSignInErrorText(ctx, error!!),
                            color = look.danger,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            GlassCapsuleButton(
                                text = stringResource(R.string.fx_browser_retry),
                                icon = GlassIcons.Refresh,
                                onClick = {
                                    error = null
                                    following = false
                                    state.followId = null
                                    followKey = null
                                    pageError = false
                                    pageLoading = true
                                    reload++
                                }
                            )
                            GlassCapsuleButton(
                                text = stringResource(R.string.common_cancel),
                                icon = GlassIcons.Close,
                                onClick = back
                            )
                        }
                    }
                }
            }
            following -> {
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(
                            color = look.accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.height(20.dp).width(20.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = stringResource(R.string.fx_browser_following),
                            style = MaterialTheme.typography.bodyMedium,
                            color = look.textPrimary
                        )
                    }
                }
            }
            pageError -> {
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.fx_e_network),
                        color = look.danger,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }
            pageLoading || !ready -> {
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(
                            color = look.accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.height(20.dp).width(20.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = stringResource(R.string.fx_loading),
                            style = MaterialTheme.typography.bodyMedium,
                            color = look.textMuted
                        )
                    }
                }
            }
            else -> {
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.fx_browser_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = look.textMuted,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }
        }

        if (ready) {
            key(reload) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.White)
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { vc ->
                            val bridge = FxaBridge { raw -> handleChannel(state, raw) }
                            WebView(vc).apply {
                                setBackgroundColor(android.graphics.Color.WHITE)
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.userAgentString = FX_UA
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                settings.setSupportMultipleWindows(false)
                                addJavascriptInterface(bridge, "NovaFx")
                                state.web = this
                                state.onSession = { e, t -> gotSession(e, t) }
                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                                        request.url.scheme != "https"

                                    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                                        state.pageUrl = url
                                        if (fxTrustedHost(url)) view.evaluateJavascript(FX_HOOK_JS, null)
                                    }

                                    override fun onPageFinished(view: WebView, url: String?) {
                                        state.pageUrl = url
                                        if (fxTrustedHost(url)) view.evaluateJavascript(FX_HOOK_JS, null)
                                        pageLoading = false
                                    }

                                    override fun onReceivedError(view: WebView, request: WebResourceRequest, err: WebResourceError) {
                                        if (request.isForMainFrame) pageError = true
                                    }
                                }
                                loadUrl(fxLoginUrl(state.typedEmail))
                            }
                        },
                        onRelease = { w ->
                            if (state.web === w) state.web = null
                            w.stopLoading()
                            w.removeJavascriptInterface("NovaFx")
                            w.clearCache(true)
                            w.destroy()
                        }
                    )
                }
            }
        }
    }
}
