package com.luismi.adviento.platform

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import com.luismi.adviento.MainActivity
import com.luismi.adviento.R

/**
 * Shows the media notification (also on the lock screen) while a song is loaded, and keeps playing
 * when the app goes to the background or the screen turns off. Foreground only while the song plays;
 * when paused the notification stays but can be swiped away.
 */
class PlaybackService : Service() {
    private val player get() = AndroidServices.get(this).audioPlayer as AndroidAudioPlayer
    private val manager get() = getSystemService(NotificationManager::class.java)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Started with startForegroundService: Android requires startForeground() even if the song was paused meanwhile.
        refresh(mustStartForeground = true)
        return START_NOT_STICKY
    }

    fun refresh(mustStartForeground: Boolean = false) {
        val track = player.track
        if (track == null || !player.hasTrack) {
            if (mustStartForeground) goForeground(placeholder())
            remove()
            return
        }
        val notification = build(track)
        if (player.isPlaying || mustStartForeground) goForeground(notification)
        if (!player.isPlaying) {
            stopForeground(STOP_FOREGROUND_DETACH)
            manager.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun goForeground(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            // Android 12+ can refuse from the background; the song still plays, the notification just stays dismissible.
            Log.w("PlaybackService", "Cannot go foreground", e)
            manager.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun remove() {
        if (instance === this) instance = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        manager.cancel(NOTIFICATION_ID)
        stopSelf()
    }

    /** Swiping the app away from recents stops the music, like closing it. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        player.stop()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun build(track: TrackInfo): Notification {
        createChannel(track.labels.channel)
        val playing = player.isPlaying
        val toggle = Notification.Action.Builder(
            Icon.createWithResource(this, if (playing) R.drawable.ic_media_pause else R.drawable.ic_media_play),
            if (playing) track.labels.pause else track.labels.play,
            actionIntent(ACTION_TOGGLE),
        ).build()
        val close = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_media_close),
            track.labels.close,
            actionIntent(ACTION_CLOSE),
        ).build()
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_sun)
            .setColor(0xFFE2B866.toInt())
            .setContentTitle(track.title)
            .setContentText(track.artist)
            .setSubText(track.album)
            .setLargeIcon(player.cover)
            .setContentIntent(openApp())
            .setDeleteIntent(actionIntent(ACTION_CLOSE))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(playing)
            .addAction(toggle)
            .addAction(close)
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(player.sessionToken)
                    .setShowActionsInCompactView(0, 1)
            )
            .build()
    }

    private fun placeholder(): Notification {
        if (manager.getNotificationChannel(CHANNEL_ID) == null) createChannel("Luis Miguel")
        return Notification.Builder(this, CHANNEL_ID).setSmallIcon(R.drawable.ic_stat_sun).build()
    }

    private fun createChannel(name: String) {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, name, NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
        )
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun actionIntent(action: String): PendingIntent = PendingIntent.getBroadcast(
        this,
        action.hashCode(),
        Intent(this, MediaActionReceiver::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    companion object {
        const val ACTION_TOGGLE = "com.luismi.adviento.action.TOGGLE"
        const val ACTION_CLOSE = "com.luismi.adviento.action.CLOSE"
        private const val CHANNEL_ID = "playback"
        /** Reminders use the day numbers 1–25 as ids. */
        internal const val NOTIFICATION_ID = 1000

        @Volatile private var instance: PlaybackService? = null

        /** Called by the player on every state change. Starts the service when a song starts playing. */
        fun sync(context: Context, playing: Boolean) {
            val service = instance
            when {
                service != null -> service.refresh()
                playing -> try {
                    ContextCompat.startForegroundService(context, Intent(context, PlaybackService::class.java))
                } catch (e: Exception) {
                    Log.w("PlaybackService", "Cannot start", e)
                }
            }
        }

        /** Removes the notification and stops the service. */
        fun dismiss() {
            instance?.remove()
        }
    }
}

/** Play/pause and close buttons of the notification (Android 12 and older; newer versions use the session). */
class MediaActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val player = AndroidServices.get(context).audioPlayer as AndroidAudioPlayer
        if (!player.hasTrack) {
            // The process was restarted and the song is gone; drop the leftover notification.
            context.getSystemService(NotificationManager::class.java).cancel(PlaybackService.NOTIFICATION_ID)
            return
        }
        when (intent.action) {
            PlaybackService.ACTION_TOGGLE -> player.togglePlayPause()
            PlaybackService.ACTION_CLOSE -> player.close()
        }
    }
}
