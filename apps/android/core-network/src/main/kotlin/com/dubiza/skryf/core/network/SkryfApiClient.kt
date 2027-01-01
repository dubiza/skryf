package com.dubiza.skryf.core.network

import com.dubiza.skryf.core.model.ChangesResponseDto
import com.dubiza.skryf.core.model.ConflictErrorDto
import com.dubiza.skryf.core.model.HealthResponseDto
import com.dubiza.skryf.core.model.MoveRequestDto
import com.dubiza.skryf.core.model.MoveResponseDto
import com.dubiza.skryf.core.model.PutFileResponseDto
import com.dubiza.skryf.core.model.QuickCaptureResponseDto
import com.dubiza.skryf.core.model.QuickDailyRequestDto
import com.dubiza.skryf.core.model.QuickInboxRequestDto
import com.dubiza.skryf.core.model.SearchResponseDto
import com.dubiza.skryf.core.model.TreeResponseDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

fun defaultSkryfJson(): Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    isLenient = false
}

class SkryfHttpException(val statusCode: Int, message: String) : IOException("HTTP $statusCode: $message")

sealed class DownloadOutcome {
    data object NotModified : DownloadOutcome()
    data object NotFound : DownloadOutcome()
    data class Downloaded(
        val bytes: ByteArray,
        val sha256: String,
        val mtimeMs: Long,
        val seq: Long,
        val mimeType: String,
    ) : DownloadOutcome()
}

sealed class PutOutcome {
    data class Saved(val response: PutFileResponseDto) : PutOutcome()
    data class Conflict(val conflict: ConflictErrorDto) : PutOutcome()
}

class SkryfApiClient(
    private val httpClient: OkHttpClient,
    private val tokenProvider: TokenProvider,
    private val json: Json = defaultSkryfJson(),
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private suspend fun requireBaseUrl(): String =
        tokenProvider.currentServerUrl()?.trimEnd('/')
            ?: throw IOException("Not connected to a Skryf server")

    private suspend fun executeWithAuth(requestBuilder: Request.Builder): Response {
        val token = tokenProvider.getValidAccessToken(forceRefresh = false)
            ?: throw IOException("Missing authentication token")

        val firstReq = requestBuilder.header("Authorization", "Bearer $token").build()
        val firstRes = httpClient.newCall(firstReq).execute()
        if (firstRes.code != 401) return firstRes

        // Attempt a single transparent OAuth token refresh on 401
        val refreshed = try {
            tokenProvider.getValidAccessToken(forceRefresh = true)
        } catch (_: Exception) {
            null
        }
        if (refreshed.isNullOrBlank() || refreshed == token) {
            return firstRes
        }
        firstRes.close()
        val retryReq = requestBuilder.header("Authorization", "Bearer $refreshed").build()
        return httpClient.newCall(retryReq).execute()
    }

    suspend fun checkHealth(serverUrl: String? = null): HealthResponseDto = withContext(Dispatchers.IO) {
        val base = (serverUrl ?: requireBaseUrl()).trimEnd('/')
        val req = Request.Builder().url("$base/health").get().build()
        httpClient.newCall(req).execute().use { res ->
            val body = res.body?.string().orEmpty()
            if (!res.isSuccessful) throw SkryfHttpException(res.code, body)
            json.decodeFromString<HealthResponseDto>(body)
        }
    }

    suspend fun getTree(includeDeleted: Boolean = false): TreeResponseDto = withContext(Dispatchers.IO) {
        val base = requireBaseUrl()
        val req = Request.Builder().url("$base/api/sync/tree?includeDeleted=$includeDeleted").get()
        executeWithAuth(req).use { res ->
            val body = res.body?.string().orEmpty()
            if (!res.isSuccessful) throw SkryfHttpException(res.code, body)
            json.decodeFromString<TreeResponseDto>(body)
        }
    }

    suspend fun getChanges(sinceSeq: Long, limit: Int = 500): ChangesResponseDto = withContext(Dispatchers.IO) {
        val base = requireBaseUrl()
        val req = Request.Builder().url("$base/api/sync/changes?since=$sinceSeq&limit=$limit").get()
        executeWithAuth(req).use { res ->
            val body = res.body?.string().orEmpty()
            if (!res.isSuccessful) throw SkryfHttpException(res.code, body)
            json.decodeFromString<ChangesResponseDto>(body)
        }
    }

    suspend fun downloadFile(vaultPath: String, ifNoneMatchSha256: String? = null): DownloadOutcome =
        withContext(Dispatchers.IO) {
            val base = requireBaseUrl()
            val encoded = encodeVaultPath(vaultPath)
            val builder = Request.Builder().url("$base/api/sync/file/$encoded").get()
            if (!ifNoneMatchSha256.isNullOrBlank()) {
                builder.header("If-None-Match", "\"$ifNoneMatchSha256\"")
            }
            executeWithAuth(builder).use { res ->
                when (res.code) {
                    304 -> DownloadOutcome.NotModified
                    404 -> DownloadOutcome.NotFound
                    in 200..299 -> {
                        val bytes = res.body?.bytes() ?: ByteArray(0)
                        val sha = res.header("X-Skryf-Sha256") ?: CryptoHelpers.sha256Hex(bytes)
                        val mtime = res.header("X-Skryf-Mtime-Ms")?.toLongOrNull() ?: System.currentTimeMillis()
                        val seq = res.header("X-Skryf-Seq")?.toLongOrNull() ?: 0L
                        val mime = res.header("Content-Type") ?: "text/markdown; charset=utf-8"
                        DownloadOutcome.Downloaded(bytes, sha, mtime, seq, mime)
                    }
                    else -> throw SkryfHttpException(res.code, res.body?.string().orEmpty())
                }
            }
        }

    suspend fun downloadVersion(sha256: String): ByteArray? = withContext(Dispatchers.IO) {
        val base = requireBaseUrl()
        val req = Request.Builder().url("$base/api/sync/version/$sha256").get()
        executeWithAuth(req).use { res ->
            when (res.code) {
                404 -> null
                in 200..299 -> res.body?.bytes()
                else -> throw SkryfHttpException(res.code, res.body?.string().orEmpty())
            }
        }
    }

    suspend fun putFile(
        vaultPath: String,
        bytes: ByteArray,
        mimeType: String = "text/markdown; charset=utf-8",
        mtimeMs: Long = System.currentTimeMillis(),
        expectedBaseSha256: String? = null,
        autoMerge: Boolean = true,
    ): PutOutcome = withContext(Dispatchers.IO) {
        val base = requireBaseUrl()
        val encoded = encodeVaultPath(vaultPath)
        val mergeQuery = if (autoMerge) "?merge=auto" else ""
        val builder = Request.Builder()
            .url("$base/api/sync/file/$encoded$mergeQuery")
            .put(bytes.toRequestBody(mimeType.toMediaType()))
            .header("X-Mtime-Ms", mtimeMs.toString())
        if (!expectedBaseSha256.isNullOrBlank()) {
            builder.header("X-Base-Sha256", expectedBaseSha256)
        }

        executeWithAuth(builder).use { res ->
            val body = res.body?.string().orEmpty()
            when (res.code) {
                409 -> PutOutcome.Conflict(json.decodeFromString<ConflictErrorDto>(body))
                in 200..299 -> PutOutcome.Saved(json.decodeFromString<PutFileResponseDto>(body))
                else -> throw SkryfHttpException(res.code, body)
            }
        }
    }

    suspend fun moveFile(
        fromPath: String,
        toPath: String,
        rewriteLinks: Boolean = true,
    ): MoveResponseDto = withContext(Dispatchers.IO) {
        val base = requireBaseUrl()
        val payload = json.encodeToString(MoveRequestDto(fromPath, toPath, rewriteLinks))
        val req = Request.Builder()
            .url("$base/api/sync/move")
            .post(payload.toRequestBody(jsonMediaType))
        executeWithAuth(req).use { res ->
            val body = res.body?.string().orEmpty()
            if (!res.isSuccessful) throw SkryfHttpException(res.code, body)
            json.decodeFromString<MoveResponseDto>(body)
        }
    }

    suspend fun deleteFile(vaultPath: String, expectedBaseSha256: String? = null): Boolean =
        withContext(Dispatchers.IO) {
            val base = requireBaseUrl()
            val encoded = encodeVaultPath(vaultPath)
            val builder = Request.Builder().url("$base/api/sync/file/$encoded").delete()
            if (!expectedBaseSha256.isNullOrBlank()) {
                builder.header("X-Base-Sha256", expectedBaseSha256)
            }
            executeWithAuth(builder).use { res ->
                when (res.code) {
                    404 -> false
                    in 200..299 -> true
                    else -> throw SkryfHttpException(res.code, res.body?.string().orEmpty())
                }
            }
        }

    suspend fun quickDaily(request: QuickDailyRequestDto): QuickCaptureResponseDto =
        withContext(Dispatchers.IO) {
            val base = requireBaseUrl()
            val payload = json.encodeToString(request)
            val req = Request.Builder()
                .url("$base/api/quick/daily")
                .post(payload.toRequestBody(jsonMediaType))
            executeWithAuth(req).use { res ->
                val body = res.body?.string().orEmpty()
                if (!res.isSuccessful) throw SkryfHttpException(res.code, body)
                json.decodeFromString<QuickCaptureResponseDto>(body)
            }
        }

    suspend fun quickInbox(request: QuickInboxRequestDto): QuickCaptureResponseDto =
        withContext(Dispatchers.IO) {
            val base = requireBaseUrl()
            val payload = json.encodeToString(request)
            val req = Request.Builder()
                .url("$base/api/quick/inbox")
                .post(payload.toRequestBody(jsonMediaType))
            executeWithAuth(req).use { res ->
                val body = res.body?.string().orEmpty()
                if (!res.isSuccessful) throw SkryfHttpException(res.code, body)
                json.decodeFromString<QuickCaptureResponseDto>(body)
            }
        }

    suspend fun quickVoice(
        audioBytes: ByteArray,
        fileName: String = "voice.m4a",
        mimeType: String = "audio/mp4",
        target: String = "daily",
    ): QuickCaptureResponseDto = withContext(Dispatchers.IO) {
        val base = requireBaseUrl()
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("audio", fileName, audioBytes.toRequestBody(mimeType.toMediaType()))
            .build()
        val req = Request.Builder()
            .url("$base/api/quick/voice?target=${URLEncoder.encode(target, StandardCharsets.UTF_8.name())}")
            .post(multipart)
        executeWithAuth(req).use { res ->
            val body = res.body?.string().orEmpty()
            if (!res.isSuccessful) throw SkryfHttpException(res.code, body)
            json.decodeFromString<QuickCaptureResponseDto>(body)
        }
    }

    suspend fun searchOnline(
        query: String,
        mode: String = "hybrid",
        folder: String? = null,
        tag: String? = null,
        limit: Int = 20,
        expandGraph: Boolean = false,
    ): SearchResponseDto = withContext(Dispatchers.IO) {
        val base = requireBaseUrl()
        val url = buildString {
            append("$base/api/search?q=").append(URLEncoder.encode(query, StandardCharsets.UTF_8.name()))
            append("&mode=").append(URLEncoder.encode(mode, StandardCharsets.UTF_8.name()))
            append("&limit=").append(limit)
            append("&expandGraph=").append(expandGraph)
            if (!folder.isNullOrBlank()) {
                append("&folder=").append(URLEncoder.encode(folder, StandardCharsets.UTF_8.name()))
            }
            if (!tag.isNullOrBlank()) {
                append("&tag=").append(URLEncoder.encode(tag, StandardCharsets.UTF_8.name()))
            }
        }
        val req = Request.Builder().url(url).get()
        executeWithAuth(req).use { res ->
            val body = res.body?.string().orEmpty()
            if (!res.isSuccessful) throw SkryfHttpException(res.code, body)
            json.decodeFromString<SearchResponseDto>(body)
        }
    }

    companion object {
        fun encodeVaultPath(vaultPath: String): String =
            vaultPath.split('/').joinToString("/") { segment ->
                URLEncoder.encode(segment, StandardCharsets.UTF_8.name()).replace("+", "%20")
            }
    }
}
