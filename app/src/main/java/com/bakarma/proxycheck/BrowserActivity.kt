package com.bakarma.proxycheck

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.google.android.material.button.MaterialButton
import java.util.concurrent.Executors

/**
 * Small in-app browser. Can browse:
 *  - directly (no proxy), or
 *  - through one chosen HTTP/SOCKS5 proxy via WebView's proxy override
 *    (no authentication support in WebView proxy override — for proxies
 *    with user/pass, use the VPN Connect feature instead), or
 *  - through the VPN while Connect is active (traffic is routed by TUN).
 */
class BrowserActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_HOST = "b_host"
        const val EXTRA_PORT = "b_port"
        const val EXTRA_TYPE = "b_type"
        const val EXTRA_URL = "b_url"
    }

    private lateinit var webView: WebView
    private lateinit var urlBar: EditText
    private var proxyApplied = false
    private val executor = Executors.newSingleThreadExecutor()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browser)

        webView = findViewById(R.id.webView)
        urlBar = findViewById(R.id.editUrl)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url != null) urlBar.setText(url)
            }
        }

        val host = intent.getStringExtra(EXTRA_HOST)
        val port = intent.getIntExtra(EXTRA_PORT, 0)
        val type = intent.getStringExtra(EXTRA_TYPE)
        val startUrl = intent.getStringExtra(EXTRA_URL) ?: "https://whoer.net/"

        if (host != null && port > 0 && type != null) {
            applyProxy(host, port, type)
            findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.browserToolbar).title =
                "Browser via $host:$port"
        }

        findViewById<MaterialButton>(R.id.btnGo).setOnClickListener { loadFromBar() }
        findViewById<MaterialButton>(R.id.btnReload).setOnClickListener { webView.reload() }
        findViewById<MaterialButton>(R.id.btnWhoer).setOnClickListener {
            webView.loadUrl("https://whoer.net/")
        }
        urlBar.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) { loadFromBar(); true } else false
        }
        webView.loadUrl(startUrl)
        urlBar.setText(startUrl)
    }

    private fun applyProxy(host: String, port: Int, type: String) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            toast("WebView di HP ini tidak mendukung proxy override — pakai Connect (VPN)")
            return
        }
        val scheme = when (type) {
            "HTTP" -> "http"
            "SOCKS5" -> "socks"
            else -> {
                toast("Browser proxy cuma untuk HTTP/SOCKS5 — tipe $type pakai Connect (VPN)")
                return
            }
        }
        val config = ProxyConfig.Builder()
            .addProxyRule("$scheme://$host:$port")
            .addDirect()
            .build()
        ProxyController.getInstance().setProxyOverride(config, executor) {
            proxyApplied = true
            toast("Browser lewat proxy $host:$port")
        }
    }

    private fun loadFromBar() {
        var url = urlBar.text.toString().trim()
        if (url.isEmpty()) return
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            url = if (url.contains('.') && !url.contains(' '))
                "https://$url"
            else "https://duckduckgo.com/?q=" + android.net.Uri.encode(url)
        }
        webView.loadUrl(url)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && webView.canGoBack()) {
            webView.goBack()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        if (proxyApplied && WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            ProxyController.getInstance().clearProxyOverride(executor) {}
        }
        webView.destroy()
        super.onDestroy()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
