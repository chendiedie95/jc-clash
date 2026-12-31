package com.jcclash

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

/**
 * 浏览器导入订阅：内嵌 WebView（真 Chromium 引擎）加载用户给的
 * 订阅 URL，Cloudflare 验证页由用户自己在里面过（不接任何第三方
 * 打码/绕验证服务）。
 *
 * 流程：页面加载完 → 取 document.body.innerText → 能解析出节点
 * 就是验证通过了（验证通过后 Cloudflare 会放行回原 URL，页面正文
 * 就是订阅文本）→ 取该站的 Cookie（含 HttpOnly 的 cf_clearance
 * 都能取到）→ 把正文 + Cookie 回传给 MainActivity 入库；一直过
 * 不去验证或正文不是订阅，就留在页面里等用户继续操作，点“检查
 * 导入”可手动再测一次，实在不行回“粘贴链接”兜底。
 *
 * 隐私：订阅 URL 只在内存里传（Intent extra），不写进任何文件与
 * 日志；导入成功（或退出）时清掉 WebView 的缓存与全部 Cookie，
 * 订阅地址与正文不留在 WebView 的本地残留里——Cookie 只留一份在
 * CfCookieStore 的加密存储里。
 */
class BrowserSubImportActivity : Activity() {

    companion object {
        /** 入参：订阅 URL（https，调用方已校验）。 */
        const val EXTRA_URL = "browser_import_url"
        /** 入参：订阅名字（可空）。 */
        const val EXTRA_NAME = "browser_import_name"
        /** 回传：WebView 里取到的订阅正文。 */
        const val EXTRA_BODY = "browser_import_body"
        /** 回传：该站的 Cookie 请求头（cf_clearance 等）。 */
        const val EXTRA_COOKIE = "browser_import_cookie"
    }

    private lateinit var webView: WebView
    private lateinit var tvStatus: TextView
    private var targetUrl: String? = null
    private var targetHost: String? = null
    /** 已经成功回传并 finish 了，后到的回调不再处理。 */
    private var finished = false

    // v2.7.2：补上与其他 Activity 一致的主题 + 语言包装（之前是唯一
    // 没重写 attachBaseContext 的 Activity，深浅档切了这里还跟系统走）。
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleApplier.wrap(ThemeMode.wrap(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        targetUrl = intent.getStringExtra(EXTRA_URL)
        targetHost = BrowserSubImport.hostOf(targetUrl)
        if (targetUrl.isNullOrBlank() || targetHost == null) {
            Toast.makeText(this, "订阅链接不对", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )

        tvStatus = TextView(this)
        tvStatus.text = "正在加载订阅页面…"
        tvStatus.textSize = 14f
        tvStatus.setPadding(24, 24, 24, 12)
        root.addView(tvStatus)

        val btnRow = LinearLayout(this)
        btnRow.orientation = LinearLayout.HORIZONTAL
        btnRow.setPadding(24, 0, 24, 12)
        val btnCheck = Button(this)
        btnCheck.text = "检查导入"
        btnCheck.setOnClickListener { checkPage() }
        val btnClose = Button(this)
        btnClose.text = "关闭"
        btnClose.setOnClickListener { finish() }
        btnRow.addView(btnCheck)
        btnRow.addView(btnClose)
        root.addView(btnRow)

        webView = WebView(this)
        webView.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0, 1f
        )
        val settings = webView.settings
        // 验证页要跑 JS + 存验证状态，两个都得开；UA 用 WebView 默认
        // （真 Chromium），不要改成 JCClash 的 UA——验证认的是浏览器。
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        // 不存表单、不接受第三方 Cookie（验证是第一方站内事）。
        settings.saveFormData = false
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, false)
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                // 验证页的 JS 可能还要跑一会儿再放行，晚一点再取正文。
                view.postDelayed({ checkPage() }, 900)
            }

            override fun onReceivedError(
                view: WebView, request: WebResourceRequest, error: WebResourceError
            ) {
                if (request.isForMainFrame) {
                    tvStatus.text = "页面加载出错（" + error.errorCode +
                        "），请检查网络后点“检查导入”重试。"
                }
            }
        }
        root.addView(webView)
        setContentView(root)
        webView.loadUrl(targetUrl!!)
    }

    /** 取当前页正文分类：是订阅就成功回传，是验证页就等用户继续过。 */
    private fun checkPage() {
        if (finished || !::webView.isInitialized) return
        val currentUrl = try {
            webView.url
        } catch (e: Exception) {
            null
        } ?: return
        val currentHost = BrowserSubImport.hostOf(currentUrl)
        if (currentHost == null ||
            !currentHost.equals(targetHost, ignoreCase = true)
        ) {
            // 验证中途跳去验证服务商的域名是正常的，等它跳回来再测。
            tvStatus.text = "正在跳转到验证服务…"
            return
        }
        try {
            webView.evaluateJavascript(
                "(function(){return document.body ? document.body.innerText : '';})()"
            ) { value ->
                if (finished) return@evaluateJavascript
                val text = unquoteJsString(value)
                when (BrowserSubImport.classifyPageText(text)) {
                    BrowserSubImport.PageKind.SUBSCRIPTION -> finishWithSuccess(text)
                    BrowserSubImport.PageKind.CHALLENGE -> {
                        tvStatus.text = "请在页面里完成验证（点一下验证框），" +
                            "通过后会自动导入…"
                    }
                    BrowserSubImport.PageKind.OTHER -> {
                        tvStatus.text = "页面内容还不是订阅文本；如果验证" +
                            "还没完成请稍等，或点“检查导入”再试一次。" +
                            "一直不行就关掉走“粘贴链接”。"
                    }
                }
            }
        } catch (e: Exception) {
            tvStatus.text = "取页面内容失败，点“检查导入”再试一次。"
        }
    }

    /** 验证通过：正文 + Cookie 回传，清理 WebView 本地残留后关闭。 */
    private fun finishWithSuccess(text: String) {
        finished = true
        val cookie = try {
            CookieManager.getInstance().getCookie(targetUrl)
        } catch (e: Exception) {
            null
        }
        val result = Intent()
        result.putExtra(EXTRA_URL, targetUrl)
        result.putExtra(EXTRA_NAME, intent.getStringExtra(EXTRA_NAME))
        result.putExtra(EXTRA_BODY, text)
        if (!cookie.isNullOrBlank()) result.putExtra(EXTRA_COOKIE, cookie)
        setResult(RESULT_OK, result)
        Toast.makeText(this, "验证通过，正在导入…", Toast.LENGTH_SHORT).show()
        // 订阅地址与正文不留在 WebView 的缓存/历史里；Cookie 只留
        // CfCookieStore 里加密的那一份（上面已经取到串了）。
        try {
            webView.clearCache(true)
        } catch (ignored: Exception) {
        }
        try {
            CookieManager.getInstance().removeAllCookies(null)
        } catch (ignored: Exception) {
        }
        finish()
    }

    /**
     * evaluateJavascript 回调给的是 JSON 字符串字面量（带引号与转义），
     * 用 JSONObject 解开；解不开就手动去引号兜底。
     */
    private fun unquoteJsString(value: String?): String {
        if (value.isNullOrEmpty() || value == "null") return ""
        return try {
            JSONObject("{\"v\":$value}").optString("v", "")
        } catch (e: Exception) {
            var s = value.trim()
            if (s.length >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
                s = s.substring(1, s.length - 1)
            }
            s.replace("\\n", "\n").replace("\\\"", "\"").replace("\\\\", "\\")
        }
    }

    override fun onDestroy() {
        try {
            webView.stopLoading()
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        } catch (ignored: Exception) {
        }
        super.onDestroy()
    }
}
