package com.wifistream.sender

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.PowerManager
import android.os.SystemClock

/**
 * Keeps sharing alive after the phone is locked by hand while another device plays from it.
 *
 * vivo's battery manager ("pem_freezer") freezes an app a few minutes after locking, even one with a
 * foreground service, a wake lock and its background power use allowed. Two layers against that:
 * silent audio, because an app that is playing sound is left alone, and an alarm every minute, which
 * reaches a frozen app; the service then sees the gap and turns the screen on (see [wakeScreen]).
 */
class StayAwake(private val context: Context) {
    private var silence: AudioTrack? = null

    /** True while the protection is running. */
    var on = false
        private set

    fun start() {
        if (on) return
        on = true
        silence = runCatching { silentTrack() }.getOrNull()
        schedule(context)
    }

    fun stop() {
        if (!on) return
        on = false
        silence?.let { track -> runCatching { track.stop() }; track.release() }
        silence = null
        context.getSystemService(AlarmManager::class.java).cancel(alarm(context))
    }

    /** One second of nothing, repeated for ever. No audio focus, so music on this phone carries on. */
    private fun silentTrack(): AudioTrack {
        val rate = 48_000
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build(),
            )
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(rate * 2)
            .build()
        track.write(ShortArray(rate), 0, rate)
        track.setLoopPoints(0, rate, -1)
        // The phone's own speaker, so Bluetooth headphones or a USB DAC are not kept busy.
        context.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            ?.let { track.preferredDevice = it }
        track.play()
        return track
    }

    /** Turns the screen on (dimmed), as if someone had tapped it. */
    @Suppress("DEPRECATION")
    fun wakeScreen(): Boolean {
        val power = context.getSystemService(PowerManager::class.java)
        runCatching {
            power.newWakeLock(
                PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "hassasin:share-wake",
            ).acquire(10_000)
        }
        SystemClock.sleep(500)
        return power.isInteractive
    }

    companion object {
        private const val EVERY_MS = 60_000L

        private fun alarm(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context, 7, Intent(context, StayAwakeReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        /** Exact alarms need either the exact-alarm permission or battery set to unrestricted; otherwise a loose one is used. */
        fun schedule(context: Context) {
            val alarms = context.getSystemService(AlarmManager::class.java)
            val at = SystemClock.elapsedRealtime() + EVERY_MS
            runCatching { alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, alarm(context)) }
                .onFailure { alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, alarm(context)) }
        }
    }
}

/** Being delivered is the point: it makes the phone unfreeze the app. */
class StayAwakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (ShareState.guarding) StayAwake.schedule(context.applicationContext)
    }
}
