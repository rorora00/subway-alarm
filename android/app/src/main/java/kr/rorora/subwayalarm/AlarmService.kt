package kr.rorora.subwayalarm

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 화면이 꺼져도 동작하는 하차 알람 서비스.
 * 위치 추적(포그라운드 서비스) → 목적지 반경 진입 또는 백업 타이머 만료 시
 * 진동·알람음을 [진동 끄기] 전까지 반복하고 잠금화면 위로 알람 화면을 띄움.
 */
class AlarmService : Service(), LocationListener {

    companion object {
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val ACTION_TRIGGER = "trigger"
        const val ACTION_TIMER = "timer"
        const val ACTION_OFF = "off"
        const val EXTRA_ALARM = "alarm"
        private const val CH_TRACK = "track"
        private const val CH_ALARM = "alarm"
        private const val NOTI_ID = 1

        @Volatile var running = false
        @Volatile var alarming = false

        /** 화면(WebView)으로 보낼 메시지. MainActivity가 열려 있을 때만 설정됨 */
        @Volatile var listener: ((String) -> Unit)? = null
        private fun send(json: JSONObject) { listener?.invoke(json.toString()) }
    }

    private lateinit var lm: LocationManager
    private var destLat = 0.0
    private var destLng = 0.0
    private var radius = 800.0
    private var destName = ""
    private var vibrator: Vibrator? = null
    private var ringtone: Ringtone? = null
    private var wake: PowerManager.WakeLock? = null
    private var screenWake: PowerManager.WakeLock? = null
    private var lastNotify = 0L

    private val alarmAttrs: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        lm = getSystemService(LocationManager::class.java)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_TRACK, "추적 중 표시", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_ALARM, "도착 알람", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null)          // 소리·진동은 서비스가 직접 반복
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start(intent)
            ACTION_TRIGGER -> alarm()
            ACTION_TIMER -> if (running) alarm()
            ACTION_STOP -> { stopAll(); send(JSONObject().put("type", "stopped")) }
            ACTION_OFF -> { stopAll(); send(JSONObject().put("type", "off")) }
        }
        if (!running && !alarming) stopSelf()
        return START_NOT_STICKY
    }

    private fun start(i: Intent) {
        destLat = i.getDoubleExtra("lat", 0.0)
        destLng = i.getDoubleExtra("lng", 0.0)
        radius = i.getDoubleExtra("radius", 800.0)
        destName = i.getStringExtra("name") ?: "목적지"
        val timerMin = i.getDoubleExtra("timerMin", 0.0)

        stopSound()
        alarming = false
        running = true
        goForeground(trackNotification("$destName 까지 위치 확인 중…"))

        try {
            lm.removeUpdates(this)
            var any = false
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 3000L, 0f, this, Looper.getMainLooper()); any = true
            }
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000L, 0f, this, Looper.getMainLooper()); any = true
            }
            if (!any && timerMin <= 0) {
                fail("휴대폰 위치(GPS)가 꺼져 있습니다. 설정에서 위치를 켜세요."); return
            }
        } catch (e: SecurityException) {
            fail("위치 권한이 필요합니다."); return
        }

        cancelTimer()
        if (timerMin > 0) {
            val am = getSystemService(AlarmManager::class.java)
            val at = SystemClock.elapsedRealtime() + (timerMin * 60_000).toLong()
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms())
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, timerIntent())
            else
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, timerIntent())
        }
    }

    override fun onLocationChanged(loc: Location) {
        if (!running || alarming) return
        val d = haversine(loc.latitude, loc.longitude, destLat, destLng)
        send(JSONObject().put("type", "pos").put("lat", loc.latitude).put("lng", loc.longitude).put("acc", loc.accuracy.toDouble()))
        val now = SystemClock.elapsedRealtime()
        if (now - lastNotify > 5000) {
            lastNotify = now
            getSystemService(NotificationManager::class.java).notify(NOTI_ID, trackNotification("$destName 까지 ${fmt(d)}"))
        }
        if (d <= radius) alarm()
    }

    // 구형 안드로이드는 아래 메서드가 기본 구현 없이 호출되므로 직접 선언
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}
    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

    private fun alarm() {
        if (alarming) return
        alarming = true
        running = false
        lm.removeUpdates(this)
        cancelTimer()

        goForeground(alarmNotification())

        val v = if (Build.VERSION.SDK_INT >= 31) getSystemService(VibratorManager::class.java).defaultVibrator
                else @Suppress("DEPRECATION") getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        vibrator = v
        // 3초 패턴을 끌 때까지 무한 반복 (repeat index 0)
        @Suppress("DEPRECATION")
        v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 800, 300, 800, 300, 800, 600), 0), alarmAttrs)

        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        ringtone = uri?.let { RingtoneManager.getRingtone(this, it) }?.apply {
            audioAttributes = alarmAttrs
            if (Build.VERSION.SDK_INT >= 28) isLooping = true
            play()
        }

        val pm = getSystemService(PowerManager::class.java)
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "subwayalarm:ring")
            .apply { acquire(30 * 60 * 1000L) }  // 최대 30분 울림
        // 꺼진 화면을 직접 켬 (전체화면 알람이 막힌 기기 대비)
        @Suppress("DEPRECATION")
        screenWake = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "subwayalarm:screen")
            .apply { acquire(60 * 1000L) }

        send(JSONObject().put("type", "alarm"))
    }

    private fun fail(msg: String) {
        stopAll()
        send(JSONObject().put("type", "error").put("msg", msg))
    }

    private fun stopSound() {
        vibrator?.cancel(); vibrator = null
        ringtone?.stop(); ringtone = null
        wake?.let { if (it.isHeld) it.release() }; wake = null
        screenWake?.let { if (it.isHeld) it.release() }; screenWake = null
    }

    private fun stopAll() {
        running = false
        alarming = false
        lm.removeUpdates(this)
        cancelTimer()
        stopSound()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        alarming = false
        lm.removeUpdates(this)
        stopSound()
        super.onDestroy()
    }

    // ---------- 알림 ----------
    private fun goForeground(n: Notification) {
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTI_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        else startForeground(NOTI_ID, n)
    }

    private fun openApp(alarm: Boolean): PendingIntent = PendingIntent.getActivity(
        this, if (alarm) 2 else 1,
        Intent(this, MainActivity::class.java).putExtra(EXTRA_ALARM, alarm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun serviceIntent(action: String, code: Int): PendingIntent = PendingIntent.getService(
        this, code, Intent(this, AlarmService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun timerIntent() = serviceIntent(ACTION_TIMER, 10)

    private fun cancelTimer() = getSystemService(AlarmManager::class.java).cancel(timerIntent())

    private fun trackNotification(text: String): Notification =
        NotificationCompat.Builder(this, CH_TRACK)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("하차 알람 추적 중")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp(false))
            .addAction(0, "중지", serviceIntent(ACTION_STOP, 11))
            .build()

    private fun alarmNotification(): Notification =
        NotificationCompat.Builder(this, CH_ALARM)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("곧 도착합니다!")
            .setContentText(destName)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setFullScreenIntent(openApp(true), true)
            .setContentIntent(openApp(true))
            .addAction(0, "진동 끄기", serviceIntent(ACTION_OFF, 12))
            .build()

    // ---------- 거리 ----------
    private fun haversine(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val a = sin(dLat / 2).pow(2) + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLng / 2).pow(2)
        return 2 * r * asin(sqrt(a))
    }

    private fun fmt(m: Double) = if (m >= 1000) "%.1fkm".format(m / 1000) else "${m.toInt()}m"
}
