package com.dubiza.skryf.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class HealthResponseDto(
    val ok: Boolean,
    val service: String = "skryf",
    val version: String = "0.2.0",
)

@Serializable
data class FileRecordDto(
    val path: String,
    val sha256: String,
    val size: Long,
    @SerialName("mime_type") val mimeType: String,
    @SerialName("is_markdown") val isMarkdown: Int = 1,
    @SerialName("mtime_ms") val mtimeMs: Long,
    @SerialName("updated_at") val updatedAt: Long,
    val deleted: Int = 0,
    @SerialName("last_seq") val lastSeq: Long,
)

@Serializable
data class ChangeRecordDto(
    val seq: Long,
    val path: String,
    val op: String,
    @SerialName("old_path") val oldPath: String? = null,
    @SerialName("prev_sha256") val prevSha256: String? = null,
    @SerialName("new_sha256") val newSha256: String? = null,
    val actor: String = "",
    @SerialName("created_at") val createdAt: Long = 0L,
)

@Serializable
data class ChangesResponseDto(
    val cursor: Long,
    val hasMore: Boolean,
    val changes: List<ChangeRecordDto>,
)

@Serializable
data class TreeResponseDto(
    val latestSeq: Long,
    val files: List<FileRecordDto>,
)

@Serializable
data class PutFileResponseDto(
    val path: String,
    val sha256: String,
    val size: Long,
    val mimeType: String = "text/markdown; charset=utf-8",
    val mtimeMs: Long,
    val seq: Long,
    val merged: Boolean = false,
    val unchanged: Boolean = false,
)

@Serializable
data class ConflictErrorDto(
    val error: String,
    val currentSha256: String,
    val currentMtimeMs: Long = 0L,
    val hasBaseVersion: Boolean = false,
    val conflictMarkdown: String? = null,
)

@Serializable
data class MoveRequestDto(
    val fromPath: String,
    val toPath: String,
    val rewriteLinks: Boolean = true,
)

@Serializable
data class UpdatedBacklinkDto(
    val path: String,
    val rewrittenCount: Int,
    val seq: Long,
)

@Serializable
data class MoveResponseDto(
    val fromPath: String,
    val toPath: String,
    val seq: Long,
    val updatedBacklinks: List<UpdatedBacklinkDto> = emptyList(),
)

@Serializable
data class QuickDailyRequestDto(
    val text: String,
    val asTask: Boolean = false,
    val heading: String? = null,
    val date: String? = null,
    val folder: String = "Daily",
    val includeTimestamp: Boolean = true,
)

@Serializable
data class QuickInboxRequestDto(
    val title: String? = null,
    val text: String,
    val tags: List<String> = listOf("inbox"),
)

@Serializable
data class QuickCaptureResponseDto(
    val path: String,
    val sha256: String,
    val size: Long = 0L,
    val mimeType: String = "text/markdown; charset=utf-8",
    val mtimeMs: Long = 0L,
    val seq: Long = 0L,
    val merged: Boolean = false,
    val unchanged: Boolean = false,
    val entry: String? = null,
    val transcript: String? = null,
)

@Serializable
data class GraphContextDto(
    val outgoingLinks: List<String> = emptyList(),
    val backlinks: List<String> = emptyList(),
)

@Serializable
data class SearchResultItemDto(
    val path: String,
    val title: String,
    val score: Double = 0.0,
    val sources: List<String> = emptyList(),
    val snippet: String = "",
    val heading: String? = null,
    val tags: List<String> = emptyList(),
    val frontmatter: JsonObject? = null,
    val graphContext: GraphContextDto? = null,
)

@Serializable
data class SearchResponseDto(
    val query: String,
    val modeUsed: String = "keyword",
    val semanticAvailable: Boolean = false,
    val results: List<SearchResultItemDto> = emptyList(),
)

@Serializable
data class OAuthProtectedResourceMetadata(
    val resource: String,
    @SerialName("authorization_servers") val authorizationServers: List<String> = emptyList(),
    @SerialName("bearer_methods_supported") val bearerMethodsSupported: List<String> = emptyList(),
    @SerialName("resource_name") val resourceName: String? = null,
)

@Serializable
data class OAuthAuthorizationServerMetadata(
    val issuer: String,
    @SerialName("authorization_endpoint") val authorizationEndpoint: String,
    @SerialName("token_endpoint") val tokenEndpoint: String,
    @SerialName("registration_endpoint") val registrationEndpoint: String? = null,
    @SerialName("revocation_endpoint") val revocationEndpoint: String? = null,
    @SerialName("scopes_supported") val scopesSupported: List<String> = emptyList(),
    @SerialName("protected_resources") val protectedResources: List<String> = emptyList(),
)

@Serializable
data class OAuthDcrRequest(
    @SerialName("client_name") val clientName: String,
    @SerialName("redirect_uris") val redirectUris: List<String>,
    @SerialName("token_endpoint_auth_method") val tokenEndpointAuthMethod: String = "none",
    @SerialName("grant_types") val grantTypes: List<String> = listOf("authorization_code", "refresh_token"),
    @SerialName("response_types") val responseTypes: List<String> = listOf("code"),
)

@Serializable
data class OAuthDcrResponse(
    @SerialName("client_id") val clientId: String,
    @SerialName("client_name") val clientName: String? = null,
)

@Serializable
data class OAuthTokenResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("token_type") val tokenType: String = "Bearer",
    @SerialName("expires_in") val expiresIn: Long = 3600L,
    @SerialName("refresh_token") val refreshToken: String? = null,
    val scope: String = "",
    val resource: String? = null,
)
