package com.clipshare.app

import android.annotation.SuppressLint
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar

class InstagramLoginActivity : AppCompatActivity() {

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            layoutDirection = android.view.View.LAYOUT_DIRECTION_RTL
        }

        val toolbar = MaterialToolbar(this).apply {
            title = "تسجيل دخول إنستغرام (لتحميل المقاطع)"
            setTitleTextColor(android.graphics.Color.WHITE)
            setBackgroundColor(getColor(R.color.surface_card))
        }
        root.addView(toolbar)

        val webView = WebView(this).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
        }
        root.addView(webView)
        setContentView(root)

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                CookieManager.getInstance().flush()
                if (VideoDownloader.exportWebViewInstagramCookies(this@InstagramLoginActivity)) {
                    Toast.makeText(
                        this@InstagramLoginActivity,
                        "تم حفظ جلسة إنستغرام بنجاح! يمكنك الآن تحميل أي ريلز.",
                        Toast.LENGTH_LONG
                    ).show()
                    finish()
                }
            }
        }

        webView.loadUrl("https://www.instagram.com/accounts/login/")
    }
}
