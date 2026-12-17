package com.youdub.ai.worker

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.Data
import com.youdub.ai.MediaJob
import com.youdub.ai.YouDubApp
import com.youdub.ai.media.MediaTools
import com.youdub.ai.network.NvidiaClient
import java.io.File
import java.security.MessageDigest

class DubWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val uriText = inputData.getString(KEY_URI) ?: return Result.failure(errorData("Missing video URI"))
        val title = inputData.getString(KEY_TITLE) ?: "Dubbed video"
        val target = inputData.getString(KEY_TARGET) ?: "Spanish"
        val jobId = id.toString()
        val dao = (applicationContext as YouDubApp).database.jobs()
        val base = File(applicationContext.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "YouDub AI").apply { mkdirs() }
        val audioIn = File(applicationContext.cacheDir, "$jobId-source.pcm")
        val audioOut = File(base, "${safeName(title)}-$jobId-dub.wav")
        val subtitleOut = File(base, "${safeName(title)}-$jobId-$target.srt")
        val tempTranscript = File(base, "${safeName(title)}-$jobId-transcript.txt")
        val cacheDir = File(applicationContext.filesDir, "dub-cache").apply { mkdirs() }
        val sourceSize = runCatching { applicationContext.contentResolver.openAssetFileDescriptor(Uri.parse(uriText), "r").use { it?.length ?: -1L } }.getOrDefault(-1L)
        val cacheKey = MessageDigest.getInstance("SHA-256").digest("$uriText|$sourceSize|$target|nim-v1".toByteArray()).joinToString("") { "%02x".format(it) }
        val cachedAudio = File(cacheDir, "$cacheKey.wav")
        val cachedSrt = File(cacheDir, "$cacheKey.srt")
        return try {
            setForeground(createForegroundInfo(title))
            dao.upsert(MediaJob(jobId, uriText, title, target, "Queued"))
            val (ttsLanguage, voice) = ttsOptions(target)
            if (cachedAudio.isFile && cachedSrt.isFile) {
                cachedAudio.copyTo(audioOut, overwrite = true); cachedSrt.copyTo(subtitleOut, overwrite = true)
                dao.upsert(MediaJob(jobId, uriText, title, target, "Reused cached dub assets", audioOut.absolutePath, subtitleOut.absolutePath))
                return Result.success(Data.Builder().putString("audio", audioOut.absolutePath).putString("subtitles", subtitleOut.absolutePath).putBoolean("cache_hit", true).build())
            }
            stage("Extracting source audio", 8, dao, jobId, uriText, title, target)
            val durationMs = MediaTools.decodeToPcm16kMono(applicationContext, Uri.parse(uriText), audioIn)
            stage("Transcribing with NVIDIA Whisper", 24, dao, jobId, uriText, title, target)
            val client = NvidiaClient(applicationContext)
            val transcript = client.transcribe(audioIn) { attempt -> setProgress(Data.Builder().putInt("progress", 24).putString("stage", "Retrying transcription ($attempt/3)").build()) }
            tempTranscript.writeText(transcript)
            stage("Translating with NVIDIA NIM", 50, dao, jobId, uriText, title, target)
            val translated = client.translate(transcript, target) { attempt -> setProgress(Data.Builder().putInt("progress", 50).putString("stage", "Retrying translation ($attempt/3)").build()) }
            stage("Generating dubbed speech", 76, dao, jobId, uriText, title, target)
            val speech = client.synthesize(translated, ttsLanguage, voice) { attempt -> setProgress(Data.Builder().putInt("progress", 76).putString("stage", "Retrying voice generation ($attempt/3)").build()) }
            if (speech.isEmpty()) throw IllegalStateException("NVIDIA TTS returned empty audio; no output was saved.")
            audioOut.writeBytes(speech)
            stage("Writing subtitle file", 91, dao, jobId, uriText, title, target)
            subtitleOut.writeText(buildSrt(translated, durationMs))
            cachedAudio.parentFile?.mkdirs(); audioOut.copyTo(cachedAudio, overwrite = true); subtitleOut.copyTo(cachedSrt, overwrite = true)
            dao.upsert(MediaJob(jobId, uriText, title, target, "Audio + subtitles ready", audioOut.absolutePath, subtitleOut.absolutePath))
            setProgress(Data.Builder().putInt("progress", 100).putString("stage", "Dub assets ready").putString("audio", audioOut.absolutePath).putString("subtitles", subtitleOut.absolutePath).build())
            Result.success(Data.Builder().putString("audio", audioOut.absolutePath).putString("subtitles", subtitleOut.absolutePath).putString("transcript", tempTranscript.absolutePath).build())
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = e.message ?: "Processing failed."
            runCatching { dao.upsert(MediaJob(jobId, uriText, title, target, "Failed: $message")) }
            Result.failure(errorData(message))
        } finally { audioIn.delete() }
    }

    private fun createForegroundInfo(title: String): ForegroundInfo {
        val channelId = "youdub_processing"
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(NotificationChannel(channelId, "Dubbing jobs", NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(applicationContext, channelId)
            .setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("Dubbing $title")
            .setContentText("YouDub AI is processing audio in the background").setOngoing(true).setOnlyAlertOnce(true).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(7301, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(7301, notification)
    }

    private suspend fun stage(label: String, percent: Int, dao: com.youdub.ai.MediaJobDao, id: String, uri: String, title: String, target: String) {
        setProgress(Data.Builder().putInt("progress", percent).putString("stage", label).build())
        dao.upsert(MediaJob(id, uri, title, target, label))
    }
    private fun errorData(message: String) = Data.Builder().putString("error", message).build()
    private fun ttsOptions(language: String): Pair<String, String> = when (language) {
        "Spanish" -> "es-US" to "Magpie-Multilingual.ES-US.Diego"
        "French" -> "fr-FR" to "Magpie-Multilingual.FR-FR.Louise"
        "German" -> "de-DE" to "Magpie-Multilingual.DE-DE.Mia"
        "Hindi" -> "hi-IN" to "Magpie-Multilingual.HI-IN.Aria"
        "Japanese" -> "ja-JP" to "Magpie-Multilingual.JA-JP.Isabela"
        "Korean" -> "ko-KR" to "Magpie-Multilingual.KO-KR.Sofia"
        "Italian" -> "it-IT" to "Magpie-Multilingual.IT-IT.Aria"
        "Portuguese" -> "pt-BR" to "Magpie-Multilingual.PT-BR.Aria"
        "Arabic" -> "ar-XA" to "Magpie-Multilingual.AR-XA.Aria"
        "Chinese" -> "zh-CN" to "Magpie-Multilingual.ZH-CN.Long"
        else -> throw IllegalArgumentException("Magpie's configured multilingual voice set does not include $language.")
    }
    private fun safeName(value: String) = value.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_').take(50).ifBlank { "YouDub" }
    private fun buildSrt(text: String, durationMs: Long): String {
        val end = if (durationMs > 0) durationMs else 60_000L
        val endStamp = "%02d:%02d:%02d,%03d".format(end / 3_600_000, end / 60_000 % 60, end / 1000 % 60, end % 1000)
        return "1\n00:00:00,000 --> $endStamp\n${text.trim()}\n"
    }
    companion object {
        const val KEY_URI = "source_uri"; const val KEY_TITLE = "title"; const val KEY_TARGET = "target"
        fun request(uri: String, title: String, target: String) = androidx.work.OneTimeWorkRequestBuilder<DubWorker>()
            .setInputData(Data.Builder().putString(KEY_URI, uri).putString(KEY_TITLE, title).putString(KEY_TARGET, target).build())
            .addTag("dubbing").build()
    }
}
