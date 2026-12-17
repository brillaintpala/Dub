package com.youdub.ai.media

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteOrder

object MediaTools {
    /** Decodes only the selected audio track and streams mono 16 kHz PCM to disk. */
    fun decodeToPcm16kMono(context: Context, source: Uri, output: File): Long {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(context, source, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("The selected video has no audio track")
            extractor.selectTrack(track)
            val inputFormat = extractor.getTrackFormat(track)
            val durationMs = (inputFormat.getLong(MediaFormat.KEY_DURATION) / 1000).coerceAtLeast(0)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME) ?: error("Unsupported audio format")
            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()
            output.parentFile?.mkdirs()
            var inputEnded = false
            var outputEnded = false
            var sampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
            var totalInputFrames = 0L
            var nextOutputFrame = 0.0
            BufferedOutputStream(FileOutputStream(output)).use { out ->
                val info = MediaCodec.BufferInfo()
                while (!outputEnded) {
                    if (!inputEnded) {
                        val inputIndex = decoder.dequeueInputBuffer(10_000)
                        if (inputIndex >= 0) {
                            val input = decoder.getInputBuffer(inputIndex) ?: error("Audio decoder input buffer unavailable")
                            input.clear()
                            val size = extractor.readSampleData(input, 0)
                            if (size < 0) {
                                decoder.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEnded = true
                            } else {
                                decoder.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime.coerceAtLeast(0), extractor.sampleFlags)
                                extractor.advance()
                            }
                        }
                    }
                    when (val outputIndex = decoder.dequeueOutputBuffer(info, 10_000)) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val format = decoder.outputFormat
                            sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEncoding = format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                        MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        else -> if (outputIndex >= 0) {
                            if (info.size > 0) {
                                val buffer = decoder.getOutputBuffer(outputIndex) ?: error("Audio decoder output buffer unavailable")
                                buffer.order(ByteOrder.LITTLE_ENDIAN)
                                buffer.position(info.offset); buffer.limit(info.offset + info.size)
                                val bytesPerSample = if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
                                val frameBytes = channels * bytesPerSample
                                while (buffer.remaining() >= frameBytes) {
                                    var mono = 0f
                                    repeat(channels) {
                                        mono += if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) buffer.float.coerceIn(-1f, 1f)
                                        else (buffer.short / 32768f)
                                    }
                                    mono /= channels.coerceAtLeast(1)
                                    val frame = totalInputFrames.toDouble()
                                    while (nextOutputFrame <= frame) {
                                        val value = (mono * 32767f).toInt().coerceIn(-32768, 32767)
                                        out.write(value and 0xff); out.write((value shr 8) and 0xff)
                                        nextOutputFrame += sampleRate.toDouble() / 16000.0
                                    }
                                    totalInputFrames++
                                }
                            }
                            outputEnded = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            decoder.releaseOutputBuffer(outputIndex, false)
                        }
                    }
                }
            }
            if (output.length() < 2) error("No decodable audio samples were found")
            return durationMs
        } catch (e: Exception) {
            output.delete()
            throw e
        } finally {
            runCatching { decoder?.stop() }
            decoder?.release()
            extractor.release()
        }
    }
}
