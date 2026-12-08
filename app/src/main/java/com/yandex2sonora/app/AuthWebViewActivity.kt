package com.yandex2sonora.app

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class AuthWebViewActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TOKEN = "yandex_oauth_token"
        private val TOKEN_REGEX = Regex("access_token=([^&]+)")
    }

    private var finished = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_auth_webview)

        val tvTitle = findViewById<TextView>(R.id.tvAuthTitle)
        val btnBack = findViewById<Button>(R.id.btnAuthBack)
        val webView = findViewById<WebView>(R.id.webViewAuth)

        tvTitle.text = "Вход в Яндекс Музыку"
        btnBack.setOnClickListener {
            setResult(RESULT_CANCELED)
            finish()
        }

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            userAgentString =
                "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString().orEmpty()
                return checkUrlForToken(url)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (!url.isNullOrBlank()) checkUrlForToken(url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (!url.isNullOrBlank()) checkUrlForToken(url)
            }
        }

        webView.loadUrl(YandexMusicApi.OAUTH_URL)
    }

    private fun checkUrlForToken(url: String): Boolean {
        if (finished) return true
        val match = TOKEN_REGEX.find(url) ?: return false
        val token = match.groupValues[1]
        if (token.isNotBlank()) {
            finished = true
            setResult(RESULT_OK, Intent().putExtra(EXTRA_TOKEN, token))
            finish()
            return true
        }
        return false
    }
}
