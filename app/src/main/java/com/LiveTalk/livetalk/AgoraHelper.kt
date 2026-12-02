package com.LiveTalk.livetalk

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import io.agora.rtc2.ChannelMediaOptions
import io.agora.rtc2.Constants
import io.agora.rtc2.IAudioFrameObserver
import io.agora.rtc2.IRtcEngineEventHandler
import io.agora.rtc2.RtcEngine
import io.agora.rtc2.RtcEngineConfig
import io.agora.rtc2.audio.AudioParams
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.TreeMap
import java.util.zip.Deflater
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.sqrt

class AgoraHelper(
    context: Context,
    private val onState: (String) -> Unit,
    private val onRemoteJoined: (Boolean) -> Unit,
    private val onSpeechChunk: (ByteArray) -> Unit = {},
    private val onSpeakingChange: (Boolean) -> Unit = {},
    private val onError: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var engine: RtcEngine? = null
    private var joined = false

    @Volatile
    private var micMuted = false

    @Volatile
    private var suppressCapture = false

    private val vadLock = Any()
    private val preRoll = ArrayDeque<ByteArray>()
    private var speechBuffer = ByteArrayOutputStream()
    private var isSpeaking = false
    private var speechDurationMs = 0L
    private var silenceDurationMs = 0L
    private var totalCapturedMs = 0L

    private val audioObserver = object : IAudioFrameObserver {
        override fun onRecordAudioFrame(
            channelId: String?,
            type: Int,
            samplesPerChannel: Int,
            bytesPerSample: Int,
            channels: Int,
            samplesPerSec: Int,
            buffer: ByteBuffer?,
            renderTimeMs: Long,
            avsync_type: Int
        ): Boolean {
            if (buffer == null || micMuted || suppressCapture) {
                resetVad()
                return true
            }

            val dup = buffer.duplicate()
            dup.rewind()
            val pcm = ByteArray(dup.remaining())
            if (pcm.isEmpty()) return true
            dup.get(pcm)

            processAudioFrame(
                pcm = pcm,
                sampleRate = samplesPerSec.coerceAtLeast(16000),
                channels = channels.coerceAtLeast(1),
                bytesPerSample = bytesPerSample.coerceAtLeast(2)
            )
            return true
        }

        override fun onPlaybackAudioFrame(
            channelId: String?,
            type: Int,
            samplesPerChannel: Int,
            bytesPerSample: Int,
            channels: Int,
            samplesPerSec: Int,
            buffer: ByteBuffer?,
            renderTimeMs: Long,
            avsync_type: Int
        ): Boolean = true

        override fun onMixedAudioFrame(
            channelId: String?,
            type: Int,
            samplesPerChannel: Int,
            bytesPerSample: Int,
            channels: Int,
            samplesPerSec: Int,
            buffer: ByteBuffer?,
            renderTimeMs: Long,
            avsync_type: Int
        ): Boolean = true

        override fun onEarMonitoringAudioFrame(
            type: Int,
            samplesPerChannel: Int,
            bytesPerSample: Int,
            channels: Int,
            samplesPerSec: Int,
            buffer: ByteBuffer?,
            renderTimeMs: Long,
            avsync_type: Int
        ): Boolean = true

        override fun onPlaybackAudioFrameBeforeMixing(
            channelId: String?,
            uid: Int,
            type: Int,
            samplesPerChannel: Int,
            bytesPerSample: Int,
            channels: Int,
            samplesPerSec: Int,
            buffer: ByteBuffer?,
            renderTimeMs: Long,
            avsync_type: Int,
            rtpTimestamp: Int,
            presentationMs: Long
        ): Boolean = true

        override fun getObservedAudioFramePosition(): Int = Constants.POSITION_RECORD

        override fun getRecordAudioParams(): AudioParams =
            AudioParams(16000, 1, Constants.RAW_AUDIO_FRAME_OP_MODE_READ_ONLY, 320)

        override fun getPlaybackAudioParams(): AudioParams =
            AudioParams(16000, 1, Constants.RAW_AUDIO_FRAME_OP_MODE_READ_ONLY, 320)

        override fun getMixedAudioParams(): AudioParams =
            AudioParams(16000, 1, Constants.RAW_AUDIO_FRAME_OP_MODE_READ_ONLY, 320)

        override fun getEarMonitoringAudioParams(): AudioParams =
            AudioParams(16000, 1, Constants.RAW_AUDIO_FRAME_OP_MODE_READ_ONLY, 320)
    }

    private fun processAudioFrame(
        pcm: ByteArray,
        sampleRate: Int,
        channels: Int,
        bytesPerSample: Int
    ) {
        val sampleCount = pcm.size / 2
        var sumSq = 0.0
        for (i in 0 until sampleCount) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt()
            val sample = (hi shl 8) or lo
            sumSq += sample.toDouble() * sample.toDouble()
        }
        val rms = if (sampleCount > 0) sqrt(sumSq / sampleCount) else 0.0
        val bytesPerSec = sampleRate * channels * bytesPerSample
        val frameMs = ((pcm.size * 1000L) / bytesPerSec.coerceAtLeast(1)).coerceAtLeast(10L)

        var readyWav: ByteArray? = null
        var notifySpeaking: Boolean? = null

        synchronized(vadLock) {
            if (!isSpeaking) {
                preRoll.addLast(pcm)
                while (preRoll.size > 12) preRoll.removeFirst()

                if (rms > 320.0) {
                    isSpeaking = true
                    speechDurationMs = frameMs
                    silenceDurationMs = 0L
                    totalCapturedMs = frameMs
                    speechBuffer = ByteArrayOutputStream()
                    for (pre in preRoll) {
                        speechBuffer.write(pre)
                        totalCapturedMs += frameMs
                    }
                    preRoll.clear()
                    speechBuffer.write(pcm)
                    notifySpeaking = true
                }
            } else {
                speechBuffer.write(pcm)
                totalCapturedMs += frameMs
                if (rms > 240.0) {
                    speechDurationMs += frameMs
                    silenceDurationMs = 0L
                } else {
                    silenceDurationMs += frameMs
                }

                if (silenceDurationMs >= 650L || totalCapturedMs >= 6000L) {
                    if (speechDurationMs >= 300L) {
                        val rawPcm = speechBuffer.toByteArray()
                        readyWav = wrapWav(rawPcm, sampleRate, channels)
                    }
                    isSpeaking = false
                    speechDurationMs = 0L
                    silenceDurationMs = 0L
                    totalCapturedMs = 0L
                    speechBuffer = ByteArrayOutputStream()
                    notifySpeaking = false
                }
            }
        }

        if (notifySpeaking == true) {
            mainHandler.post { onSpeakingChange(true) }
        } else if (notifySpeaking == false && readyWav == null) {
            mainHandler.post { onSpeakingChange(false) }
        }
        readyWav?.let { wav ->
            mainHandler.post {
                onSpeakingChange(false)
                onSpeechChunk(wav)
            }
        }
    }

    private fun resetVad() {
        val wasSpeaking: Boolean
        synchronized(vadLock) {
            wasSpeaking = isSpeaking
            isSpeaking = false
            speechDurationMs = 0L
            silenceDurationMs = 0L
            totalCapturedMs = 0L
            preRoll.clear()
            speechBuffer = ByteArrayOutputStream()
        }
        if (wasSpeaking) {
            mainHandler.post { onSpeakingChange(false) }
        }
    }

    private fun wrapWav(pcmData: ByteArray, sampleRate: Int, channels: Int): ByteArray {
        val totalDataLen = pcmData.size + 36
        val byteRate = sampleRate * channels * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalDataLen)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM chunk size
            putShort(1) // PCM format
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort((channels * 2).toShort())
            putShort(16) // bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcmData.size)
        }.array()
        return header + pcmData
    }

    private val eventHandler = object : IRtcEngineEventHandler() {
        override fun onJoinChannelSuccess(channel: String?, uid: Int, elapsed: Int) {
            mainHandler.post {
                onState("Connected (waiting for peer)")
            }
        }

        override fun onUserJoined(uid: Int, elapsed: Int) {
            mainHandler.post {
                onRemoteJoined(true)
                onState("Live voice connected")
            }
        }

        override fun onUserOffline(uid: Int, reason: Int) {
            mainHandler.post {
                onRemoteJoined(false)
                onState("Peer audio offline")
            }
        }

        override fun onError(err: Int) {
            mainHandler.post {
                onError("Agora audio error ($err)")
            }
        }
    }

    fun join(channelName: String) {
        if (joined) return
        val appId = BuildConfig.AGORA_APP_ID.trim()
        val appCert = BuildConfig.AGORA_APP_CERTIFICATE.trim()
        if (appId.isEmpty()) {
            onError("AGORA_APP_ID is missing")
            return
        }

        try {
            val config = RtcEngineConfig().apply {
                mContext = appContext
                mAppId = appId
                mEventHandler = eventHandler
            }
            val rtc = RtcEngine.create(config)
            rtc.setChannelProfile(Constants.CHANNEL_PROFILE_COMMUNICATION)
            rtc.enableAudio()
            rtc.setDefaultAudioRoutetoSpeakerphone(false)
            rtc.setRecordingAudioFrameParameters(
                16000,
                1,
                Constants.RAW_AUDIO_FRAME_OP_MODE_READ_ONLY,
                320
            )
            rtc.registerAudioFrameObserver(audioObserver)
            engine = rtc

            val token = if (appCert.isNotEmpty()) {
                AgoraTokenBuilder.buildRtcToken(
                    appId = appId,
                    appCertificate = appCert,
                    channelName = channelName,
                    uid = 0,
                    expireSeconds = 3600
                )
            } else {
                null
            }

            val options = ChannelMediaOptions().apply {
                channelProfile = Constants.CHANNEL_PROFILE_COMMUNICATION
                clientRoleType = Constants.CLIENT_ROLE_BROADCASTER
                publishMicrophoneTrack = true
                autoSubscribeAudio = true
            }
            val code = rtc.joinChannel(token, channelName, 0, options)
            if (code == 0) {
                joined = true
                onState("Connecting live voice...")
            } else {
                onError("Could not join voice channel ($code)")
            }
        } catch (e: Exception) {
            onError("Agora init failed: ${e.message}")
        }
    }

    fun setMuted(muted: Boolean) {
        micMuted = muted
        try {
            engine?.muteLocalAudioStream(muted || suppressCapture)
        } catch (_: Exception) {
        }
    }

    fun setTtsDucking(ttsSpeaking: Boolean) {
        suppressCapture = ttsSpeaking
        try {
            engine?.muteLocalAudioStream(micMuted || ttsSpeaking)
        } catch (_: Exception) {
        }
    }

    fun setRemoteAudioMuted(muted: Boolean) {
        try {
            engine?.muteAllRemoteAudioStreams(muted)
        } catch (_: Exception) {
        }
    }

    fun setSpeaker(enabled: Boolean) {
        try {
            engine?.setEnableSpeakerphone(enabled)
        } catch (_: Exception) {
        }
    }

    fun leave() {
        joined = false
        resetVad()
        val rtc = engine
        engine = null
        if (rtc != null) {
            try {
                rtc.registerAudioFrameObserver(null)
                rtc.leaveChannel()
                RtcEngine.destroy()
            } catch (_: Exception) {
            }
        }
    }
}

/**
 * Generates Agora AccessToken2 (007) RTC tokens for testing.
 * Note: Move token generation to a backend server before releasing publicly.
 */
private object AgoraTokenBuilder {

    private const val VERSION = "007"
    private const val SERVICE_TYPE_RTC: Short = 1
    private const val PRIV_JOIN_CHANNEL: Short = 1
    private const val PRIV_PUBLISH_AUDIO: Short = 2
    private const val PRIV_PUBLISH_VIDEO: Short = 3
    private const val PRIV_PUBLISH_DATA: Short = 4

    fun buildRtcToken(
        appId: String,
        appCertificate: String,
        channelName: String,
        uid: Int,
        expireSeconds: Int
    ): String {
        val issueTs = (System.currentTimeMillis() / 1000L).toInt()
        val salt = SecureRandom().nextInt()
        val uidStr = if (uid == 0) "" else (uid.toLong() and 0xFFFFFFFFL).toString()

        val privileges = TreeMap<Short, Int>().apply {
            put(PRIV_JOIN_CHANNEL, expireSeconds)
            put(PRIV_PUBLISH_AUDIO, expireSeconds)
            put(PRIV_PUBLISH_VIDEO, expireSeconds)
            put(PRIV_PUBLISH_DATA, expireSeconds)
        }

        val body = LittleBuf().apply {
            putString(appId)
            putInt(issueTs)
            putInt(expireSeconds)
            putInt(salt)
            putShort(1) // 1 service: RTC
            putShort(SERVICE_TYPE_RTC)
            putIntMap(privileges)
            putString(channelName)
            putString(uidStr)
        }.toByteArray()

        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(intToLittleEndian(issueTs), "HmacSHA256"))
        val signingStep1 = mac.doFinal(appCertificate.toByteArray(Charsets.UTF_8))
        mac.init(SecretKeySpec(intToLittleEndian(salt), "HmacSHA256"))
        val signingKey = mac.doFinal(signingStep1)

        mac.init(SecretKeySpec(signingKey, "HmacSHA256"))
        val signature = mac.doFinal(body)

        val content = LittleBuf().apply {
            putBytes(signature)
            putRaw(body)
        }.toByteArray()

        return VERSION + Base64.encodeToString(compressZlib(content), Base64.NO_WRAP)
    }

    private fun intToLittleEndian(v: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

    private fun compressZlib(data: ByteArray): ByteArray {
        val deflater = Deflater()
        val out = ByteArrayOutputStream(data.size)
        return try {
            deflater.setInput(data)
            deflater.finish()
            val buf = ByteArray(1024)
            while (!deflater.finished()) {
                val count = deflater.deflate(buf)
                out.write(buf, 0, count)
            }
            out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private class LittleBuf {
        private var buf = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)

        private fun ensure(needed: Int) {
            if (buf.position() + needed <= buf.capacity()) return
            var cap = buf.capacity()
            while (cap < buf.position() + needed) cap *= 2
            val next = ByteBuffer.allocate(cap).order(ByteOrder.LITTLE_ENDIAN)
            buf.flip()
            next.put(buf)
            buf = next
        }

        fun putShort(v: Short) {
            ensure(2)
            buf.putShort(v)
        }

        fun putInt(v: Int) {
            ensure(4)
            buf.putInt(v)
        }

        fun putBytes(v: ByteArray) {
            putShort(v.size.toShort())
            putRaw(v)
        }

        fun putRaw(v: ByteArray) {
            ensure(v.size)
            buf.put(v)
        }

        fun putString(s: String) {
            putBytes(s.toByteArray(Charsets.UTF_8))
        }

        fun putIntMap(map: TreeMap<Short, Int>) {
            putShort(map.size.toShort())
            for ((k, v) in map) {
                putShort(k)
                putInt(v)
            }
        }

        fun toByteArray(): ByteArray {
            val out = ByteArray(buf.position())
            buf.rewind()
            buf.get(out)
            return out
        }
    }
}
