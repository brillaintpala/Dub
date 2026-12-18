package com.youdub.ai.data

import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.common.model.DownloadConditions
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** ML Kit downloads real translation packs; translation runs on-device after model installation. */
class OfflineTranslator {
    private val languages: Map<String, String> by lazy {
        TranslateLanguage.getAllLanguages().mapNotNull { tag ->
            val name = Locale.forLanguageTag(tag).getDisplayLanguage(Locale.ENGLISH)
                .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ENGLISH) else it.toString() }
            name.takeIf(String::isNotBlank)?.let { it to tag }
        }.toMap()
    }

    fun supportedLanguages(): List<String> = languages.keys.sorted()

    suspend fun translate(text: String, sourceLanguage: String, targetLanguage: String): String {
        val from = resolve(sourceLanguage)
        val to = resolve(targetLanguage)
        val translator = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(from).setTargetLanguage(to).build())
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).addOnSuccessListener { if (cont.isActive) cont.resume(Unit) }.addOnFailureListener { if (cont.isActive) cont.resumeWithException(it) }
            }
            return suspendCancellableCoroutine { cont -> translator.translate(text).addOnSuccessListener { if (cont.isActive) cont.resume(it) }.addOnFailureListener { if (cont.isActive) cont.resumeWithException(it) } }
        } finally { translator.close() }
    }

    private fun resolve(value: String): String = TranslateLanguage.fromLanguageTag(value)
        ?: languages.entries.firstOrNull { it.key.equals(value, ignoreCase = true) }?.value
        ?: error("Offline translation does not support $value on this device.")
}
