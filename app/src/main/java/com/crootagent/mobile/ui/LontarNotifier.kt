package com.crootagent.mobile.ui

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.crootagent.mobile.MainActivity
import com.crootagent.mobile.R

/**
 * Custom Lontar notifier with three distinct bundled audio + haptic/vibration signatures:
 * - Complete: ascending 3-note Nusantara pentatonic chime (`res/raw/lontar_chime.wav`)
 * - Failover: mid-range 3-pulse pivot chime (`res/raw/lontar_failover.wav`)
 * - Error: descending 2-note warning alert (`res/raw/lontar_error.wav`)
 */
object LontarNotifier {
    private const val CHANNEL_DONE_ID = "lontar_generation_done_v2"
    private const val CHANNEL_FAILOVER_ID = "lontar_failover_v1"
    private const val CHANNEL_ERROR_ID = "lontar_error_v1"
    private const val NOTIFY_DONE_ID = 4201
    private const val NOTIFY_FAILOVER_ID = 4202
    private const val NOTIFY_ERROR_ID = 4203

    fun notifyGenerationDone(context: Context, anchorView: View?, modelLabel: String) {
        postNotification(
            context = context,
            anchorView = anchorView,
            haptic = HapticFeedbackConstants.CONFIRM,
            channelId = CHANNEL_DONE_ID,
            channelName = "Lontar ✦ Respons Siap",
            channelDesc = "Chime pentatonik kustom Lontar saat respons AI selesai",
            importance = NotificationManager.IMPORTANCE_DEFAULT,
            soundResId = R.raw.lontar_chime,
            vibrationPattern = longArrayOf(0, 55, 65, 95),
            accentHex = "#C98A55",
            title = "Lontar ✦ Respons Siap",
            body = "$modelLabel selesai menjawab.",
            notifId = NOTIFY_DONE_ID
        )
    }

    fun notifyFailover(context: Context, anchorView: View?, detail: String) {
        postNotification(
            context = context,
            anchorView = anchorView,
            haptic = HapticFeedbackConstants.CLOCK_TICK,
            channelId = CHANNEL_FAILOVER_ID,
            channelName = "Lontar ↻ Failover Provider",
            channelDesc = "Nada pivot khusus saat Lontar beralih ke provider cadangan",
            importance = NotificationManager.IMPORTANCE_DEFAULT,
            soundResId = R.raw.lontar_failover,
            vibrationPattern = longArrayOf(0, 40, 50, 40),
            accentHex = "#D97706",
            title = "Lontar ↻ Failover Provider",
            body = detail.trim().take(140).ifBlank { "Beralih ke provider cadangan." },
            notifId = NOTIFY_FAILOVER_ID
        )
    }

    fun notifyError(context: Context, anchorView: View?, detail: String) {
        val errorHaptic = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.REJECT
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
        postNotification(
            context = context,
            anchorView = anchorView,
            haptic = errorHaptic,
            channelId = CHANNEL_ERROR_ID,
            channelName = "Lontar ✖ Error & Peringatan",
            channelDesc = "Nada peringatan khusus saat terjadi galat pada Lontar",
            importance = NotificationManager.IMPORTANCE_HIGH,
            soundResId = R.raw.lontar_error,
            vibrationPattern = longArrayOf(0, 110, 70, 140),
            accentHex = "#DC2626",
            title = "Lontar ✖ Terjadi Error",
            body = detail.trim().take(140).ifBlank { "Terjadi kesalahan saat memproses permintaan." },
            notifId = NOTIFY_ERROR_ID
        )
    }

    private fun postNotification(
        context: Context,
        anchorView: View?,
        haptic: Int,
        channelId: String,
        channelName: String,
        channelDesc: String,
        importance: Int,
        soundResId: Int,
        vibrationPattern: LongArray,
        accentHex: String,
        title: String,
        body: String,
        notifId: Int
    ) {
        runCatching {
            anchorView?.performHapticFeedback(haptic)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val soundUri = Uri.parse("android.resource://${context.packageName}/$soundResId")
            val accentColor = Color.parseColor(accentHex)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                val ch = NotificationChannel(channelId, channelName, importance).apply {
                    description = channelDesc
                    setSound(soundUri, attrs)
                    enableVibration(true)
                    this.vibrationPattern = vibrationPattern
                    enableLights(true)
                    lightColor = accentColor
                }
                nm.createNotificationChannel(ch)
            }

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pending = PendingIntent.getActivity(
                context,
                notifId,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_lontar_mark)
                .setColor(accentColor)
                .setSubText("Lontar AI")
                .setContentTitle(title)
                .setContentText(body)
                .setSound(soundUri)
                .setVibrate(vibrationPattern)
                .setAutoCancel(true)
                .setContentIntent(pending)
                .build()
            nm.notify(notifId, notif)
        }
    }
}
