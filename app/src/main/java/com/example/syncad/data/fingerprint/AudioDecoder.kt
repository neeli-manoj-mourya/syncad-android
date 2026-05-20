package com.example.syncad.data.fingerprint

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteOrder

/**
 * Decodes a compressed audio file (MP3, AAC, OGG…) to mono PCM-16 at a target
 * sample rate using the Android MediaCodec + MediaExtractor pipeline.
 *
 * Design
 * ──────
 *  • Streaming: emits rolling 30-second chunks via [onChunk] so heap usage is
 *    O(chunk) regardless of file length (critical for 90+ minute movie audio).
 *  • Downmix: multi-channel output is averaged to mono before resampling.
 *  • Resample: linear interpolation from native codec rate to [targetSampleRate].
 *    Sufficient quality for audio fingerprinting (no psychoacoustic artefacts
 *    that would affect spectral peak positions).
 *
 * Threading
 * ─────────
 * All MediaCodec work runs on [Dispatchers.IO].  [onChunk] suspends the caller
 * so heavy fingerprint processing happens on the downstream coroutine dispatcher.
 */
internal object AudioDecoder {

    private const val DECODE_TIMEOUT_US = 5_000L          // 5 ms per dequeue attempt
    private const val CHUNK_OUTPUT_SAMPLES = 30 * 16_000  // 30 s at 16 kHz target rate

    /** PCM encoding constant for 32-bit float (AudioFormat.ENCODING_PCM_FLOAT = 4). */
    private const val ENCODING_PCM_FLOAT = 4

    /**
     * Open [absolutePath], decode the first audio track, and call [onChunk] for
     * each ~30-second segment of decoded mono PCM-16 data.
     *
     * @param absolutePath    Local path to the audio file.
     * @param targetSampleRate Output sample rate in Hz (default 16 000).
     * @param onChunk         Suspension callback: receives (pcm16, offsetMs).
     *
     * @throws IllegalArgumentException if the file does not exist.
     * @throws IllegalStateException    if no audio track is found.
     */
    suspend fun decodeAndStream(
        absolutePath: String,
        targetSampleRate: Int = 16_000,
        onChunk: suspend (pcm16: ShortArray, offsetMs: Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        val file = File(absolutePath)
        require(file.exists()) { "Audio file not found: $absolutePath" }

        val extractor = MediaExtractor()
        extractor.setDataSource(absolutePath)

        val trackIndex = (0 until extractor.trackCount).firstOrNull { i ->
            extractor.getTrackFormat(i)
                .getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: throw IllegalStateException("No audio track found in: $absolutePath")

        extractor.selectTrack(trackIndex)
        val inputFormat = extractor.getTrackFormat(trackIndex)
        val mime = inputFormat.getString(MediaFormat.KEY_MIME)!!

        val nativeChannels   = inputFormat.getIntOrDefault(MediaFormat.KEY_CHANNEL_COUNT, 1)
        val nativeSampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)

        // How many native-rate mono samples correspond to one output chunk
        val samplesPerInputChunk =
            (CHUNK_OUTPUT_SAMPLES.toLong() * nativeSampleRate / targetSampleRate).toInt()

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(inputFormat, null, null, 0)
        codec.start()

        // Rolling accumulator of native-rate mono float samples
        val accumulator = ArrayList<Float>(samplesPerInputChunk * 2)
        var accStart = 0                  // logical start cursor into accumulator
        var outputOffsetMs = 0L
        var currentChannels = nativeChannels
        var currentEncoding = 2           // default: PCM_16
        var inputDone = false
        var outputDone = false
        val bufInfo = MediaCodec.BufferInfo()

        try {
            while (!outputDone && isActive) {

                // ── Feed input ────────────────────────────────────────────
                if (!inputDone) {
                    val inputId = codec.dequeueInputBuffer(DECODE_TIMEOUT_US)
                    if (inputId >= 0) {
                        val inputBuf = codec.getInputBuffer(inputId)!!
                        val sampleSize = extractor.readSampleData(inputBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(
                                inputId, 0, 0, 0L,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(
                                inputId, 0, sampleSize, extractor.sampleTime, 0
                            )
                            extractor.advance()
                        }
                    }
                }

                // ── Drain output ──────────────────────────────────────────
                val outputId = codec.dequeueOutputBuffer(bufInfo, DECODE_TIMEOUT_US)
                when {
                    outputId == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = codec.outputFormat
                        currentChannels = fmt.getIntOrDefault(MediaFormat.KEY_CHANNEL_COUNT, currentChannels)
                        currentEncoding = fmt.getIntOrDefault(MediaFormat.KEY_PCM_ENCODING, currentEncoding)
                    }

                    outputId >= 0 -> {
                        if (bufInfo.size > 0) {
                            val buf = codec.getOutputBuffer(outputId)!!
                            buf.position(bufInfo.offset)
                            buf.limit(bufInfo.offset + bufInfo.size)
                            buf.order(ByteOrder.LITTLE_ENDIAN)
                            drainToAccumulator(accumulator, buf, currentChannels, currentEncoding)
                        }
                        codec.releaseOutputBuffer(outputId, false)

                        if (bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                        }

                        // Emit complete chunks while accumulator is large enough
                        while ((accumulator.size - accStart) >= samplesPerInputChunk && isActive) {
                            val slice = FloatArray(samplesPerInputChunk) { accumulator[accStart + it] }
                            val resampled = resample(slice, nativeSampleRate, targetSampleRate)
                            onChunk(resampled.toShortArray(), outputOffsetMs)
                            outputOffsetMs += resampled.size.toLong() * 1000L / targetSampleRate
                            accStart += samplesPerInputChunk

                            // Compact accumulator to prevent unbounded growth
                            if (accStart >= samplesPerInputChunk) {
                                val tail = ArrayList<Float>(accumulator.size - accStart + 512)
                                for (i in accStart until accumulator.size) tail.add(accumulator[i])
                                accumulator.clear()
                                accumulator.addAll(tail)
                                accStart = 0
                            }
                        }
                    }
                }
            }

            // Flush remaining samples after EOS
            val remaining = accumulator.size - accStart
            if (remaining > 0 && isActive) {
                val tail = FloatArray(remaining) { accumulator[accStart + it] }
                val resampled = resample(tail, nativeSampleRate, targetSampleRate)
                if (resampled.isNotEmpty()) {
                    onChunk(resampled.toShortArray(), outputOffsetMs)
                }
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
            extractor.release()
        }
    }

    // -------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------

    private fun drainToAccumulator(
        accumulator: ArrayList<Float>,
        buf: java.nio.ByteBuffer,
        channels: Int,
        encoding: Int
    ) {
        if (encoding == ENCODING_PCM_FLOAT) {
            val floatBuf = buf.asFloatBuffer()
            val total = floatBuf.remaining()
            val mono  = total / channels
            for (i in 0 until mono) {
                var sum = 0f
                for (c in 0 until channels) sum += floatBuf.get()
                accumulator.add(sum / channels)
            }
        } else {
            // PCM_16
            val shortBuf = buf.asShortBuffer()
            val total = shortBuf.remaining()
            val mono  = total / channels
            for (i in 0 until mono) {
                var sum = 0f
                for (c in 0 until channels) sum += shortBuf.get() / 32768f
                accumulator.add(sum / channels)
            }
        }
    }

    /** Linear interpolation resampler — adequate quality for fingerprint spectra. */
    private fun resample(input: FloatArray, inputRate: Int, outputRate: Int): FloatArray {
        if (inputRate == outputRate || input.isEmpty()) return input
        val ratio = inputRate.toDouble() / outputRate
        val outputSize = (input.size / ratio).toInt().coerceAtLeast(1)
        return FloatArray(outputSize) { i ->
            val srcPos = i * ratio
            val srcIdx = srcPos.toInt().coerceIn(0, input.size - 1)
            val frac = (srcPos - srcIdx).toFloat()
            val a = input[srcIdx]
            val b = if (srcIdx + 1 < input.size) input[srcIdx + 1] else a
            a + frac * (b - a)
        }
    }

    private fun FloatArray.toShortArray(): ShortArray =
        ShortArray(size) { (this[it].coerceIn(-1f, 1f) * 32767f).toInt().toShort() }

    private fun MediaFormat.getIntOrDefault(key: String, default: Int): Int =
        if (containsKey(key)) getInteger(key) else default
}

