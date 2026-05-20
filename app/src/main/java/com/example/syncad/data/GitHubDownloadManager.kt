package com.example.syncad.data

import android.content.Context
import com.example.syncad.domain.model.DownloadedAssets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

data class AssetDownloadProgress(
    val fileName: String,
    val fileIndex: Int,
    val totalFiles: Int,
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val fileProgressPercent: Int,
    val message: String
)

class GitHubDownloadManager(
    private val context: Context,
    private val okHttpClient: OkHttpClient = defaultClient()
) {
    suspend fun downloadAssets(
        onProgress: (AssetDownloadProgress) -> Unit = {}
    ): Result<DownloadedAssets> = withContext(Dispatchers.IO) {
        runCatching {
            val assetDir = File(context.filesDir, ASSET_DIR_NAME)
            if (!assetDir.exists() && !assetDir.mkdirs()) {
                throw IOException("Failed to create asset directory: ${assetDir.absolutePath}")
            }

            val specs = listOf(
                AssetSpec(ORIGINAL_MOVIE_AUDIO_URL, "og_audio.mp3"),
                AssetSpec(AUDIO_DESCRIPTION_AUDIO_URL, "og_audio_two.mp3"),
                AssetSpec(SUBTITLE_FILE_URL, "og_description.srt")
            )

            val localPaths = mutableMapOf<String, String>()

            specs.forEachIndexed { index, spec ->
                val file = ensureDownloaded(
                    directory = assetDir,
                    spec = spec,
                    fileIndex = index + 1,
                    totalFiles = specs.size,
                    onProgress = onProgress
                )
                localPaths[spec.url] = file.absolutePath
            }

            DownloadedAssets(
                originalMovieAudioPath = localPaths.getValue(ORIGINAL_MOVIE_AUDIO_URL),
                audioDescriptionAudioPath = localPaths.getValue(AUDIO_DESCRIPTION_AUDIO_URL),
                subtitleFilePath = localPaths.getValue(SUBTITLE_FILE_URL)
            )
        }
    }

    private suspend fun ensureDownloaded(
        directory: File,
        spec: AssetSpec,
        fileIndex: Int,
        totalFiles: Int,
        onProgress: (AssetDownloadProgress) -> Unit
    ): File {
        val destination = File(directory, spec.fileName)
        if (isValidFile(destination)) {
            onProgress(
                AssetDownloadProgress(
                    fileName = spec.fileName,
                    fileIndex = fileIndex,
                    totalFiles = totalFiles,
                    bytesDownloaded = destination.length(),
                    totalBytes = destination.length(),
                    fileProgressPercent = 100,
                    message = "Using cached file"
                )
            )
            return destination
        }

        return downloadWithRetry(destination, spec, fileIndex, totalFiles, onProgress)
    }

    private suspend fun downloadWithRetry(
        destination: File,
        spec: AssetSpec,
        fileIndex: Int,
        totalFiles: Int,
        onProgress: (AssetDownloadProgress) -> Unit
    ): File {
        var lastError: Throwable? = null

        for (attempt in 1..MAX_RETRIES) {
            try {
                val downloadedFile = downloadOnce(destination, spec, fileIndex, totalFiles, onProgress)
                if (!isValidFile(downloadedFile)) {
                    throw IOException("Integrity check failed for ${downloadedFile.name}")
                }
                return downloadedFile
            } catch (exception: Throwable) {
                lastError = exception
                if (!shouldRetry(exception) || attempt >= MAX_RETRIES) {
                    throw IOException(
                        "Failed downloading ${spec.fileName} after $MAX_RETRIES attempts",
                        lastError
                    )
                }
                delay((RETRY_BASE_DELAY_MS * attempt).toLong())
            }
        }

        throw IOException("Failed downloading ${spec.fileName} after $MAX_RETRIES attempts", lastError)
    }

    private fun downloadOnce(
        destination: File,
        spec: AssetSpec,
        fileIndex: Int,
        totalFiles: Int,
        onProgress: (AssetDownloadProgress) -> Unit
    ): File {
        val tempFile = File(destination.parentFile, "${destination.name}.tmp")
        if (tempFile.exists()) {
            tempFile.delete()
        }

        val request = Request.Builder()
            .url(spec.url)
            .get()
            .build()

        val call = okHttpClient.newCall(request)
        call.execute().use { response ->
            if (!response.isSuccessful) {
                throw createHttpException(spec.url, response.code)
            }

            val responseBody = response.body ?: throw IOException("Empty response body for ${spec.fileName}")
            val expectedBytes = responseBody.contentLength()

            var downloadedBytes = 0L
            responseBody.byteStream().use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val bytesRead = input.read(buffer)
                        if (bytesRead == -1) break

                        output.write(buffer, 0, bytesRead)
                        downloadedBytes += bytesRead

                        onProgress(
                            AssetDownloadProgress(
                                fileName = spec.fileName,
                                fileIndex = fileIndex,
                                totalFiles = totalFiles,
                                bytesDownloaded = downloadedBytes,
                                totalBytes = expectedBytes,
                                fileProgressPercent = toPercent(downloadedBytes, expectedBytes),
                                message = "Downloading"
                            )
                        )
                    }
                }
            }

            verifyIntegrity(tempFile, expectedBytes, spec.fileName)
        }

        if (destination.exists() && !destination.delete()) {
            throw IOException("Unable to replace existing file ${destination.absolutePath}")
        }
        if (!tempFile.renameTo(destination)) {
            throw IOException("Unable to finalize file ${destination.absolutePath}")
        }

        onProgress(
            AssetDownloadProgress(
                fileName = spec.fileName,
                fileIndex = fileIndex,
                totalFiles = totalFiles,
                bytesDownloaded = destination.length(),
                totalBytes = destination.length(),
                fileProgressPercent = 100,
                message = "Completed"
            )
        )

        return destination
    }

    private fun verifyIntegrity(file: File, expectedBytes: Long, fileName: String) {
        if (!isValidFile(file)) {
            throw IOException("Downloaded file is invalid: $fileName")
        }
        if (expectedBytes > 0 && file.length() != expectedBytes) {
            throw IOException(
                "Integrity mismatch for $fileName (expected=$expectedBytes actual=${file.length()})"
            )
        }
    }

    private fun isValidFile(file: File): Boolean {
        return file.exists() && file.isFile && file.canRead() && file.length() > 0L
    }

    private fun shouldRetry(error: Throwable): Boolean {
        return error is IOException || error is RetryableDownloadException
    }

    private fun createHttpException(url: String, code: Int): Throwable {
        return if (code in 500..599 || code == 408 || code == 429) {
            RetryableDownloadException("HTTP $code for $url")
        } else {
            IOException("HTTP $code for $url")
        }
    }

    private data class AssetSpec(
        val url: String,
        val fileName: String
    )

    private class RetryableDownloadException(message: String) : IOException(message)

    companion object {
        const val ORIGINAL_MOVIE_AUDIO_URL =
            "https://raw.githubusercontent.com/manojmourya2505/ac-cc/main/manasanamaha_audio.mp3"
        const val AUDIO_DESCRIPTION_AUDIO_URL =
            "https://raw.githubusercontent.com/manojmourya2505/ac-cc/main/manasanamaha_audio_two.mp3"
        const val SUBTITLE_FILE_URL =
            "https://raw.githubusercontent.com/manojmourya2505/ac-cc/main/manasanamaha_description.srt"

        private const val ASSET_DIR_NAME = "cinesync-assets"
        private const val MAX_RETRIES = 3
        private const val RETRY_BASE_DELAY_MS = 1_000
        private const val BUFFER_SIZE = 8 * 1024

        private fun toPercent(downloadedBytes: Long, totalBytes: Long): Int {
            if (totalBytes <= 0L) return -1
            return ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
        }

        private fun defaultClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .callTimeout(60, TimeUnit.SECONDS)
                .build()
        }
    }
}
