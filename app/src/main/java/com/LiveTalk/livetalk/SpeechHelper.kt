package com.LiveTalk.livetalk

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

class SpeechHelper(
    context: Context,
    private val onHeard: (String) -> Unit,
    private val onPartial: (String) -> Unit = {},
    private val onStatus: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var listening = false
    private var speaking = false
    private var muted = false
    private var locale = "en-IN"
    private var consecutiveAudioErrors = 0

    // Track recent TTS lines to suppress acoustic feedback echo
    private val recentTts = mutableListOf<Pair<Long, String>>()
    private val utteranceCallbacks = java.util.concurrent.ConcurrentHashMap<String, () -> Unit>()

    init {
        tts = TextToSpeech(appContext) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                tts?.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        val cb = utteranceId?.let { utteranceCallbacks.remove(it) }
                        handler.post {
                            if (utteranceCallbacks.isEmpty()) {
                                speaking = false
                                if (muted) onStatus("Muted") else restart(600)
                            }
                            cb?.invoke()
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        val cb = utteranceId?.let { utteranceCallbacks.remove(it) }
                        handler.post {
                            if (utteranceCallbacks.isEmpty()) {
                                speaking = false
                                if (muted) onStatus("Muted") else restart(600)
                            }
                            cb?.invoke()
                        }
                    }
                })
            }
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            consecutiveAudioErrors = 0
            onStatus(if (muted) "Muted" else "Listening...")
        }

        override fun onBeginningOfSpeech() {
            consecutiveAudioErrors = 0
            onStatus("Hearing you...")
        }

        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {
            onStatus("Translating...")
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            if (muted || speaking) return
            val list = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val text = list?.firstOrNull()?.trim().orEmpty()
            if (text.isNotEmpty() && !isEcho(text)) {
                onPartial(text)
            }
        }

        override fun onResults(results: Bundle?) {
            onPartial("")
            consecutiveAudioErrors = 0
            val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val text = list?.firstOrNull()?.trim().orEmpty()
            if (text.isNotEmpty() && !muted && !speaking && !isEcho(text)) {
                onHeard(text)
            }
            restart(50)
        }

        override fun onError(error: Int) {
            onPartial("")
            if (error == SpeechRecognizer.ERROR_NO_MATCH ||
                error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            ) {
                consecutiveAudioErrors = 0
                // Silence is normal. Listen again at once.
                restart(50)
            } else if (error == SpeechRecognizer.ERROR_AUDIO ||
                error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
            ) {
                consecutiveAudioErrors++
                destroyRecognizer()
                if (consecutiveAudioErrors >= 3) {
                    listening = false
                    onStatus("Live voice active (captions paused: mic in use)")
                } else {
                    restart(600)
                }
            } else {
                // Something else went wrong: build a fresh recognizer
                destroyRecognizer()
                restart(400)
            }
        }
    }

    private fun isEcho(heard: String): Boolean {
        val now = System.currentTimeMillis()
        recentTts.removeAll { now - it.first > 6000 }
        val normalized = heard.trim().lowercase()
        if (normalized.isEmpty()) return false
        return recentTts.any { (_, spoken) ->
            spoken == normalized ||
                (normalized.length >= 4 && spoken.contains(normalized)) ||
                (spoken.length >= 4 && normalized.contains(spoken))
        }
    }

    private fun destroyRecognizer() {
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {
        }
        recognizer = null
    }

    private fun ensureRecognizer(): SpeechRecognizer? {
        recognizer?.let { return it }
        if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
            onStatus("Speech recognition is not available on this phone.")
            return null
        }
        val r = SpeechRecognizer.createSpeechRecognizer(appContext)
        r.setRecognitionListener(listener)
        recognizer = r
        return r
    }

    fun startListening(localeTag: String) {
        locale = localeTag
        listening = true
        if (muted) {
            onStatus("Muted")
        } else {
            listenOnce()
        }
    }

    fun stopListening() {
        listening = false
        onPartial("")
        handler.removeCallbacksAndMessages(null)
        destroyRecognizer()
    }

    fun setMuted(isMuted: Boolean) {
        muted = isMuted
        if (isMuted) {
            onPartial("")
            handler.removeCallbacksAndMessages(null)
            try {
                recognizer?.cancel()
            } catch (_: Exception) {
            }
            onStatus("Muted")
        } else if (listening && !speaking) {
            restart(100)
        }
    }

    private fun listenOnce() {
        if (!listening || speaking || muted) return
        val r = ensureRecognizer() ?: return

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, locale)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // Shorter wait for silence, so the sentence is sent sooner
            putExtra("android.speech.extras.SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS", 500L)
            putExtra("android.speech.extras.SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS", 350L)
        }
        try {
            r.startListening(intent)
        } catch (_: Exception) {
            destroyRecognizer()
            restart(400)
        }
    }

    private fun restart(delayMs: Long) {
        if (!listening || speaking || muted) return
        handler.postDelayed({ listenOnce() }, delayMs)
    }

    // Reads text aloud through the call audio stream. The microphone is paused meanwhile.
    fun speak(text: String, localeTag: String, onDone: () -> Unit = {}) {
        val t = tts
        if (t == null || !ttsReady) {
            onStatus("Voice output is not ready yet.")
            onDone()
            return
        }

        val loc = Locale.forLanguageTag(localeTag)
        val res = t.setLanguage(loc)
        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
            onStatus("Voice for this language is not installed. Install it in phone Settings, Text-to-speech.")
            onDone()
            return
        }

        recentTts.add(System.currentTimeMillis() to text.trim().lowercase())
        speaking = true
        onPartial("")
        handler.removeCallbacksAndMessages(null)
        try {
            recognizer?.cancel()
        } catch (_: Exception) {
        }

        val utteranceId = java.util.UUID.randomUUID().toString()
        utteranceCallbacks[utteranceId] = onDone
        t.setSpeechRate(1.1f)
        val result = t.speak(text, TextToSpeech.QUEUE_ADD, null, utteranceId)
        if (result == TextToSpeech.ERROR) {
            utteranceCallbacks.remove(utteranceId)
            if (utteranceCallbacks.isEmpty()) {
                speaking = false
                if (muted) onStatus("Muted") else restart(600)
            }
            onDone()
        }
    }

    fun stopSpeaking() {
        utteranceCallbacks.clear()
        speaking = false
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
    }

    fun release() {
        stopListening()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
    }
}
