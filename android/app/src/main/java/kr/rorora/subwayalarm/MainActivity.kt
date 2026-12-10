package kr.rorora.subwayalarm

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.net.Uri
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject

/** 웹앱 화면(assets/www)을 띄우고, 위치 추적·알람은 AlarmService에 맡기는 화면 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private var pendingStart: Intent? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // https://appassets.androidplatform.net/assets/... 로 앱 내부 파일 제공 (보안 컨텍스트 유지)
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    loader.shouldInterceptRequest(request.url)

                // 앱 밖 링크(출처, 문의 등)는 외부 브라우저로
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (request.url.host == "appassets.androidplatform.net") return false
                    startActivity(Intent(Intent.ACTION_VIEW, request.url))
                    return true
                }
            }
            addJavascriptInterface(Bridge(), "Android")
        }
        setContentView(web)

        AlarmService.listener = { json ->
            runOnUiThread { web.evaluateJavascript("window.onNative && window.onNative($json)", null) }
        }
        web.loadUrl("https://appassets.androidplatform.net/assets/www/index.html")
        showOverLockScreen(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        showOverLockScreen(intent)
        if (AlarmService.alarming) web.evaluateJavascript("window.onNative && window.onNative({type:'alarm'})", null)
    }

    /** 알람 알림으로 열렸으면 잠금화면 위에 표시하고 화면을 켬 */
    private fun showOverLockScreen(i: Intent?) {
        if (Build.VERSION.SDK_INT >= 27) {
            val on = i?.getBooleanExtra(AlarmService.EXTRA_ALARM, false) == true && AlarmService.alarming
            setShowWhenLocked(on)
            setTurnScreenOn(on)
        }
    }

    override fun onDestroy() {
        AlarmService.listener = null   // 서비스는 계속 동작
        web.destroy()
        super.onDestroy()
    }

    // ---------- 권한 ----------
    private fun locationGranted() =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun neededPermissions(): Array<String> {
        val p = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) p += Manifest.permission.POST_NOTIFICATIONS
        return p.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.toTypedArray()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val i = pendingStart ?: return
        pendingStart = null
        if (locationGranted()) startForegroundService(i)
        else toWeb(JSONObject().put("type", "error").put("msg", "위치 권한이 거부되었습니다. 설정 > 애플리케이션 > 하차 알람 > 권한에서 허용하세요."))
    }

    private fun toWeb(json: JSONObject) =
        web.evaluateJavascript("window.onNative && window.onNative($json)", null)

    private fun service(action: String) =
        startService(Intent(this, AlarmService::class.java).setAction(action))

    /** 웹 화면에서 호출하는 함수들 (window.Android.*) */
    inner class Bridge {
        @JavascriptInterface
        fun start(lat: Double, lng: Double, radius: Double, timerMin: Double, name: String) = runOnUiThread {
            val i = Intent(this@MainActivity, AlarmService::class.java).setAction(AlarmService.ACTION_START)
                .putExtra("lat", lat).putExtra("lng", lng).putExtra("radius", radius)
                .putExtra("timerMin", timerMin).putExtra("name", name)
            val need = neededPermissions()
            if (need.isEmpty()) {
                startForegroundService(i)
            } else {
                pendingStart = i
                requestPermissions(need, 1)
            }
        }

        @JavascriptInterface fun stop() = runOnUiThread { service(AlarmService.ACTION_STOP) }
        @JavascriptInterface fun trigger() = runOnUiThread { service(AlarmService.ACTION_TRIGGER) }
        @JavascriptInterface fun alarmOff() = runOnUiThread { service(AlarmService.ACTION_OFF) }

        /** 안드로이드 14+: 잠금화면 위 전체화면 알람 권한 (직접 설치한 앱은 기본 꺼짐) */
        @JavascriptInterface
        fun fullScreenAllowed(): Boolean =
            Build.VERSION.SDK_INT < 34 || getSystemService(NotificationManager::class.java).canUseFullScreenIntent()

        @JavascriptInterface
        fun openFullScreenSettings() = runOnUiThread {
            if (Build.VERSION.SDK_INT >= 34)
                startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName")))
        }

        @JavascriptInterface
        fun state(): String = JSONObject()
            .put("running", AlarmService.running)
            .put("alarming", AlarmService.alarming)
            .toString()
    }
}
