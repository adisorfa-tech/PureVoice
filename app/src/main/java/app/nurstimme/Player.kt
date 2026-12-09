package app.nurstimme

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import org.json.JSONObject
import java.io.File

/** Wiedergabe im Hintergrund (wie Spotify): Benachrichtigung, Sperrbildschirm, Kopfhörertasten. */
object Player {
    var queue: List<String> = emptyList(); private set
    var index = 0; private set
    private var mp: MediaPlayer? = null
    var session: MediaSession? = null; private set
    private var focus: AudioFocusRequest? = null
    private var pausedByFocus = false

    fun currentId(): String? = queue.getOrNull(index)
    private fun track() = currentId()?.let { Core.find("tracks", it) }

    fun play(ids: List<String>, start: Int) {
        queue = ids; index = start.coerceIn(0, maxOf(0, ids.size - 1)); load(true)
    }

    private fun ensureSession() {
        if (session != null) return
        session = MediaSession(Core.ctx, "PureVoice").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = resume()
                override fun onPause() = pause()
                override fun onSkipToNext() = next()
                override fun onSkipToPrevious() = prev()
                override fun onSeekTo(pos: Long) = seek(pos)
                override fun onStop() = stop()
                override fun onCustomAction(action: String, extras: android.os.Bundle?) = when (action) {
                    "rew10" -> skip(-5_000); "ff10" -> skip(5_000); else -> Unit
                }
                override fun onRewind() = skip(-5_000)
                override fun onFastForward() = skip(5_000)
            })
            isActive = true
        }
    }

    private fun load(autoplay: Boolean) {
        val t = track() ?: return
        ensureSession()
        mp?.release()
        mp = MediaPlayer().apply {
            setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            setWakeMode(Core.ctx, android.os.PowerManager.PARTIAL_WAKE_LOCK)
            setDataSource(File(Core.libDir, t.getString("file")).path)
            setOnCompletionListener { if (index < queue.size - 1) { index++; load(true) } else { update() } }
            prepare()
        }
        session?.setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, t.optString("title"))
            .putString(MediaMetadata.METADATA_KEY_ARTIST, "PureVoice")
            .putLong(MediaMetadata.METADATA_KEY_DURATION, mp!!.duration.toLong()).build())
        if (autoplay) resume() else update()
    }

    private fun requestFocus(): Boolean {
        val am = Core.ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val req = focus ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setOnAudioFocusChangeListener { ch ->
                try {
                    when (ch) {
                        AudioManager.AUDIOFOCUS_LOSS -> { pausedByFocus = false; pause() }
                        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> { if (playing) { pause(); pausedByFocus = true } }
                        AudioManager.AUDIOFOCUS_GAIN -> if (pausedByFocus) { pausedByFocus = false; resume() } // z. B. nach Anruf weiterspielen
                    }
                } catch (_: Throwable) { }
            }.build().also { focus = it }
        return am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    fun resume() { val m = mp ?: return; if (requestFocus()) m.start(); update() }
    fun pause() { mp?.let { if (it.isPlaying) it.pause() }; update() }
    fun toggle() { val m = mp ?: return; if (m.isPlaying) pause() else resume() }
    fun next() { if (index < queue.size - 1) { index++; load(true) } }
    fun prev() { val m = mp ?: return; if (m.currentPosition > 3000 || index == 0) seek(0) else { index--; load(true) } }
    fun seek(ms: Long) { val m = mp ?: return; m.seekTo(ms.coerceIn(0, maxOf(0, m.duration - 500).toLong()).toInt()); update() }
    fun skip(deltaMs: Long) { val m = mp ?: return; seek(m.currentPosition + deltaMs) }
    fun stop() {
        mp?.release(); mp = null; queue = emptyList(); update()
        PlayerService.instance?.let { try { it.stopForeground(Service.STOP_FOREGROUND_REMOVE) } catch (_: Throwable) { } }
        Core.ctx.stopService(Intent(Core.ctx, PlayerService::class.java))
    }
    val playing get() = mp?.isPlaying == true

    fun state(): String {
        val t = track(); val m = mp
        return JSONObject().put("id", t?.optString("id") ?: "").put("title", t?.optString("title") ?: "")
            .put("pos", (m?.currentPosition ?: 0) / 1000.0).put("dur", (m?.duration ?: 0) / 1000.0)
            .put("playing", playing).put("index", index).put("count", queue.size).toString()
    }

    private fun update() {
        val st = if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        session?.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO or
                PlaybackState.ACTION_STOP or PlaybackState.ACTION_REWIND or PlaybackState.ACTION_FAST_FORWARD)
            .addCustomAction(PlaybackState.CustomAction.Builder("rew10", "5 s zurück", R.drawable.ic_rew10).build())
            .addCustomAction(PlaybackState.CustomAction.Builder("ff10", "5 s vor", R.drawable.ic_ff10).build())
            .setState(st, (mp?.currentPosition ?: 0).toLong(), 1f).build())
        if (mp != null) {
            val svc = PlayerService.instance
            if (svc != null) svc.refresh()
            else if (playing) {
                // Dienst nur beim Starten der Wiedergabe anlegen (das erlaubt Android immer)
                val i = Intent(Core.ctx, PlayerService::class.java)
                try {
                    if (Build.VERSION.SDK_INT >= 26) Core.ctx.startForegroundService(i) else Core.ctx.startService(i)
                } catch (_: Throwable) { }
            }
        }
    }
}

class PlayerService : Service() {
    companion object { var instance: PlayerService? = null; const val CH = "player"; const val ID = 2 }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate(); instance = this
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "Wiedergabe", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Nach startForegroundService muss startForeground sofort kommen
        refresh(force = true)
        try {
            when (intent?.action) {
                "toggle" -> Player.toggle(); "next" -> Player.next(); "prev" -> Player.prev(); "stop" -> Player.stop()
                "rew10" -> Player.skip(-5_000); "ff10" -> Player.skip(5_000)
            }
        } catch (_: Throwable) { }
        refresh()
        return START_NOT_STICKY
    }

    private fun action(icon: Int, title: String, act: String): Notification.Action {
        val pi = PendingIntent.getService(this, act.hashCode(), Intent(this, PlayerService::class.java).setAction(act),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, icon), title, pi).build()
    }

    fun refresh(force: Boolean = false) {
        val t = Player.currentId()?.let { Core.find("tracks", it) }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(t?.optString("title") ?: "PureVoice")
            .setContentText("PureVoice")
            .setContentIntent(open)
            .setOngoing(Player.playing)
            .setDeleteIntent(PendingIntent.getService(this, 9, Intent(this, PlayerService::class.java).setAction("stop"),
                PendingIntent.FLAG_IMMUTABLE))
            .addAction(action(R.drawable.ic_rew10, "5 s zurück", "rew10"))
            .addAction(action(android.R.drawable.ic_media_previous, "Zurück", "prev"))
            .addAction(if (Player.playing) action(android.R.drawable.ic_media_pause, "Pause", "toggle")
                       else action(android.R.drawable.ic_media_play, "Abspielen", "toggle"))
            .addAction(action(android.R.drawable.ic_media_next, "Weiter", "next"))
            .addAction(action(R.drawable.ic_ff10, "5 s vor", "ff10"))
            .setStyle(Notification.MediaStyle().setMediaSession(Player.session?.sessionToken).setShowActionsInCompactView(0, 2, 4))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .build()
        val nm = getSystemService(NotificationManager::class.java)
        if (Player.playing || force) {
            // Vordergrund nur, wenn erlaubt – sonst nur Benachrichtigung aktualisieren (kein Absturz)
            try {
                if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                else startForeground(ID, n)
            } catch (_: Throwable) { try { nm.notify(ID, n) } catch (_: Throwable) { } }
        }
        if (!Player.playing) {
            try { stopForeground(STOP_FOREGROUND_DETACH) } catch (_: Throwable) { }
            try { nm.notify(ID, n) } catch (_: Throwable) { }
        }
    }

    override fun onDestroy() { instance = null; super.onDestroy() }
}
