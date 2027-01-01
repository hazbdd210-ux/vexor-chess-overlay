package com.vexor.chessoverlay

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * Smallest possible proof that chess.com's web board is reachable from a WebView on this phone:
 * loads the computer-play page with JavaScript and a desktop user agent, then reports whether
 * the board element exists in the DOM. It does not read the board and does not play anything.
 */
class WebProbeActivity : Activity() {
    private val TAG = "VEXOR"
    private val target = "https://www.chess.com/play/computer"
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        WebView.setWebContentsDebuggingEnabled(true)
        web = WebView(this)
        setContentView(web)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                Log.i(TAG, "WEBPROBE loaded url=" + url + " title=" + view.title)
                probe("pageFinished")
                for (d in longArrayOf(1500L, 4000L, 9000L, 15000L)) {
                    web.postDelayed({ probe("t+" + d) }, d)
                }
            }

            override fun onReceivedError(view: WebView, req: WebResourceRequest, err: WebResourceError) {
                Log.i(TAG, "WEBPROBE error " + err.errorCode + " " + err.description + " url=" + req.url)
            }

            override fun onReceivedHttpError(view: WebView, req: WebResourceRequest, res: WebResourceResponse) {
                Log.i(TAG, "WEBPROBE http " + res.statusCode + " url=" + req.url)
            }
        }
        Log.i(TAG, "WEBPROBE start url=" + target + " ua=desktop js=on")
        web.loadUrl(target)
    }

    private fun probe(whenLabel: String) {
        val js = """
            (function(){
              try {
                var b = document.querySelector('wc-chess-board');
                var t = (document.body && document.body.innerText) ? document.body.innerText.replace(/\s+/g,' ').slice(0,200) : '';
                return JSON.stringify({
                  title: document.title,
                  href: location.href,
                  ready: document.readyState,
                  board: !!b,
                  len: b ? b.outerHTML.length : 0,
                  pieces: b ? b.querySelectorAll('[class*=piece]').length : 0,
                  text: t
                });
              } catch (e) { return JSON.stringify({err: String(e)}); }
            })()
        """.trimIndent()
        web.evaluateJavascript(js) { r -> Log.i(TAG, "WEBPROBE " + whenLabel + " " + r) }
    }
}
