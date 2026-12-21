package app.novavpn.ui.firefox

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.novavpn.core.firefox.Fx
import app.novavpn.domain.model.FirefoxSettings
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassCircleButton
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.LocalGlassChrome
import app.novavpn.ui.glass.LocalGlassLook
import com.example.R
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Themed in-app WebView for the local token-protected Firefox core dashboard
 * (`http://127.0.0.1:<port>/app/#overview`). Started via the isolated management core
 * only while this page is open, and strictly pinned to the loopback dashboard origin.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun FxDashboardWebViewPage(
    fxSettings: FirefoxSettings,
    onBack: () -> Unit
) {
    val ctx = LocalContext.current
    val look = LocalGlassLook.current

    var endpoint by remember { mutableStateOf<Pair<String, String>?>(null) }
    var loading by remember { mutableStateOf(true) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var retryNonce by remember { mutableIntStateOf(0) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    BackHandler {
        val wv = webViewRef
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
        } else {
            onBack()
        }
    }

    DisposableEffect(Unit) {
        Fx.setManagementScreenOpen(true)
        onDispose {
            runCatching {
                webViewRef?.stopLoading()
                webViewRef?.destroy()
                webViewRef = null
            }
            Fx.setManagementScreenOpen(false)
        }
    }

    LaunchedEffect(retryNonce, fxSettings) {
        loading = true
        errorMsg = null
        endpoint = null
        val resolved = Fx.withApi(ctx, fxSettings) { core ->
            val a = core.dashboardAddress?.trim().orEmpty()
            val t = core.dashboardToken?.trim().orEmpty()
            if (a.isNotEmpty() && t.isNotEmpty()) a to t else null
        }
        if (resolved != null) {
            endpoint = resolved
        } else {
            errorMsg = ctx.getString(R.string.fx_dashboard_load_failed)
        }
        loading = false
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
        ) {
            // Glass top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                GlassCircleButton(
                    icon = GlassIcons.ChevronRight,
                    contentDescription = stringResource(R.string.fx_screen_back),
                    onClick = onBack,
                    size = 48.dp,
                    tint = look.textPrimary,
                    backdrop = LocalGlassChrome.current?.wall,
                    modifier = Modifier.testTag("fx_dashboard_back_button")
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.fx_dashboard_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = look.textPrimary
                    )
                    Text(
                        text = stringResource(R.string.fx_dashboard_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.textSecondary
                    )
                }
                GlassCircleButton(
                    icon = GlassIcons.Refresh,
                    contentDescription = stringResource(R.string.fx_refresh_data),
                    onClick = {
                        val wv = webViewRef
                        if (endpoint != null && wv != null) {
                            wv.reload()
                        } else {
                            retryNonce++
                        }
                    },
                    size = 48.dp,
                    tint = look.accent,
                    modifier = Modifier.testTag("fx_dashboard_refresh_button")
                )
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when {
                    loading -> {
                        Column(
                            modifier = Modifier.align(Alignment.Center),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CircularProgressIndicator(
                                color = look.accent,
                                strokeWidth = 2.5.dp,
                                modifier = Modifier.size(32.dp)
                            )
                            Text(
                                text = stringResource(R.string.fx_loading),
                                style = MaterialTheme.typography.bodyMedium,
                                color = look.textSecondary
                            )
                        }
                    }
                    errorMsg != null || endpoint == null -> {
                        GlassCard(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .padding(24.dp)
                        ) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Text(
                                    text = errorMsg ?: stringResource(R.string.fx_dashboard_load_failed),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = look.textPrimary
                                )
                                GlassCapsuleButton(
                                    text = stringResource(R.string.fx_dashboard_retry),
                                    onClick = { retryNonce++ },
                                    prominent = true,
                                    modifier = Modifier.testTag("fx_dashboard_retry_button")
                                )
                            }
                        }
                    }
                    else -> {
                        val (addr, token) = endpoint!!
                        val port = addr.substringAfterLast(':').toIntOrNull() ?: 0
                        val expectedOrigin = "http://127.0.0.1:$port"
                        val dashboardUrl = "$expectedOrigin/app/#overview"
                        AndroidView(
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("fx_dashboard_webview"),
                            factory = { context ->
                                WebView(context).apply {
                                    webViewRef = this
                                    settings.javaScriptEnabled = true
                                    settings.domStorageEnabled = true
                                    settings.allowFileAccess = false
                                    settings.allowContentAccess = false
                                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                    settings.setSupportMultipleWindows(false)
                                    webViewClient = object : WebViewClient() {
                                        private fun isAllowedLoopback(uri: Uri?): Boolean {
                                            if (uri == null) return false
                                            return uri.scheme == "http" &&
                                                (uri.host == "127.0.0.1" || uri.host == "localhost") &&
                                                uri.port == port
                                        }

                                        override fun shouldOverrideUrlLoading(
                                            view: WebView?,
                                            request: WebResourceRequest?
                                        ): Boolean {
                                            val uri = request?.url ?: return true
                                            return !isAllowedLoopback(uri)
                                        }

                                        override fun shouldInterceptRequest(
                                            view: WebView?,
                                            request: WebResourceRequest?
                                        ): WebResourceResponse? {
                                            val uri = request?.url ?: return null
                                            if (!isAllowedLoopback(uri)) {
                                                return WebResourceResponse(
                                                    "text/plain",
                                                    "UTF-8",
                                                    403,
                                                    "Forbidden",
                                                    emptyMap(),
                                                    ByteArrayInputStream(ByteArray(0))
                                                )
                                            }
                                            // Attach token header to loopback API requests made inside the local dashboard.
                                            val path = uri.encodedPath.orEmpty()
                                            if (request.method == "GET" && path.startsWith("/api/")) {
                                                return runCatching {
                                                    val conn = (URL(uri.toString()).openConnection() as HttpURLConnection).apply {
                                                        connectTimeout = 5_000
                                                        readTimeout = 15_000
                                                        requestMethod = "GET"
                                                        setRequestProperty("X-Local-Token", token)
                                                    }
                                                    val code = conn.responseCode
                                                    val stream = if (code >= 400) conn.errorStream else conn.inputStream
                                                    val mime = conn.contentType?.substringBefore(';') ?: "application/json"
                                                    WebResourceResponse(
                                                        mime,
                                                        "UTF-8",
                                                        code,
                                                        conn.responseMessage ?: "OK",
                                                        emptyMap(),
                                                        stream ?: ByteArrayInputStream(ByteArray(0))
                                                    )
                                                }.getOrNull()
                                            }
                                            return null
                                        }

                                        override fun onReceivedError(
                                            view: WebView?,
                                            request: WebResourceRequest?,
                                            error: android.webkit.WebResourceError?
                                        ) {
                                            if (request?.isForMainFrame == true) {
                                                val code = error?.errorCode ?: -1
                                                val desc = error?.description?.toString().orEmpty()
                                                app.novavpn.data.log.LogRepository.w(
                                                    "FxDashboardWebView",
                                                    "WebView error on 127.0.0.1:$port code=$code desc=$desc"
                                                )
                                                errorMsg = ctx.getString(R.string.fx_native_dash_unreachable)
                                            }
                                        }

                                        override fun onReceivedHttpError(
                                            view: WebView?,
                                            request: WebResourceRequest?,
                                            errorResponse: WebResourceResponse?
                                        ) {
                                            if (request?.isForMainFrame == true) {
                                                val code = errorResponse?.statusCode ?: -1
                                                app.novavpn.data.log.LogRepository.w(
                                                    "FxDashboardWebView",
                                                    "HTTP error on 127.0.0.1:$port status=$code"
                                                )
                                                errorMsg = ctx.getString(R.string.fx_native_dash_unreachable)
                                            }
                                        }
                                    }
                                    loadUrl(dashboardUrl, mapOf("X-Local-Token" to token))
                                }
                            },
                            update = { wv ->
                                if (wv.url.isNullOrBlank()) {
                                    wv.loadUrl(dashboardUrl, mapOf("X-Local-Token" to token))
                                }
                            }
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
        }
    }
}
