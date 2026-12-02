package com.LiveTalk.livetalk

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions

object ChatTranslator {

    val languages = listOf(
        "English" to TranslateLanguage.ENGLISH,
        "Telugu" to TranslateLanguage.TELUGU,
        "Hindi" to TranslateLanguage.HINDI,
        "Tamil" to TranslateLanguage.TAMIL,
        "Kannada" to TranslateLanguage.KANNADA,
        "Spanish" to TranslateLanguage.SPANISH,
        "French" to TranslateLanguage.FRENCH
    )

    private val languageId = LanguageIdentification.getClient()
    private val translators = mutableMapOf<String, Translator>()

    private fun getTranslator(source: String, target: String): Translator {
        return translators.getOrPut("$source-$target") {
            Translation.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage(source)
                    .setTargetLanguage(target)
                    .build()
            )
        }
    }

    // Downloads the language model ahead of time, so the first sentence is fast
    fun prepare(sourceLang: String, targetLang: String) {
        if (sourceLang == targetLang) return
        getTranslator(sourceLang, targetLang)
            .downloadModelIfNeeded(DownloadConditions.Builder().build())
    }

    // Source language known (used in calls)
    fun translateFrom(
        text: String,
        sourceLang: String,
        targetLang: String,
        onResult: (String) -> Unit
    ) {
        if (sourceLang == targetLang) {
            onResult(text)
            return
        }
        val translator = getTranslator(sourceLang, targetLang)
        translator.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                translator.translate(text)
                    .addOnSuccessListener { onResult(it) }
                    .addOnFailureListener { onResult(text) }
            }
            .addOnFailureListener { onResult(text) }
    }

    // Source language detected automatically (used in chat)
    fun translate(text: String, targetLang: String, onResult: (String) -> Unit) {
        languageId.identifyLanguage(text)
            .addOnSuccessListener { tag ->
                val source = TranslateLanguage.fromLanguageTag(tag)
                if (source == null || source == targetLang) {
                    onResult(text)
                    return@addOnSuccessListener
                }
                translateFrom(text, source, targetLang, onResult)
            }
            .addOnFailureListener { onResult(text) }
    }
}
