package com.example.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.api.LiveGirlfriendMood
import com.example.data.api.LiveVoiceInteractionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Foreground Service keeping the Astryn AI — JARVIS / Aanya Real-Time Bidirectional Live Voice
 * session alive across app minimization, task removal, screen locking, and notification controls.
 *
 * Complies with Android 10–16 (`API 29..36`) `FOREGROUND_SERVICE_TYPE_MICROPHONE` and
 * `FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK` requirements:
 * - Verifies `RECORD_AUDIO` permission before promoting with `microphone|mediaPlayback`
 * - Uses `START_STICKY` + `stopWithTask="false"` while [JarvisBackgroundVoiceManager] is active
 * - Renews a `PARTIAL_WAKE_LOCK` cleanly so hands-free voice continues when screen is off
 * - Routes notification Mute/Unmute and Stop Jarvis actions directly to [JarvisBackgroundVoiceManager]
 *   so controls work reliably even when the Activity UI is closed
 */
class ZoyaForegroundService : Service() {

  inner class LocalBinder : Binder() {
    fun getService(): ZoyaForegroundService = this@ZoyaForegroundService
  }

  private val binder = LocalBinder()
  private var wakeLock: PowerManager.WakeLock? = null
  private var currentMoodName: String = LiveGirlfriendMood.NATKHAT.badge
  private var currentInteractionState: String = LiveVoiceInteractionState.LISTENING.badgeText
  private var isMuted: Boolean = false

  companion object {
    const val CHANNEL_ID = "astryn_zoya_live_voice_channel"
    const val NOTIFICATION_ID = 4409

    const val ACTION_START_OR_UPDATE = "com.example.service.action.START_OR_UPDATE_ZOYA_VOICE"
    const val ACTION_TOGGLE_MUTE = "com.example.service.action.TOGGLE_MUTE_ZOYA_VOICE"
    const val ACTION_STOP_SERVICE = "com.example.service.action.STOP_ZOYA_VOICE"
    const val ACTION_OPEN_ACTIVE_VOICE = "com.example.service.action.OPEN_ACTIVE_VOICE"

    const val EXTRA_MOOD_NAME = "extra_mood_name"
    const val EXTRA_STATUS_TEXT = "extra_status_text"
    const val EXTRA_IS_MUTED = "extra_is_muted"

    private val _isRunningFlow = MutableStateFlow(false)
    val isRunningFlow: StateFlow<Boolean> = _isRunningFlow.asStateFlow()

    @Volatile var onNotificationToggleMute: (() -> Unit)? = null
    @Volatile var onNotificationEndCall: (() -> Unit)? = null

    /**
     * Starts or updates the [ZoyaForegroundService] safely when `RECORD_AUDIO` permission is granted.
     */
    fun startOrUpdate(
      context: Context,
      mood: LiveGirlfriendMood,
      statusText: String,
      isMuted: Boolean,
    ) {
      val hasAudioPerm =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
          PackageManager.PERMISSION_GRANTED
      if (!hasAudioPerm) {
        // Android 14+ prohibits starting a microphone foreground service without RECORD_AUDIO
        return
      }

      val intent =
        Intent(context, ZoyaForegroundService::class.java).apply {
          action = ACTION_START_OR_UPDATE
          putExtra(EXTRA_MOOD_NAME, mood.badge)
          putExtra(EXTRA_STATUS_TEXT, statusText)
          putExtra(EXTRA_IS_MUTED, isMuted)
        }
      try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          context.startForegroundService(intent)
        } else {
          context.startService(intent)
        }
      } catch (_: Exception) {
        try {
          context.startService(intent)
        } catch (_: Exception) {}
      }
    }

    /**
     * Stops the [ZoyaForegroundService] cleanly.
     */
    fun stop(context: Context) {
      try {
        val intent = Intent(context, ZoyaForegroundService::class.java)
        context.stopService(intent)
      } catch (_: Exception) {}
      _isRunningFlow.value = false
    }
  }

  override fun onCreate() {
    super.onCreate()
    createNotificationChannelIfNeeded()
  }

  override fun onBind(intent: Intent?): IBinder = binder

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_STOP_SERVICE -> {
        onNotificationEndCall?.invoke()
        JarvisBackgroundVoiceManager.stopSession(applicationContext)
        stopSelfCleanly()
        return START_NOT_STICKY
      }

      ACTION_TOGGLE_MUTE -> {
        if (onNotificationToggleMute != null) {
          onNotificationToggleMute?.invoke()
          isMuted = JarvisBackgroundVoiceManager.stateFlow.value.isMuted
        } else {
          isMuted = JarvisBackgroundVoiceManager.toggleMute(applicationContext)
        }
        val notification = buildNotification(currentMoodName, currentInteractionState, isMuted)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.notify(NOTIFICATION_ID, notification)
        return if (JarvisBackgroundVoiceManager.stateFlow.value.isActive) START_STICKY else START_NOT_STICKY
      }

      else -> {
        // Avoid zombie foreground service + WakeLock after process death when no active session exists
        if (intent == null && !JarvisBackgroundVoiceManager.stateFlow.value.isActive) {
          stopSelfCleanly()
          return START_NOT_STICKY
        }

        currentMoodName =
          intent?.getStringExtra(EXTRA_MOOD_NAME)
            ?: JarvisBackgroundVoiceManager.stateFlow.value.selectedMood.badge
        currentInteractionState =
          intent?.getStringExtra(EXTRA_STATUS_TEXT)
            ?: JarvisBackgroundVoiceManager.stateFlow.value.statusBadgeText
        isMuted =
          intent?.getBooleanExtra(EXTRA_IS_MUTED, JarvisBackgroundVoiceManager.stateFlow.value.isMuted)
            ?: JarvisBackgroundVoiceManager.stateFlow.value.isMuted

        val hasAudioPerm =
          ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasAudioPerm) {
          stopSelfCleanly()
          return START_NOT_STICKY
        }

        val notification = buildNotification(currentMoodName, currentInteractionState, isMuted)
        try {
          val fgsType =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
              ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else {
              0
            }
          try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
          } catch (_: Exception) {
            val fallbackType =
              if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
              } else {
                0
              }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fallbackType)
          }
          _isRunningFlow.value = true
          acquireOrRenewWakeLock()
        } catch (_: Exception) {
          stopSelfCleanly()
          return START_NOT_STICKY
        }
      }
    }
    return if (JarvisBackgroundVoiceManager.stateFlow.value.isActive) START_STICKY else START_NOT_STICKY
  }

  /**
   * When the user closes / swipes away the app from Recents, keep the Foreground Service and
   * [JarvisBackgroundVoiceManager] running in the background until explicitly stopped from
   * the Main Screen or notification.
   */
  override fun onTaskRemoved(rootIntent: Intent?) {
    if (!JarvisBackgroundVoiceManager.stateFlow.value.isActive) {
      stopSelfCleanly()
    } else {
      acquireOrRenewWakeLock()
    }
    super.onTaskRemoved(rootIntent)
  }

  private fun acquireOrRenewWakeLock() {
    try {
      val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
      val existing = wakeLock
      if (existing != null) {
        existing.acquire(60 * 60 * 1000L) // Refresh rolling 60-minute wake window
        return
      }
      wakeLock =
        pm.newWakeLock(
          PowerManager.PARTIAL_WAKE_LOCK,
          "AstrynAI:JarvisLiveVoiceWakeLock",
        ).apply {
          setReferenceCounted(false)
          acquire(60 * 60 * 1000L)
        }
    } catch (_: Exception) {}
  }

  private fun releaseWakeLock() {
    try {
      val wl = wakeLock
      wakeLock = null
      if (wl != null && wl.isHeld) {
        wl.release()
      }
    } catch (_: Exception) {}
  }

  private fun stopSelfCleanly() {
    releaseWakeLock()
    _isRunningFlow.value = false
    try {
      ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    } catch (_: Exception) {}
    try {
      stopSelf()
    } catch (_: Exception) {}
  }

  override fun onDestroy() {
    releaseWakeLock()
    _isRunningFlow.value = false
    super.onDestroy()
  }

  private fun createNotificationChannelIfNeeded() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
      val existing = nm.getNotificationChannel(CHANNEL_ID)
      if (existing == null) {
        val channel =
          NotificationChannel(
            CHANNEL_ID,
            "Astryn AI JARVIS Live Voice",
            NotificationManager.IMPORTANCE_LOW,
          ).apply {
            description = "Active background hands-free voice session with Astryn JARVIS"
            setShowBadge(false)
          }
        nm.createNotificationChannel(channel)
      }
    }
  }

  private fun buildNotification(
    moodBadge: String,
    statusText: String,
    muted: Boolean,
  ): Notification {
    val openAppIntent =
      Intent(this, MainActivity::class.java).apply {
        action = ACTION_OPEN_ACTIVE_VOICE
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
      }
    val openPendingIntent =
      PendingIntent.getActivity(
        this,
        201,
        openAppIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    val muteIntent =
      Intent(this, ZoyaForegroundService::class.java).apply {
        action = ACTION_TOGGLE_MUTE
      }
    val mutePendingIntent =
      PendingIntent.getService(
        this,
        202,
        muteIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    val stopIntent =
      Intent(this, ZoyaForegroundService::class.java).apply {
        action = ACTION_STOP_SERVICE
      }
    val stopPendingIntent =
      PendingIntent.getService(
        this,
        203,
        stopIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    val subtitle =
      if (muted) "Mic Muted • Tap to open Main Screen"
      else "$statusText in background • $moodBadge"

    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(R.drawable.ic_astryn_notif)
      .setContentTitle("Astryn JARVIS • Live Voice Active")
      .setContentText(subtitle)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setCategory(NotificationCompat.CATEGORY_CALL)
      .setPriority(NotificationCompat.PRIORITY_LOW)
      .setContentIntent(openPendingIntent)
      .addAction(
        0,
        if (muted) "Unmute" else "Mute",
        mutePendingIntent,
      )
      .addAction(
        0,
        "Stop Jarvis",
        stopPendingIntent,
      )
      .build()
  }
}
