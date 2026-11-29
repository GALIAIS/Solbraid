package com.galiais.agent.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.webkit.HttpAuthHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.galiais.agent.GaliaisApplication
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayInputStream

private class ProviderPanel(val port: Int, val password: String) {
    fun owns(uri: Uri) = uri.scheme == "http" && uri.host == "127.0.0.1" && uri.port == port && uri.userInfo == null
}

@Composable
internal fun ProviderCenter(app: GaliaisApplication, section: String, onClose: () -> Unit) {
    var panel by remember { mutableStateOf<ProviderPanel?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    BackHandler(onBack = onClose)
    LaunchedEffect(attempt) {
        error = null
        panel = null
        try {
            val result = app.runtime.gatewayRequest("providers/manage")
            val port = result.getInt("port")
            require(port in 1..65535)
            panel = ProviderPanel(port, result.getString("password"))
        } catch (cancel: CancellationException) { throw cancel }
        catch (e: Exception) { error = e.message ?: "无法打开服务商中心" }
    }
    SubPageScaffold(title = "服务商中心", onBack = onClose, scrollable = false, loading = panel == null && error == null,
        contentPadding = PaddingValues(0.dp)) {
        val current = panel
        val problem = error
        if (problem != null) {
            CrispCard {
                Text(problem, color = G.danger)
                SecondaryPillButton("重试", onClick = { attempt++ })
            }
        } else if (current != null) key(current) {
            AndroidView(modifier = Modifier.fillMaxSize(), factory = { context ->
                WebView(context).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.setSupportMultipleWindows(false)
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            val uri = request.url
                            if (current.owns(uri)) return false
                            if (request.isForMainFrame && uri.scheme == "https" && uri.userInfo == null) {
                                try { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                                catch (_: ActivityNotFoundException) { error = "无法打开登录链接，请安装浏览器后重试" }
                            }
                            return true
                        }

                        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                            val uri = request.url
                            if (current.owns(uri)) return null
                            return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(byteArrayOf()))
                        }

                        override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String, realm: String) {
                            if (host == "127.0.0.1" && realm == "Solbraid Providers" &&
                                view.url?.let { current.owns(Uri.parse(it)) } == true) handler.proceed("mobile", current.password)
                            else handler.cancel()
                        }

                        override fun onReceivedError(view: WebView, request: WebResourceRequest, failure: WebResourceError) {
                            if (request.isForMainFrame) error = "无法连接服务商中心，请重试"
                        }
                    }
                    val target = Uri.Builder().scheme("http").encodedAuthority("127.0.0.1:" + current.port)
                        .path("/").appendQueryParameter("view", section).build()
                    val credentials = android.util.Base64.encodeToString(("mobile:" + current.password).toByteArray(), android.util.Base64.NO_WRAP)
                    loadUrl(target.toString(), mapOf("Authorization" to "Basic " + credentials))
                }
            }, onRelease = { view -> view.stopLoading(); view.destroy() }, update = {})
        }
    }
}
