package com.linkcrm.tracker

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Bundle
import android.print.PrintManager
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class WorkspaceActivity : ComponentActivity() {
    private lateinit var web: WebView
    private lateinit var repository: TrackerRepository
    private lateinit var gateway: Uri
    private var lastSession: String? = null
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            lifecycleScope.launch { repository.handleReconnectIfPendingEnd() }
        }
    }
    private var upload: ValueCallback<Array<Uri>>? = null
    private var locationPrompt: Pair<String, GeolocationPermissions.Callback>? = null
    private var pendingDownload: ByteArray? = null
    private var workspaceActionsFallback: String? = null

    private val chooseFiles = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        upload?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data))
        upload = null
    }

    private val locationPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        locationPrompt?.let { (origin, callback) -> callback.invoke(origin, grants.values.any { it }, false) }
        locationPrompt = null
    }

    private val saveDownload = registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val bytes = pendingDownload
        pendingDownload = null
        if (uri != null && bytes != null) lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    requireNotNull(contentResolver.openOutputStream(uri)).use { it.write(bytes) }
                }.isSuccess
            }
            if (!saved) notifyUser("Could not save the download.")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repository = TrackerRepository.getInstance(this)
        gateway = Uri.parse(repository.uiState.value.serverUrl)
        lastSession = repository.api.sessionCookie()

        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.setSupportMultipleWindows(false)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
            webViewClient = workspaceClient()
            webChromeClient = workspaceChrome()
            setDownloadListener { url, _, _, _, _ ->
                val target = Uri.parse(url.removePrefix("blob:"))
                if (isGateway(Uri.parse(this.url.orEmpty())) && isGateway(target)) {
                    evaluateJavascript("window.linkCrmDownload?.(" + JSONObject.quote(url) + ")", null)
                }
            }
        }

        val toolbar = LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(ImageView(context).apply {
                setImageResource(R.drawable.linkcrm_logo)
                contentDescription = "LinkCRM"
            }, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginStart = dp(12) })
            addView(Button(context).apply {
                text = "Field tracker"
                setOnClickListener { startActivity(Intent(context, MainActivity::class.java)) }
            })
            addView(Button(context).apply {
                text = "Refresh"
                setOnClickListener {
                    if (isGateway(Uri.parse(web.url.orEmpty()))) web.reload()
                    else web.loadUrl(gateway.toString())
                }
            })
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(toolbar)
            addView(web, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
            val padding = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(padding.left, padding.top, padding.right, padding.bottom)
            insets
        }
        setContentView(content)
        installWorkspaceActions()
        if (savedInstanceState?.getString("gateway") != gateway.toString() ||
            web.restoreState(requireNotNull(savedInstanceState)) == null
        ) {
            web.loadUrl(gateway.toString())
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else finish()
            }
        })
    }

    override fun onStart() {
        super.onStart()
        runCatching { connectivity?.registerDefaultNetworkCallback(networkCallback) }
    }

    override fun onStop() {
        runCatching { connectivity?.unregisterNetworkCallback(networkCallback) }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        val selectedGateway = Uri.parse(repository.uiState.value.serverUrl)
        if (selectedGateway != gateway) {
            recreate()
            return
        }
        val session = repository.api.sessionCookie()
        if (session != lastSession && isGateway(Uri.parse(web.url.orEmpty()))) web.reload()
        web.onResume()
    }

    override fun onPause() {
        lastSession = repository.api.sessionCookie()
        CookieManager.getInstance().flush()
        web.onPause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("gateway", gateway.toString())
        web.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        upload?.onReceiveValue(null)
        upload = null
        (web.parent as? LinearLayout)?.removeView(web)
        web.destroy()
        super.onDestroy()
    }

    private fun workspaceClient() = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (!request.isForMainFrame || isGateway(request.url)) return false
            if (request.url.scheme in listOf("https", "http", "mailto", "tel", "sms", "whatsapp")) {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, request.url)) }
                    .onFailure { notifyUser("No app can open this link.") }
            }
            return true
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) notifyUser("Could not reach the CRM. Tap Refresh to try again.")
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (isGateway(Uri.parse(url))) {
                CookieManager.getInstance().flush()
                workspaceActionsFallback?.let { view.evaluateJavascript(it, null) }
            }
        }
    }

    private fun workspaceChrome() = object : WebChromeClient() {
        override fun onShowFileChooser(
            view: WebView,
            callback: ValueCallback<Array<Uri>>,
            params: FileChooserParams
        ): Boolean {
            if (!isGateway(Uri.parse(view.url.orEmpty()))) return false
            upload?.onReceiveValue(null)
            upload = callback
            runCatching { chooseFiles.launch(params.createIntent()) }.onFailure {
                callback.onReceiveValue(null)
                upload = null
                notifyUser("No file picker is available.")
            }
            return true
        }

        override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
            if (!isGateway(Uri.parse(origin)) || locationPrompt != null) {
                callback.invoke(origin, false, false)
            } else if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            ) {
                callback.invoke(origin, true, false)
            } else {
                locationPrompt = origin to callback
                locationPermission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            }
        }
    }

    private fun installWorkspaceActions() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        WebViewCompat.addWebMessageListener(web, "LinkCrmActions", setOf(gateway.toString())) { _, message, origin, mainFrame, _ ->
            if (!mainFrame || !isGateway(origin)) return@addWebMessageListener
            val body = message.data ?: return@addWebMessageListener
            if (body.length > 29_000_000) return@addWebMessageListener
            val action = runCatching { JSONObject(body) }.getOrNull() ?: return@addWebMessageListener
            when (action.optString("action")) {
                "print" -> {
                    val manager = getSystemService(PrintManager::class.java)
                    manager?.print("LinkCRM", web.createPrintDocumentAdapter("LinkCRM"), null)
                }
                "download" -> if (pendingDownload == null) {
                    val bytes = runCatching { Base64.decode(action.getString("data"), Base64.DEFAULT) }.getOrNull()
                    if (bytes != null && bytes.size <= 20 * 1024 * 1024) {
                        pendingDownload = bytes
                        val name = action.optString("name", "LinkCRM-download").substringAfterLast('/').take(160)
                        saveDownload.launch(name.ifBlank { "LinkCRM-download" })
                    }
                }
                "error" -> notifyUser("Could not download the file. Downloads are limited to 20 MB.")
            }
        }
        val script = assets.open("workspace-actions.js").bufferedReader().use { it.readText() }
        val origins = setOf(gateway.toString())
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(web, script, origins)
        } else {
            workspaceActionsFallback = script
        }
    }

    private fun isGateway(uri: Uri) = uri.scheme == "https" &&
        uri.host.equals(gateway.host, ignoreCase = true) && uri.userInfo == null &&
        (if (uri.port == -1) 443 else uri.port) == (if (gateway.port == -1) 443 else gateway.port)

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun notifyUser(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
}
