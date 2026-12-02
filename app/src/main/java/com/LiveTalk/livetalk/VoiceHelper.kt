package com.LiveTalk.livetalk

import android.content.Context
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.util.Base64
import java.io.File

class VoiceHelper(private val context: Context) {

    private var recorder: MediaRecorder? = null
    private var player: MediaPlayer? = null
    private var recordFile: File? = null

    // Starts recording. Returns false if it could not start.
    fun startRecording(): Boolean {
        stopPlaying()
        return try {
            val f = File(context.cacheDir, "rec_${System.currentTimeMillis()}.m4a")
            recordFile = f

            val r = if (Build.VERSION.SDK_INT >= 31) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(16000)
            r.setAudioEncodingBitRate(32000)
            r.setMaxDuration(60_000)
            r.setOutputFile(f.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            true
        } catch (e: Exception) {
            recorder?.release()
            recorder = null
            false
        }
    }

    // Stops recording. Returns the audio as text (Base64), or null if it failed
    // or the recording was too short.
    fun stopRecording(): String? {
        val r = recorder ?: return null
        recorder = null
        return try {
            r.stop()
            r.release()
            val bytes = recordFile?.readBytes()
            recordFile?.delete()
            if (bytes == null || bytes.size < 1000) null
            else Base64.encodeToString(bytes, Base64.NO_WRAP)
        } catch (e: Exception) {
            r.release()
            null
        }
    }

    // Plays a Base64 audio message.
    fun play(base64: String, onDone: () -> Unit = {}) {
        stopPlaying()
        try {
            val f = File(context.cacheDir, "play.m4a")
            f.writeBytes(Base64.decode(base64, Base64.NO_WRAP))
            val p = MediaPlayer()
            p.setDataSource(f.absolutePath)
            p.setOnCompletionListener {
                it.release()
                player = null
                onDone()
            }
            p.prepare()
            p.start()
            player = p
        } catch (e: Exception) {
            onDone()
        }
    }

    fun stopPlaying() {
        try {
            player?.stop()
            player?.release()
        } catch (e: Exception) { }
        player = null
    }
}