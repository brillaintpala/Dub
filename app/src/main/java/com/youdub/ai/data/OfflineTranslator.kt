package com.youdub.ai.data

import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.common.model.DownloadConditions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** ML Kit downloads real translation packs; translation runs on-device after model installation. */
class OfflineTranslator {
    private val codes = mapOf("English" to "en", "Spanish" to "es", "French" to "fr", "German" to "de", "Hindi" to "hi", "Japanese" to "ja", "Korean" to "ko", "Italian" to "it", "Portuguese" to "pt", "Russian" to "ru", "Arabic" to "ar", "Chinese" to "zh")
    fun supportedLanguages(): List<String> = codes.keys.toList()
    suspend fun translate(text: String, sourceLanguage: String, targetLanguage: String): String {
        val from = TranslateLanguage.fromLanguageTag(codes[sourceLanguage] ?: "en") ?: error("Offline source language is not supported on this device.")
        val to = TranslateLanguage.fromLanguageTag(codes[targetLanguage] ?: error("Offline target language is unsupported.")) ?: error("Offline target language is unavailable.")
        val translator = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(from).setTargetLanguage(to).build())
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).addOnSuccessListener { if (cont.isActive) cont.resume(Unit) }.addOnFailureListener { if (cont.isActive) cont.resumeWithException(it) }
            }
            return suspendCancellableCoroutine { cont -> translator.translate(text).addOnSuccessListener { if (cont.isActive) cont.resume(it) }.addOnFailureListener { if (cont.isActive) cont.resumeWithException(it) } }
        } finally { translator.close() }
    }
}
