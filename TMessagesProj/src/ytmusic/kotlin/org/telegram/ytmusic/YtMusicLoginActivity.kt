package org.telegram.ytmusic

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.ActionBar.ThemeDescription
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.EditTextBoldCursor
import org.telegram.ui.Components.LayoutHelper

internal class YtMusicLoginActivity(
    private val onSignedIn: (() -> Unit)? = null,
) : BaseFragment() {

    companion object {
        private const val LOGIN_URL = "https://accounts.google.com/ServiceLogin?continue=https://music.youtube.com"
        private const val MOBILE_CHROME_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        @JvmStatic
        fun clearWebViewSession() {
            AndroidUtilities.runOnUIThread {
                try {
                    val cm = CookieManager.getInstance()
                    cm.removeAllCookies(null)
                    cm.flush()
                } catch (e: Throwable) {
                    FileLog.e("YtMusicLoginActivity CookieManager clear failed", e)
                }
                try {
                    WebStorage.getInstance().deleteAllData()
                } catch (e: Throwable) {
                    FileLog.e("YtMusicLoginActivity WebStorage clear failed", e)
                }
                try {
                    val wv = WebView(ApplicationLoader.applicationContext)
                    wv.clearCache(true)
                    wv.clearHistory()
                    wv.destroy()
                } catch (e: Throwable) {
                    FileLog.e("YtMusicLoginActivity WebView cache clear failed", e)
                }
            }
        }
    }

    private var scope: CoroutineScope? = null
    private lateinit var rootLayout: FrameLayout
    private lateinit var webView: WebView
    private lateinit var progressBar: ProgressBar
    private lateinit var bottomBar: FrameLayout
    private lateinit var pasteCookiesButton: TextView

    private var completingLogin = false

    override fun onFragmentCreate(): Boolean {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        return super.onFragmentCreate()
    }

    override fun onFragmentDestroy() {
        scope?.cancel()
        scope = null
        if (::webView.isInitialized) {
            try {
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.removeAllViews()
                webView.destroy()
            } catch (_: Throwable) {
            }
        }
        super.onFragmentDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun createView(context: Context): View {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back)
        actionBar.setTitle("Sign in to YouTube Music")
        actionBar.setAllowOverlayTitle(false)
        actionBar.setActionBarMenuOnItemClick(object : ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) {
                if (id == -1) {
                    finishFragment()
                }
            }
        })

        rootLayout = FrameLayout(context)
        rootLayout.setBackgroundColor(getThemedColor(Theme.key_windowBackgroundWhite))
        fragmentView = rootLayout

        webView = WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = MOBILE_CHROME_UA
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    if (!::progressBar.isInitialized) return
                    progressBar.progress = newProgress
                    progressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    return false
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    checkArrivalAtMusic(view, url)
                }
            }
        }
        rootLayout.addView(
            webView,
            LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat(), Gravity.TOP, 0f, 0f, 0f, 56f),
        )

        progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        rootLayout.addView(progressBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 3, Gravity.TOP))

        bottomBar = FrameLayout(context).apply {
            setPadding(dp(16f), dp(8f), dp(16f), dp(8f))
        }
        pasteCookiesButton = TextView(context).apply {
            text = "Sign in with cookies"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            typeface = AndroidUtilities.bold()
            gravity = Gravity.CENTER
            setOnClickListener { showCookiePasteDialog() }
        }
        bottomBar.addView(pasteCookiesButton, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 40, Gravity.CENTER))
        rootLayout.addView(bottomBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 56, Gravity.BOTTOM))

        applyThemeColors()
        webView.loadUrl(LOGIN_URL)
        return fragmentView
    }

    private fun checkArrivalAtMusic(view: WebView?, url: String?) {
        if (completingLogin || view == null || url.isNullOrBlank()) return
        val host = try {
            Uri.parse(url).host?.lowercase()
        } catch (_: Throwable) {
            null
        }
        if (host != "music.youtube.com") return

        val cm = CookieManager.getInstance()
        val musicCookies = cm.getCookie("https://music.youtube.com").orEmpty()
        val ytCookies = cm.getCookie("https://www.youtube.com").orEmpty()
        val merged = YtMusicCredentialStore.normalizeCookieString("$ytCookies; $musicCookies")
        val hasSapisid = YtMusicCredentialStore.extractCookieValue(merged, "SAPISID") != null ||
            YtMusicCredentialStore.extractCookieValue(merged, "__Secure-3PAPISID") != null
        if (!hasSapisid) return

        completingLogin = true
        val js = """
            (function() {
              try {
                var cfg = (window.ytcfg && window.ytcfg.data_) ? window.ytcfg.data_ : {};
                var get = function(k) {
                  if (window.ytcfg && typeof window.ytcfg.get === 'function') {
                    var v = window.ytcfg.get(k);
                    if (v !== undefined && v !== null) return v;
                  }
                  return cfg[k];
                };
                return JSON.stringify({
                  visitorData: get('VISITOR_DATA') || '',
                  dataSyncId: get('DATASYNC_ID') || '',
                  delegatedSessionId: get('DELEGATED_SESSION_ID') || '',
                  sessionIndex: String(get('SESSION_INDEX') || '0')
                });
              } catch (e) { return '{}'; }
            })();
        """.trimIndent()

        view.evaluateJavascript(js) { rawJson ->
            val parsed = try {
                val cleaned = rawJson?.trim().orEmpty()
                val unquoted = if (cleaned.startsWith("\"") && cleaned.endsWith("\"")) {
                    JSONObject("{\"v\":$cleaned}").getString("v")
                } else {
                    cleaned
                }
                JSONObject(unquoted.ifBlank { "{}" })
            } catch (_: Throwable) {
                JSONObject()
            }

            val visitorData = parsed.optString("visitorData", "").takeIf { it.isNotBlank() }
            val dataSyncId = parsed.optString("dataSyncId", "").takeIf { it.isNotBlank() }
            val delegatedSessionId = parsed.optString("delegatedSessionId", "").takeIf { it.isNotBlank() }
            val authUser = parsed.optString("sessionIndex", "0").ifBlank { "0" }

            finalizeLogin(
                cookie = merged,
                visitorData = visitorData,
                dataSyncId = dataSyncId,
                delegatedSessionId = delegatedSessionId,
                authUser = authUser,
            )
        }
    }

    private fun finalizeLogin(
        cookie: String,
        visitorData: String?,
        dataSyncId: String?,
        delegatedSessionId: String?,
        authUser: String,
    ) {
        scope?.launch {
            try {
                val (accountInfo, resolvedVisitor) = withContext(Dispatchers.IO) {
                    val info = try {
                        InnerTubeClient.fetchAccountMenu(cookieOverride = cookie, authUser = authUser)
                    } catch (_: Exception) {
                        null
                    }
                    val vData = visitorData ?: InnerTubeClient.fetchVisitorDataFresh()
                    info to vData
                }

                val creds = YtMusicCredentials(
                    cookie = cookie,
                    visitorData = resolvedVisitor,
                    dataSyncId = dataSyncId,
                    delegatedSessionId = delegatedSessionId,
                    authUser = authUser,
                    displayName = accountInfo?.displayName ?: "YouTube Music",
                    avatarUrl = accountInfo?.avatarUrl,
                )
                if (!YtMusicCredentialStore.save(currentAccount, creds)) {
                    completingLogin = false
                    BulletinFactory.of(this@YtMusicLoginActivity)
                        .createErrorBulletin("Failed to save credentials")
                        .show()
                    return@launch
                }
                InnerTubeClient.invalidateHomeFeedCache(currentAccount)
                InnerTubeClient.clearStreamCache()
                onSignedIn?.invoke()
                finishFragment()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                completingLogin = false
                FileLog.e("YtMusicLoginActivity finalizeLogin failed", e)
                BulletinFactory.of(this@YtMusicLoginActivity)
                    .createErrorBulletin("Sign-in failed")
                    .show()
            }
        }
    }

    private fun showCookiePasteDialog() {
        val activity = parentActivity ?: return
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(12f), dp(20f), dp(4f))
        }
        val input = EditTextBoldCursor(activity).apply {
            hint = "Paste YouTube Music Cookie header or name=value; ..."
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            setTextColor(getThemedColor(Theme.key_dialogTextBlack))
            setHintTextColor(getThemedColor(Theme.key_dialogTextHint))
            setLineColors(
                getThemedColor(Theme.key_windowBackgroundWhiteInputField),
                getThemedColor(Theme.key_windowBackgroundWhiteInputFieldActivated),
                getThemedColor(Theme.key_text_RedRegular),
            )
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            maxLines = 5
            minLines = 2
        }
        container.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))

        val errorView = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setTextColor(getThemedColor(Theme.key_text_RedRegular))
            visibility = View.GONE
        }
        container.addView(errorView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 8f, 0f, 0f))

        val dialog = AlertDialog.Builder(activity, resourcesProvider)
            .setTitle("Sign in with cookies")
            .setView(container)
            .setPositiveButton("Sign in", null)
            .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
            .create()

        dialog.setOnShowListener {
            val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            positive?.setOnClickListener {
                val raw = input.text?.toString().orEmpty()
                val normalized = YtMusicCredentialStore.normalizeCookieString(raw)
                // Clear sensitive pasted text immediately after reading.
                input.setText("")

                val hasSapisid = YtMusicCredentialStore.extractCookieValue(normalized, "SAPISID") != null ||
                    YtMusicCredentialStore.extractCookieValue(normalized, "__Secure-3PAPISID") != null
                if (!hasSapisid) {
                    errorView.text = "Missing SAPISID cookie. Paste cookies from music.youtube.com."
                    errorView.visibility = View.VISIBLE
                    return@setOnClickListener
                }

                errorView.visibility = View.GONE
                positive.isEnabled = false

                scope?.launch {
                    try {
                        val (accountInfo, visitorData) = withContext(Dispatchers.IO) {
                            val info = InnerTubeClient.fetchAccountMenu(cookieOverride = normalized, authUser = "0")
                            val vData = if (info != null) InnerTubeClient.fetchVisitorDataFresh() else null
                            info to vData
                        }
                        if (accountInfo == null) {
                            positive.isEnabled = true
                            errorView.text = "Invalid or expired cookies. Could not verify account."
                            errorView.visibility = View.VISIBLE
                            return@launch
                        }
                        val creds = YtMusicCredentials(
                            cookie = normalized,
                            visitorData = visitorData,
                            authUser = "0",
                            displayName = accountInfo.displayName,
                            avatarUrl = accountInfo.avatarUrl,
                        )
                        if (!YtMusicCredentialStore.save(currentAccount, creds)) {
                            positive.isEnabled = true
                            errorView.text = "Failed to save encrypted credentials."
                            errorView.visibility = View.VISIBLE
                            return@launch
                        }
                        InnerTubeClient.invalidateHomeFeedCache(currentAccount)
                        InnerTubeClient.clearStreamCache()
                        dialog.dismiss()
                        onSignedIn?.invoke()
                        finishFragment()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        positive.isEnabled = true
                        FileLog.e("YtMusicLoginActivity cookie-paste failed", e)
                        errorView.text = "Verification failed. Check network/proxy and cookies."
                        errorView.visibility = View.VISIBLE
                    }
                }
            }
        }
        showDialog(dialog)
    }

    private fun applyThemeColors() {
        rootLayout.setBackgroundColor(getThemedColor(Theme.key_windowBackgroundWhite))
        bottomBar.setBackgroundColor(getThemedColor(Theme.key_windowBackgroundWhite))
        val bgColor = ColorUtils.setAlphaComponent(getThemedColor(Theme.key_windowBackgroundWhiteGrayText2), 24)
        val pressedColor = getThemedColor(Theme.key_listSelector)
        pasteCookiesButton.background = Theme.createSimpleSelectorRoundRectDrawable(dp(10f), bgColor, pressedColor)
        pasteCookiesButton.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlueText))
    }

    override fun getThemeDescriptions(): ArrayList<ThemeDescription> {
        val list = ArrayList<ThemeDescription>()
        val delegate = ThemeDescription.ThemeDescriptionDelegate {
            applyThemeColors()
        }
        list.add(ThemeDescription(rootLayout, ThemeDescription.FLAG_BACKGROUND, null, null, null, delegate, Theme.key_windowBackgroundWhite))
        list.add(ThemeDescription(actionBar, ThemeDescription.FLAG_BACKGROUND, null, null, null, null, Theme.key_actionBarDefault))
        list.add(ThemeDescription(actionBar, ThemeDescription.FLAG_AB_ITEMSCOLOR, null, null, null, null, Theme.key_actionBarDefaultIcon))
        list.add(ThemeDescription(actionBar, ThemeDescription.FLAG_AB_TITLECOLOR, null, null, null, null, Theme.key_actionBarDefaultTitle))
        list.add(ThemeDescription(actionBar, ThemeDescription.FLAG_AB_SELECTORCOLOR, null, null, null, null, Theme.key_actionBarDefaultSelector))
        return list
    }
}
