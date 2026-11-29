package com.luismi.adviento.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * MediaPlayer plus a MediaSession, so the song can be controlled from the notification and the lock screen.
 * [PlaybackService] keeps the process alive and shows the notification while a song is loaded.
 */
class AndroidAudioPlayer(private val context: Context) : AudioPlayer {
    private var player: MediaPlayer? = null
    private var session: MediaSession? = null
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    /** The loaded song and its cover, read by [PlaybackService] to build the notification. */
    var track: TrackInfo? = null
        private set
    var cover: Bitmap? = null
        private set

    /** Set when another app takes audio focus for a moment (a call, a navigation prompt). */
    private var resumeOnFocusGain = false
    private var noisyReceiverRegistered = false

    override val isPlaying: Boolean get() = runCatching { player?.isPlaying == true }.getOrDefault(false)
    override val positionMs: Long get() = runCatching { player?.currentPosition?.toLong() }.getOrNull() ?: 0L
    override val durationMs: Long get() = runCatching { player?.duration?.toLong() }.getOrNull()?.coerceAtLeast(0L) ?: 0L

    val hasTrack: Boolean get() = player != null && track != null
    val sessionToken: MediaSession.Token? get() = session?.sessionToken

    override fun load(uri: String, track: TrackInfo) {
        stop()
        player = try {
            MediaPlayer().apply {
                setAudioAttributes(AUDIO_ATTRIBUTES)
                setSource(uri)
                prepare()
                setOnCompletionListener { onStateChanged() }
            }
        } catch (e: Exception) {
            Log.e("AudioPlayer", "Cannot load $uri", e)
            null
        }
        this.track = track
        cover = track.coverUri?.let(::loadCover)
        mediaSession().setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, track.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, track.artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, track.album)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
                .apply { cover?.let { putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) } }
                .build()
        )
    }

    /** Compose resources live in the APK assets; open them by file descriptor (they are stored uncompressed). */
    private fun MediaPlayer.setSource(uri: String) {
        if (uri.startsWith(ASSET_PREFIX)) {
            context.assets.openFd(uri.removePrefix(ASSET_PREFIX)).use { setDataSource(it.fileDescriptor, it.startOffset, it.length) }
        } else {
            setDataSource(context, Uri.parse(uri))
        }
    }

    /** Decodes the cover at notification size; full-size bitmaps are too big to pass to the system UI. */
    private fun loadCover(uri: String): Bitmap? = runCatching {
        val open = { if (uri.startsWith(ASSET_PREFIX)) context.assets.open(uri.removePrefix(ASSET_PREFIX)) else context.contentResolver.openInputStream(Uri.parse(uri))!! }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= COVER_SIZE && bounds.outHeight / (sample * 2) >= COVER_SIZE) sample *= 2
        open().use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
    }.onFailure { Log.w("AudioPlayer", "Cannot load cover $uri", it) }.getOrNull()

    override fun play() {
        val player = player ?: return
        if (!requestFocus()) return
        player.start()
        resumeOnFocusGain = false
        registerNoisyReceiver()
        mediaSession().isActive = true
        onStateChanged()
    }

    override fun pause() {
        if (isPlaying) player?.pause()
        unregisterNoisyReceiver()
        onStateChanged()
    }

    fun togglePlayPause() = if (isPlaying) pause() else play()

    /** Pauses and removes the notification; the song stays loaded so the app can resume it. */
    fun close() {
        pause()
        session?.isActive = false
        PlaybackService.dismiss()
    }

    override fun seekTo(positionMs: Long) {
        player?.seekTo(positionMs.toInt())
        onStateChanged()
    }

    override fun stop() {
        unregisterNoisyReceiver()
        player?.release()
        player = null
        track = null
        cover = null
        resumeOnFocusGain = false
        audioManager.abandonAudioFocusRequest(focusRequest)
        session?.isActive = false
        PlaybackService.dismiss()
    }

    /** Pushes the current state to the session (lock screen, seek bar) and to the notification. */
    private fun onStateChanged() {
        val playing = isPlaying
        session?.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_STOP
                )
                .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, positionMs, if (playing) 1f else 0f)
                .build()
        )
        PlaybackService.sync(context, playing)
    }

    /** Created on the first load, which runs on the main thread, so callbacks land there too. */
    private fun mediaSession(): MediaSession = session ?: MediaSession(context, "Adviento").apply {
        setCallback(
            object : MediaSession.Callback() {
                override fun onPlay() = play()
                override fun onPause() = pause()
                override fun onStop() = close()
                override fun onSeekTo(pos: Long) = seekTo(pos)
            },
            mainHandler,
        )
    }.also { session = it }

    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AUDIO_ATTRIBUTES)
        .setOnAudioFocusChangeListener({ change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> pause()
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> if (isPlaying) {
                    pause()
                    resumeOnFocusGain = true
                }
                AudioManager.AUDIOFOCUS_GAIN -> if (resumeOnFocusGain) play()
            }
        }, mainHandler)
        .build()

    private fun requestFocus() = audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED

    /** Headphones unplugged or Bluetooth disconnected: pause instead of playing out loud. */
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pause()
        }
    }

    private fun registerNoisyReceiver() {
        if (noisyReceiverRegistered) return
        ContextCompat.registerReceiver(
            context, noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        noisyReceiverRegistered = true
    }

    private fun unregisterNoisyReceiver() {
        if (!noisyReceiverRegistered) return
        runCatching { context.unregisterReceiver(noisyReceiver) }
        noisyReceiverRegistered = false
    }

    private companion object {
        const val ASSET_PREFIX = "file:///android_asset/"
        const val COVER_SIZE = 512
        val AUDIO_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
    }
}
