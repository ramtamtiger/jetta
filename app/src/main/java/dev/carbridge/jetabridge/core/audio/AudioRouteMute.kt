package dev.carbridge.jetabridge.core.audio

import android.content.Context
import android.media.AudioManager
import dev.carbridge.jetabridge.core.diagnostics.Diag

/** Mutes the phone's media stream while mirroring so audio comes only from the head unit. */
object AudioRouteMute {
    private const val TAG = "AudioRoute"

    @Volatile private var savedVolume: Int? = null
    @Volatile private var savedMax: Int? = null

    fun mute(context: Context) {
        if (!dev.carbridge.jetabridge.core.sandbox.SandboxStore.muteAudio(context)) {
            Diag.log.info(TAG, "AUDIO_ROUTE_MUTE disabled=true")
            return
        }
        if (savedVolume != null) return
        runCatching {
            val manager = context.applicationContext.getSystemService(AudioManager::class.java) ?: return
            val volume = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            manager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            savedVolume = volume
            savedMax = max
            Diag.log.info(TAG, "AUDIO_ROUTE_MUTE saved=$volume max=$max muted=true")
        }.onFailure { Diag.log.warn(TAG, "AUDIO_ROUTE_MUTE_ERROR ${it.message}") }
    }

    fun restore(context: Context) {
        val volume = savedVolume ?: return
        val max = savedMax ?: return
        runCatching {
            val manager = context.applicationContext.getSystemService(AudioManager::class.java) ?: return
            // saved=0 was observed on HyperOS and left media silent forever after restore.
            val target = if (volume > 0) volume else (max / 2).coerceAtLeast(1)
            manager.setStreamVolume(AudioManager.STREAM_MUSIC, target.coerceIn(0, max), 0)
            Diag.log.info(TAG, "AUDIO_ROUTE_RESTORE saved=$volume target=$target max=$max")
        }.onFailure { Diag.log.warn(TAG, "AUDIO_ROUTE_RESTORE_ERROR ${it.message}") }
        savedVolume = null
        savedMax = null
    }
}
