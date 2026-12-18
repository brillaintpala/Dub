package com.youdub.ai.network

import android.content.Context
import com.youdub.ai.data.SecureSettings
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import com.google.protobuf.ByteString
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.okhttp.OkHttpChannelBuilder
import io.grpc.stub.MetadataUtils
import nvidia.riva.RivaAudio.AudioEncoding
import nvidia.riva.asr.RivaAsr.RecognitionConfig
import nvidia.riva.asr.RivaAsr.RecognizeRequest
import nvidia.riva.asr.RivaSpeechRecognitionGrpc
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.Locale
import kotlinx.coroutines.delay

class NvidiaClient(context: Context) {
    private val context = context.applicationContext
    private val key = SecureSettings(this.context).getApiKey()
    private val http = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(180, TimeUnit.SECONDS).build()
    private val base = "https://integrate.api.nvidia.com/v1"

    private fun request(url: String, body: okhttp3.RequestBody, contentType: String? = "application/json"): String {
        if (key.isBlank()) throw IllegalStateException("Add an NVIDIA API key in Settings before starting cloud dubbing.")
        val builder = Request.Builder().url(url).header("Authorization", "Bearer $key").header("Accept", "application/json")
        if (contentType != null) builder.header("Content-Type", contentType)
        val req = builder.post(body).build()
        http.newCall(req).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val detail = runCatching { JSONObject(text).optJSONObject("error")?.optString("message") }.getOrNull().orEmpty()
                val message = when (response.code) {
                    401, 403 -> "NVIDIA rejected the API key (HTTP ${response.code}). Check Settings."
                    429 -> "NVIDIA rate limit or quota reached (HTTP 429). Try again later or check your NVIDIA account."
                    else -> "NVIDIA request failed (HTTP ${response.code})${if (detail.isNotBlank()) ": $detail" else ""}."
                }
                val quotaExceeded = response.code == 429 && detail.contains(Regex("quota|limit exceeded|credits", RegexOption.IGNORE_CASE))
                throw ApiException(if (quotaExceeded) 402 else response.code, message)
            }
            return text
        }
    }

    fun discoverModels(): List<String> {
        if (key.isBlank()) throw IllegalStateException("Save an NVIDIA API key first.")
        val request = Request.Builder().url("$base/models").header("Authorization", "Bearer $key").get().build()
        http.newCall(request).execute().use { response ->
            val content = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw ApiException(response.code, "Model discovery is unavailable for this key or endpoint (HTTP ${response.code}).")
            val data = JSONObject(content).optJSONArray("data") ?: throw IOException("The NVIDIA models endpoint returned an unexpected response.")
            return (0 until data.length()).mapNotNull { data.optJSONObject(it)?.optString("id")?.takeIf(String::isNotBlank) }
        }
    }

    /** Uses NVIDIA's voice catalog and caches the response locally for 7 days. */
    fun defaultVoice(languageCode: String): String {
        if (key.isBlank()) throw IllegalStateException("Add an NVIDIA API key in Settings before starting cloud dubbing.")
        val prefs = context.getSharedPreferences("nvidia_voice_catalog", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val cachedJson = prefs.getString("catalog", null)
        var voices = cachedJson?.let(::parseVoiceCatalog).orEmpty()
        val fetchedAt = prefs.getLong("fetched_at", 0L)
        if (voices.isEmpty() || now - fetchedAt > 7L * 24 * 60 * 60 * 1000) {
            val catalogRequest = Request.Builder().url("$TTS_BASE_URL/list_voices").header("Authorization", "Bearer $key").get().build()
            val fresh = http.newCall(catalogRequest).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw ApiException(response.code, "NVIDIA voice catalog unavailable (HTTP ${response.code}).")
                body
            }
            voices = parseVoiceCatalog(fresh)
            if (voices.isEmpty()) throw IOException("NVIDIA voice catalog returned no voice IDs.")
            prefs.edit().putString("catalog", fresh).putLong("fetched_at", now).apply()
        }
        val prefix = "Magpie-Multilingual.${languageCode.uppercase(Locale.US)}."
        return voices.firstOrNull { it.startsWith(prefix, ignoreCase = true) }
            ?: throw IllegalArgumentException("NVIDIA's current Magpie voice catalog has no voice for $languageCode.")
    }

    private fun parseVoiceCatalog(raw: String): List<String> = runCatching {
        val root = JSONObject(raw); val output = mutableListOf<String>()
        val direct = root.optJSONArray("voices")
        if (direct != null) for (i in 0 until direct.length()) direct.optString(i).takeIf(String::isNotBlank)?.let(output::add)
        val keys = root.keys()
        while (keys.hasNext()) {
            val item = root.optJSONObject(keys.next()) ?: continue
            val list = item.optJSONArray("voices") ?: continue
            for (i in 0 until list.length()) list.optString(i).takeIf(String::isNotBlank)?.let(output::add)
        }
        output.distinct()
    }.getOrDefault(emptyList())

    suspend fun transcribe(pcmAudio: File, onRetry: suspend (Int) -> Unit): String {
        if (key.isBlank()) throw IllegalStateException("Add an NVIDIA API key in Settings before starting cloud dubbing.")
        val headers = Metadata().apply {
            put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer $key")
            put(Metadata.Key.of("function-id", Metadata.ASCII_STRING_MARSHALLER), ASR_FUNCTION_ID)
        }
        val channel: ManagedChannel = OkHttpChannelBuilder.forAddress("grpc.nvcf.nvidia.com", 443).useTransportSecurity()
            .intercept(MetadataUtils.newAttachHeadersInterceptor(headers)).build()
        try {
            val stub = RivaSpeechRecognitionGrpc.newBlockingStub(channel)
            val config = RecognitionConfig.newBuilder().setEncoding(AudioEncoding.LINEAR_PCM).setSampleRateHertz(16000)
                .setAudioChannelCount(1).setLanguageCode("multi").setMaxAlternatives(1)
                .setEnableAutomaticPunctuation(true).setEnableWordTimeOffsets(true).build()
            val bytesPerChunk = 16000L * 2L * 30L
            val transcripts = mutableListOf<String>()
            RandomAccessFile(pcmAudio, "r").use { file ->
                var offset = 0L
                while (offset < file.length()) {
                    val count = minOf(bytesPerChunk, file.length() - offset).toInt()
                    if (count < 2) break
                    val chunk = ByteArray(count); file.seek(offset); file.readFully(chunk)
                    val request = RecognizeRequest.newBuilder().setConfig(config).setAudio(ByteString.copyFrom(chunk)).build()
                    val response = retry(onRetry) {
                        try { stub.withDeadlineAfter(180, TimeUnit.SECONDS).recognize(request) }
                        catch (e: StatusRuntimeException) {
                            val code = when (e.status.code) {
                                Status.Code.UNAUTHENTICATED -> 401; Status.Code.PERMISSION_DENIED -> 403
                                Status.Code.INVALID_ARGUMENT -> 400; Status.Code.RESOURCE_EXHAUSTED -> 429
                                Status.Code.DEADLINE_EXCEEDED -> 504; else -> 503
                            }
                            throw ApiException(code, "NVIDIA Riva ASR failed (${e.status.code}): ${e.status.description ?: "no detail"}")
                        }
                    }
                    for (result in response.resultsList) if (result.alternativesCount > 0) result.getAlternatives(0).transcript.trim().takeIf(String::isNotBlank)?.let(transcripts::add)
                    offset += count
                }
            }
            return transcripts.joinToString(" ").ifBlank { throw IOException("NVIDIA Riva returned no transcript.") }
        } finally { channel.shutdownNow() }
    }

    suspend fun translate(text: String, target: String, onRetry: suspend (Int) -> Unit): String {
        val translated = mutableListOf<String>()
        for (chunk in splitText(text, 2400)) {
            val part = retry(onRetry) {
                val payload = JSONObject().put("model", "meta/llama-3.1-8b-instruct")
                    .put("temperature", 0.1).put("max_tokens", 4096)
                    .put("messages", org.json.JSONArray().put(JSONObject().put("role", "system").put("content", "Translate the supplied speech into $target. Keep meaning and spoken style. Return only the translation, without commentary."))
                        .put(JSONObject().put("role", "user").put("content", chunk))).toString()
                val raw = request("$base/chat/completions", payload.toRequestBody("application/json".toMediaType()), "application/json")
                JSONObject(raw).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim()
            }
            translated += part
        }
        return translated.joinToString(" ").ifBlank { throw IOException("Translation returned no text.") }
    }

    suspend fun synthesize(text: String, languageCode: String, voice: String, onRetry: suspend (Int) -> Unit): ByteArray {
        val pcm = ByteArrayOutputStream()
        for (chunk in splitText(text, 1200)) pcm.write(retry(onRetry) { synthesizeChunk(chunk, languageCode, voice) })
        if (pcm.size() == 0) throw IOException("TTS returned no audio samples.")
        return toWav(pcm.toByteArray(), 22050, 1)
    }

    private fun synthesizeChunk(text: String, languageCode: String, voice: String): ByteArray {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("text", text).addFormDataPart("language", languageCode)
            .addFormDataPart("voice", voice).addFormDataPart("encoding", "LINEAR_PCM")
            .addFormDataPart("sample_rate_hz", "22050").build()
        val req = Request.Builder().url(TTS_URL).header("Authorization", "Bearer $key").post(body).build()
        return http.newCall(req).execute().use { response ->
            if (!response.isSuccessful) {
                val textError = response.body?.string().orEmpty()
                val quota = response.code == 429 && textError.contains(Regex("quota|limit exceeded|credits", RegexOption.IGNORE_CASE))
                throw ApiException(if (quota) 402 else response.code, "NVIDIA Magpie TTS failed (HTTP ${response.code})${if (response.code == 429) ": rate limit/quota reached." else ": $textError"}")
            }
            val bytes = response.body?.bytes() ?: throw IOException("TTS returned an empty audio file.")
            if (bytes.size < 4) throw IOException("TTS returned an empty or invalid audio payload.")
            if (bytes.copyOfRange(0, 4).decodeToString() == "RIFF") wavPayload(bytes) else bytes
        }
    }

    private fun wavPayload(wav: ByteArray): ByteArray {
        var offset = 12
        while (offset + 8 <= wav.size) {
            val name = wav.copyOfRange(offset, offset + 4).decodeToString()
            val length = java.nio.ByteBuffer.wrap(wav, offset + 4, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
            val dataStart = offset + 8
            if (name == "data" && length >= 0 && dataStart + length <= wav.size) return wav.copyOfRange(dataStart, dataStart + length)
            offset = dataStart + length + (length and 1)
        }
        throw IOException("NVIDIA returned a malformed WAV payload.")
    }

    private fun splitText(text: String, maxChars: Int): List<String> {
        val sentences = text.trim().split(Regex("(?<=[.!?。！？])\\s+")).filter(String::isNotBlank)
        val chunks = mutableListOf<String>(); var current = StringBuilder()
        for (sentence in sentences) {
            var remaining = sentence
            while (remaining.length > maxChars) {
                val cut = remaining.lastIndexOf(' ', maxChars).takeIf { it > maxChars / 2 } ?: maxChars
                val piece = remaining.substring(0, cut).trim()
                if (current.isNotEmpty()) { chunks += current.toString(); current = StringBuilder() }
                chunks += piece; remaining = remaining.substring(cut).trim()
            }
            if (current.isNotEmpty() && current.length + remaining.length + 1 > maxChars) { chunks += current.toString(); current = StringBuilder() }
            if (current.isNotEmpty()) current.append(' ')
            current.append(remaining)
        }
        if (current.isNotEmpty()) chunks += current.toString()
        return chunks.ifEmpty { listOf(text.trim()) }.filter(String::isNotBlank)
    }

    private fun toWav(pcm: ByteArray, sampleRate: Int, channels: Int): ByteArray {
        val header = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()); header.putInt(36 + pcm.size); header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray()); header.putInt(16); header.putShort(1); header.putShort(channels.toShort())
        header.putInt(sampleRate); header.putInt(sampleRate * channels * 2); header.putShort((channels * 2).toShort()); header.putShort(16)
        header.put("data".toByteArray()); header.putInt(pcm.size)
        return header.array() + pcm
    }

    companion object {
        private const val ASR_FUNCTION_ID = "b702f636-f60c-4a3d-a6f4-f3568c13bd7d"
        private const val TTS_BASE_URL = "https://877104f7-e885-42b9-8de8-f6e4c6303969.invocation.api.nvcf.nvidia.com/v1/audio"
        private const val TTS_URL = "$TTS_BASE_URL/synthesize"
    }

    private suspend fun <T> retry(onRetry: suspend (Int) -> Unit, block: () -> T): T {
        var wait = 1000L
        for (attempt in 0..3) try { return block() } catch (e: ApiException) {
            if (e.code == 401 || e.code == 403 || e.code == 400 || e.code == 402 || attempt == 3) throw e
            onRetry(attempt + 1); delay(wait); wait = (wait * 2).coerceAtMost(8000)
        } catch (e: IOException) {
            if (attempt == 3) throw e
            onRetry(attempt + 1); delay(wait); wait = (wait * 2).coerceAtMost(8000)
        }
        error("Retry loop ended unexpectedly")
    }
}

class ApiException(val code: Int, message: String) : IOException(message)
