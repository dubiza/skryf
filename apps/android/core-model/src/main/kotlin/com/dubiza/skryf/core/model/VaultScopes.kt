package com.dubiza.skryf.core.model

import java.net.URLDecoder
import java.nio.charset.StandardCharsets

object VaultScopes {
    const val READ = "vault:read"
    const val APPEND = "vault:append"
    const val WRITE = "vault:write"
    const val ADMIN = "vault:admin"
    const val OFFLINE_ACCESS = "offline_access"

    val ALL = listOf(READ, APPEND, WRITE, ADMIN, OFFLINE_ACCESS)
    val MOBILE_DEFAULT = listOf(READ, APPEND, WRITE, OFFLINE_ACCESS)
}

fun hasScope(grantedScopes: Collection<String>, required: String): Boolean {
    if (VaultScopes.ADMIN in grantedScopes) return true
    return when (required) {
        VaultScopes.ADMIN -> false
        VaultScopes.WRITE -> VaultScopes.WRITE in grantedScopes
        VaultScopes.APPEND -> VaultScopes.APPEND in grantedScopes || VaultScopes.WRITE in grantedScopes
        VaultScopes.READ -> VaultScopes.READ in grantedScopes ||
            VaultScopes.APPEND in grantedScopes ||
            VaultScopes.WRITE in grantedScopes
        VaultScopes.OFFLINE_ACCESS -> VaultScopes.OFFLINE_ACCESS in grantedScopes
        else -> false
    }
}

/**
 * Folder-boundary-safe prefix check mirroring @skryf/core `isPathAllowed`.
 */
fun isPathAllowed(path: String, allowedPrefix: String?): Boolean {
    if (allowedPrefix.isNullOrBlank()) return true
    val cleanPrefix = allowedPrefix.trim().trim('/')
    if (cleanPrefix.isEmpty()) return true
    val cleanPath = path.trimStart('/')
    return cleanPath == cleanPrefix || cleanPath.startsWith("$cleanPrefix/")
}

class VaultPathException(message: String) : IllegalArgumentException(message)

/**
 * Validates and normalizes a vault-relative path matching Worker `VaultService.normalizeVaultPath`.
 */
fun normalizeVaultPath(rawPath: String, decodeUrl: Boolean = false): String {
    val decoded = if (decodeUrl) {
        try {
            URLDecoder.decode(rawPath, StandardCharsets.UTF_8.name())
        } catch (e: IllegalArgumentException) {
            throw VaultPathException("Invalid URL encoding in vault path")
        }
    } else {
        rawPath
    }

    val trimmed = decoded.trim()
    if (trimmed.isEmpty()) throw VaultPathException("Vault path cannot be empty")
    if ('\u0000' in trimmed) throw VaultPathException("Vault path cannot contain null bytes")
    if (trimmed.startsWith('/') || '\\' in trimmed) {
        throw VaultPathException("Vault path must be relative using forward slashes")
    }

    val segments = trimmed.split('/')
    val clean = ArrayList<String>(segments.size)
    for (seg in segments) {
        if (seg.isEmpty() || seg == ".") {
            throw VaultPathException("Vault path cannot contain empty or '.' segments")
        }
        if (seg == "..") {
            throw VaultPathException("Vault path cannot contain '..' segments")
        }
        clean.add(seg)
    }

    val normalized = clean.joinToString("/")
    if (normalized == ".versions" || normalized.startsWith(".versions/")) {
        throw VaultPathException("Path prefix '.versions/' is reserved")
    }
    return normalized
}

fun isMarkdownPath(path: String): Boolean {
    val lower = path.lowercase()
    return lower.endsWith(".md") || lower.endsWith(".markdown")
}

fun inferMimeType(path: String, provided: String? = null): String {
    if (!provided.isNullOrBlank()) {
        val clean = provided.trim()
        if (clean != "application/octet-stream") return clean
    }
    val dot = path.lastIndexOf('.')
    val ext = if (dot != -1) path.substring(dot + 1).lowercase() else ""
    return when (ext) {
        "md", "markdown" -> "text/markdown; charset=utf-8"
        "txt" -> "text/plain; charset=utf-8"
        "json" -> "application/json; charset=utf-8"
        "yaml", "yml" -> "application/yaml; charset=utf-8"
        "csv" -> "text/csv; charset=utf-8"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "svg" -> "image/svg+xml"
        "pdf" -> "application/pdf"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "ogg" -> "audio/ogg"
        "wav" -> "audio/wav"
        "webm" -> "audio/webm"
        else -> provided?.trim()?.takeIf { it.isNotEmpty() } ?: "application/octet-stream"
    }
}
