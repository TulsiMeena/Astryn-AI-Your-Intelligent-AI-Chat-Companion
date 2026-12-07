package com.example.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.ui.widget.AstrynGlassWidgetProvider

/**
 * Dispatches an advanced, rich one-time welcome notification from Astryn AI when a user opens
 * the app. Persisted in [android.content.SharedPreferences] so it is delivered strictly ONCE
 * per installation ("ek bar hi aana chahie") without ever spamming the user on subsequent opens.
 */
object AstrynWelcomeNotificationManager {
  private const val PREFS_NAME = "astryn_welcome_notification_prefs"
  private const val KEY_WELCOME_SHOWN = "has_shown_welcome_notification_v1"

  const val WELCOME_CHANNEL_ID = "astryn_ai_welcome_channel_v1"
  const val WELCOME_NOTIFICATION_ID = 4410

  /**
   * Returns `true` if the one-time welcome notification has already been delivered successfully.
   */
  fun hasAlreadyShownWelcomeNotification(context: Context): Boolean {
    return try {
      val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      prefs.getBoolean(KEY_WELCOME_SHOWN, false)
    } catch (_: Exception) {
      false
    }
  }

  /**
   * Returns `true` if the app currently holds permission to post notifications.
   */
  fun hasNotificationPermission(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
    return ContextCompat.checkSelfPermission(
      context,
      Manifest.permission.POST_NOTIFICATIONS,
    ) == PackageManager.PERMISSION_GRANTED
  }

  /**
   * Shows the advance-level Astryn AI Welcome Notification strictly ONCE.
   *
   * Returns `true` if the notification was dispatched right now, or `false` if it was already
   * shown earlier or notification permission has not been granted yet.
   */
  fun showOneTimeWelcomeNotificationIfNeeded(
    context: Context,
    userDisplayName: String? = null,
  ): Boolean {
    val appCtx = context.applicationContext
    if (hasAlreadyShownWelcomeNotification(appCtx)) return false
    if (!hasNotificationPermission(appCtx)) return false

    return try {
      createWelcomeChannelIfNeeded(appCtx)

      val cleanName =
        userDisplayName
          ?.trim()
          ?.substringBefore(" ")
          ?.takeIf { it.isNotBlank() && !it.equals("Guest", ignoreCase = true) }

      val titleText =
        if (cleanName != null) {
          "Welcome $cleanName • Astryn AI Online"
        } else {
          "Astryn AI • JARVIS Core Online"
        }

      val shortSummary =
        "Hands-Free JARVIS Voice-to-Voice & Smart Gemini AI ready hain — har jagah aapke saath!"

      val expandedBody =
        buildString {
          if (cleanName != null) {
            append("Namaste $cleanName! ")
          } else {
            append("Welcome to Astryn AI! ")
          }
          append(
            "Founder Amit Meena ke dwara banaya gaya aapka personal JARVIS Voice-to-Voice assistant ab active hai. "
          )
          append(
            "App band ho ya screen off, JARVIS har jagah aapki baat sun kar smart Hindi/English mein jawab dega. "
          )
          append("Main Screen se aap ise kabhi bhi control ya stop kar sakte hain.")
        }

      val openHomeIntent =
        Intent(appCtx, MainActivity::class.java).apply {
          action = ZoyaForegroundService.ACTION_OPEN_ACTIVE_VOICE
          flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
      val openHomePendingIntent =
        PendingIntent.getActivity(
          appCtx,
          4101,
          openHomeIntent,
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

      val openVoiceIntent =
        Intent(appCtx, MainActivity::class.java).apply {
          action = AstrynGlassWidgetProvider.ACTION_OPEN_LIVE_VOICE
          flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
      val openVoicePendingIntent =
        PendingIntent.getActivity(
          appCtx,
          4102,
          openVoiceIntent,
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

      val largeIconBitmap =
        runCatching {
          BitmapFactory.decodeResource(appCtx.resources, R.mipmap.ic_launcher)
        }.getOrNull()

      val builder =
        NotificationCompat.Builder(appCtx, WELCOME_CHANNEL_ID)
          .setSmallIcon(R.drawable.ic_astryn_notif)
          .setContentTitle(titleText)
          .setContentText(shortSummary)
          .setSubText("Astryn AI • by Amit Meena")
          .setColor(Color.parseColor("#00F2FE"))
          .setStyle(
            NotificationCompat.BigTextStyle()
              .setBigContentTitle(titleText)
              .bigText(expandedBody)
              .setSummaryText("Astryn AI • JARVIS 24/7 Assistant")
          )
          .setPriority(NotificationCompat.PRIORITY_HIGH)
          .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
          .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
          .setDefaults(NotificationCompat.DEFAULT_ALL)
          .setAutoCancel(true)
          .setOnlyAlertOnce(true)
          .setContentIntent(openHomePendingIntent)
          .addAction(0, "Talk to JARVIS", openVoicePendingIntent)
          .addAction(0, "Open Astryn AI", openHomePendingIntent)

      if (largeIconBitmap != null) {
        builder.setLargeIcon(largeIconBitmap)
      }

      NotificationManagerCompat.from(appCtx).notify(WELCOME_NOTIFICATION_ID, builder.build())

      // Persist strictly after notify() succeeds so it never repeats on future opens
      appCtx
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
        .putBoolean(KEY_WELCOME_SHOWN, true)
        .apply()
      true
    } catch (_: SecurityException) {
      false
    } catch (_: Exception) {
      false
    }
  }

  private fun createWelcomeChannelIfNeeded(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
      if (nm.getNotificationChannel(WELCOME_CHANNEL_ID) == null) {
        val channel =
          NotificationChannel(
            WELCOME_CHANNEL_ID,
            "Astryn AI Welcome & Highlights",
            NotificationManager.IMPORTANCE_HIGH,
          ).apply {
            description = "One-time futuristic welcome notification when opening Astryn AI"
            enableLights(true)
            lightColor = Color.parseColor("#00F2FE")
            enableVibration(true)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
          }
        nm.createNotificationChannel(channel)
      }
    }
  }
}
