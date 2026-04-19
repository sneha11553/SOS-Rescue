package com.example.sosrescue

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.*
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.*
import kotlinx.coroutines.*

class LiveTrackingService : Service() {

    private lateinit var fusedClient: FusedLocationProviderClient
    private lateinit var locationCallback: LocationCallback
    private lateinit var wakeLock: PowerManager.WakeLock



    private val ioScope   = CoroutineScope(Dispatchers.IO   + SupervisorJob())
    private val mainScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    // BroadcastReceiver to handle 5-min SMS alarm (works in locked + unlocked state)
    private val smsAlarmReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!sosActive) return
            if (LocationState.isReady) {
                val contacts = loadContacts(context)
                if (contacts.isNotEmpty()) {
                    SmsHelper.sendLocationUpdate(
                        context, contacts, isFirst = false,
                        onSuccess = { updateNotif("📍 Location update sent!") }
                    )
                }
            }
            // Re-schedule next alarm (chained alarms survive screen lock)
            scheduleSmsAlarm(context)
        }
    }

    companion object {
        const val CHANNEL_ID       = "sos_tracking_channel"
        const val NOTIF_ID         = 1001
        const val ACTION_STOP      = "ACTION_STOP_SOS"
        const val SMS_ALARM_ACTION = "com.example.sosrescue.SMS_LOCATION_ALARM"
        const val SMS_INTERVAL_MS  = 5 * 60 * 1000L   // 5 minutes

        @Volatile var sosActive        = false
        @Volatile var isRunning        = false
        @Volatile var pendingCallPhone = ""

        fun startTracking(context: Context) {
            sosActive        = true
            isRunning        = false
            pendingCallPhone = ""
            context.getSharedPreferences("sos_state", Context.MODE_PRIVATE)
                .edit().putBoolean("sos_active", true).apply()
            context.startForegroundService(Intent(context, LiveTrackingService::class.java))
        }

        fun stopTracking(context: Context) {
            sosActive        = false
            isRunning        = false
            pendingCallPhone = ""
            context.getSharedPreferences("sos_state", Context.MODE_PRIVATE)
                .edit().putBoolean("sos_active", false).apply()
            cancelSmsAlarm(context)
            context.startService(
                Intent(context, LiveTrackingService::class.java).apply { action = ACTION_STOP }
            )
        }

        fun scheduleSmsAlarm(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = smsAlarmPendingIntent(context)
            val triggerAt = System.currentTimeMillis() + SMS_INTERVAL_MS
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && am.canScheduleExactAlarms()) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                }
            } catch (_: Exception) {
                am.set(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
        }

        fun cancelSmsAlarm(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(smsAlarmPendingIntent(context))
        }

        private fun smsAlarmPendingIntent(context: Context): PendingIntent {
            val intent = Intent(SMS_ALARM_ACTION).setPackage(context.packageName)
            return PendingIntent.getBroadcast(
                context, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onCreate() {
        super.onCreate()
        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        createNotificationChannel()
        // Register SMS alarm receiver
        val filter = IntentFilter(SMS_ALARM_ACTION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(smsAlarmReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(smsAlarmReceiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP || !sosActive) {
            sosActive = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (isRunning) return START_NOT_STICKY
        isRunning = true

        // Acquire partial wake lock — keeps CPU alive when screen is off
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SOS::WakeLock")
        wakeLock.acquire(60 * 60 * 1000L)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val hasFineLocation = ContextCompat.checkSelfPermission(
                    this, Manifest.permission.ACCESS_FINE_LOCATION
                ) == PackageManager.PERMISSION_GRANTED
                if (hasFineLocation) {
                    startForeground(NOTIF_ID, buildNotification("SOS Active"),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
                } else {
                    startForeground(NOTIF_ID, buildNotification("SOS Active"),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                }
            } else {
                startForeground(NOTIF_ID, buildNotification("SOS Active"))
            }
        } catch (_: Exception) {
            startForeground(NOTIF_ID, buildNotification("SOS Active"))
        }

        startLocationUpdates()
        startSmsSender()
        startAutoCall()   // place the call (no status tracking)
        return START_STICKY
    }

    // ── Location updates ──────────────────────────────────
    // Bound to a background HandlerThread so updates keep firing when screen is off
    private fun startLocationUpdates() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED) return
        try {
            val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 10_000L)
                .setMinUpdateIntervalMillis(5_000L)
                .setWaitForAccurateLocation(false)
                .build()

            locationCallback = object : LocationCallback() {
                override fun onLocationResult(r: LocationResult) {
                    r.lastLocation?.let {
                        LocationState.latitude  = it.latitude
                        LocationState.longitude = it.longitude
                        LocationState.isReady   = true
                        LocationState.save(this@LiveTrackingService)
                    }
                }
            }

            // Use a dedicated HandlerThread — avoids Looper.getMainLooper() which
            // can be throttled when the screen is off
            val locThread = HandlerThread("SOS-Location").also { it.start() }
            // Permission already checked above, but wrap in try/catch
            // to handle SecurityException if user revokes permission mid-session
            try {
                fusedClient.requestLocationUpdates(request, locationCallback, locThread.looper)
            } catch (e: SecurityException) {
                // Location permission was revoked — stop service gracefully
                stopSelf(); return
            }

            // Seed immediately from last known location
            val lm = getSystemService(LOCATION_SERVICE) as android.location.LocationManager
            listOf(
                android.location.LocationManager.GPS_PROVIDER,
                android.location.LocationManager.NETWORK_PROVIDER
            ).forEach { p ->
                try {
                    lm.getLastKnownLocation(p)?.let {
                        if (!LocationState.isReady) {
                            LocationState.latitude  = it.latitude
                            LocationState.longitude = it.longitude
                            LocationState.isReady   = true
                            LocationState.save(this)
                        }
                    }
                } catch (_: SecurityException) {
                    // Location permission revoked — skip last known location
                } catch (_: Exception) { }
            }
        } catch (_: Exception) { }
    }

    // ── SMS sender ────────────────────────────────────────
    // First SMS sent immediately (waits up to 10s for GPS fix, then retries faster).
    // All subsequent SMSes driven by AlarmManager so they fire reliably
    // in both locked and unlocked states (Timer does NOT survive screen lock).
    @SuppressLint("MissingPermission")
    private fun startSmsSender() {
        val contacts = loadContacts(this)
        if (contacts.isEmpty()) return

        ioScope.launch {
            // Seed LocationState immediately from fused last location (sub-second)
            if (!LocationState.isReady) {
                try {
                    val latch = java.util.concurrent.CountDownLatch(1)
                    fusedClient.lastLocation.addOnCompleteListener { task ->
                        task.result?.let { loc ->
                            if (!LocationState.isReady) {
                                LocationState.latitude  = loc.latitude
                                LocationState.longitude = loc.longitude
                                LocationState.isReady   = true
                                LocationState.save(this@LiveTrackingService)
                            }
                        }
                        latch.countDown()
                    }
                    // Wait at most 2s for fused last location
                    latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
                } catch (_: Exception) { }
            }

            // Wait for GPS fix (max 10s, check every 500ms for faster response)
            var waited = 0
            while (!LocationState.isReady && waited < 20 && isActive && sosActive) {
                delay(500L); waited++
            }

            // Send first location SMS as soon as location is ready
            if (LocationState.isReady && sosActive) {
                SmsHelper.sendLocationUpdate(
                    this@LiveTrackingService, contacts, isFirst = true,
                    onSuccess = { updateNotif("📍 Location sent!") }
                )
            } else if (sosActive) {
                // Location still not ready — send SOS without location, retry location shortly
                SmsHelper.sendSosAlert(
                    this@LiveTrackingService, contacts,
                    onSuccess = { updateNotif("🆘 SOS sent (location pending)") }
                )
                // Keep retrying every 5s until location arrives (max 60s total)
                var retries = 0
                while (!LocationState.isReady && retries < 12 && isActive && sosActive) {
                    delay(5_000L); retries++
                }
                if (LocationState.isReady && sosActive) {
                    SmsHelper.sendLocationUpdate(
                        this@LiveTrackingService, contacts, isFirst = true,
                        onSuccess = { updateNotif("📍 Location sent!") }
                    )
                }
            }

            // Schedule AlarmManager (reliable in Doze mode)
            if (sosActive) scheduleSmsAlarm(this@LiveTrackingService)

            // ALSO run a coroutine loop as fallback for devices that restrict alarms
            var count = 2
            while (isActive && sosActive) {
                delay(5 * 60 * 1000L)
                if (!sosActive) break
                if (LocationState.isReady) {
                    SmsHelper.sendLocationUpdate(
                        this@LiveTrackingService, contacts, isFirst = false,
                        onSuccess = { updateNotif("📍 Location update #$count sent!") }
                    )
                    count++
                }
            }
        }
    }

    // ── Auto Call — dials the first contact after a 10s countdown ────
    private fun startAutoCall() {
        val contacts = loadContacts(this)
        if (contacts.isEmpty()) return

        val contact = contacts[0]

        mainScope.launch {
            // 10s delay before calling (gives user time to cancel SOS if accidental)
            for (i in 10 downTo 1) {
                if (!sosActive) return@launch
                delay(1_000L)
            }
            if (!sosActive) return@launch
            pendingCallPhone = contact.phone
        }
    }

    private fun updateNotif(text: String) {
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SOS ACTIVE")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true).build()

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, "SOS Tracking",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            enableVibration(false)          // stop buzzing on every notification update
            setSound(null, null)            // no sound on updates either
        }
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (sosActive)
            startForegroundService(Intent(applicationContext, LiveTrackingService::class.java))
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        cancelSmsAlarm(this)
        try { unregisterReceiver(smsAlarmReceiver) } catch (_: Exception) { }
        if (::wakeLock.isInitialized && wakeLock.isHeld) wakeLock.release()
        ioScope.cancel()
        mainScope.cancel()
        if (::locationCallback.isInitialized)
            fusedClient.removeLocationUpdates(locationCallback)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}