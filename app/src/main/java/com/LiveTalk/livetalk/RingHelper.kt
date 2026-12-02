package com.LiveTalk.livetalk

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

class RingHelper(private val context: Context) {

    companion object {
        private var player: MediaPlayer? = null
        private var tone: ToneGenerator? = null
        private var vibrator: Vibrator? = null
        private var isIncomingRinging = false

        fun stopAll() {
            isIncomingRinging = false
            try {
                player?.stop()
                player?.release()
            } catch (_: Exception) {
            }
            player = null

            try {
                tone?.stopTone()
                tone?.release()
            } catch (_: Exception) {
            }
            tone = null

            try {
                vibrator?.cancel()
            } catch (_: Exception) {
            }
            vibrator = null
        }
    }

    // Incoming call: phone ringtone and vibration, repeating
    fun startIncoming() {
        if (isIncomingRinging) return
        stopAll()
        isIncomingRinging = true
        val appCtx = context.applicationContext
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val p = MediaPlayer()
            p.setDataSource(appCtx, uri)
            p.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            p.isLooping = true
            p.prepare()
            p.start()
            player = p
        } catch (_: Exception) {
        }

        try {
            val v = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (appCtx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
                    ?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                appCtx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            v?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 800, 800), 0))
            vibrator = v
        } catch (_: Exception) {
        }
    }

    // Outgoing call: the "tu-tu" ringback sound the caller hears while waiting
    fun startOutgoing() {
        stopAll()
        try {
            val t = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
            t.startTone(ToneGenerator.TONE_SUP_RINGTONE)
            tone = t
        } catch (_: Exception) {
        }
    }

    fun stop() {
        stopAll()
    }

    fun startCallAudioMode() {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            setSpeakerphone(false)
        } catch (_: Exception) {
        }
    }

    fun setSpeakerphone(enabled: Boolean) {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (enabled) {
                    val speaker = am.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    }
                    if (speaker != null) am.setCommunicationDevice(speaker)
                } else {
                    val earpiece = am.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                    }
                    if (earpiece != null) {
                        am.setCommunicationDevice(earpiece)
                    } else {
                        am.clearCommunicationDevice()
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = enabled
            }
        } catch (_: Exception) {
        }
    }

    fun resetAudio() {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = false
            }
            am.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {
        }
    }
}
