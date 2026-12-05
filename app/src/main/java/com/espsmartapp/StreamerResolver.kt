package com.espsmartapp

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream

class StreamerResolver(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var hiddenWebView: WebView? = null

    fun resolveStream(
        option: StreamOption,
        timeoutMs: Long = 15_000L,
        onResolved: (MirrorSource.RemoteUrl) -> Unit,
        onError: (String) -> Unit
    ) {
        if (!option.provider.requiresWebViewSniffer || StreamAllowRules.isPlayableMediaUrl(option.url)) {
            onResolved(MirrorSource.RemoteUrl(url = option.url, headers = option.headers))
            return
        }

        mainHandler.post {
            destroyWebView()
            var completed = false

            val timeoutRunnable = Runnable {
                if (!completed) {
                    completed = true
                    destroyWebView()
                    onError("Tempo esgotado ao extrair vídeo de ${option.provider.displayName}")
                }
            }
            mainHandler.postDelayed(timeoutRunnable, timeoutMs)

            @SuppressLint("SetJavaScriptEnabled")
            val webView = WebView(context.applicationContext).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.userAgentString =
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val reqUrl = request?.url?.toString() ?: return null

                        if (!StreamAllowRules.isAllowedStreamTraffic(reqUrl)) {
                            return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                        }

                        if (!completed && StreamAllowRules.isPlayableMediaUrl(reqUrl)) {
                            completed = true
                            mainHandler.removeCallbacks(timeoutRunnable)

                            val capturedHeaders = buildMap {
                                put("Referer", option.url)
                                request.requestHeaders["User-Agent"]?.let { put("User-Agent", it) }
                                putAll(option.headers)
                            }

                            mainHandler.post {
                                destroyWebView()
                                onResolved(MirrorSource.RemoteUrl(url = reqUrl, headers = capturedHeaders))
                            }
                        }
                        return super.shouldInterceptRequest(view, request)
                    }
                }
            }

            hiddenWebView = webView
            webView.loadUrl(option.url, option.headers)
        }
    }

    fun destroyWebView() {
        hiddenWebView?.apply {
            stopLoading()
            loadUrl("about:blank")
            destroy()
        }
        hiddenWebView = null
    }
}
