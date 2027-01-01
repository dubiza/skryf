package com.dubiza.skryf.core.model

import kotlinx.serialization.Serializable

@Serializable
data class ParsedHeading(
    val level: Int,
    val text: String,
    val line: Int,
    val offset: Int,
)

@Serializable
data class ParsedWikiLink(
    val raw: String,
    val targetRaw: String,
    val heading: String? = null,
    val alias: String? = null,
    val isEmbed: Boolean = false,
    val lineNumber: Int,
    val snippet: String,
)

@Serializable
data class ParsedTask(
    val text: String,
    val completed: Boolean,
    val lineNumber: Int,
)

data class ParsedMarkdownNote(
    val path: String,
    val basename: String,
    val title: String,
    val frontmatter: Map<String, Any?>,
    val body: String,
    val bodyOffset: Int,
    val headings: List<ParsedHeading>,
    val links: List<ParsedWikiLink>,
    val tags: List<String>,
    val aliases: List<String>,
    val tasks: List<ParsedTask>,
    val wordCount: Int,
)

data class NoteChunk(
    val index: Int,
    val heading: String,
    val startLine: Int,
    val endLine: Int,
    val text: String,
    val embeddingText: String,
)

data class MergeResult(
    val merged: String,
    val clean: Boolean,
    val conflictCount: Int,
)

data class RewriteResult(
    val content: String,
    val rewrittenCount: Int,
)

data class FrontmatterSplitResult(
    val frontmatter: Map<String, Any?>,
    val body: String,
    val bodyOffset: Int,
    val rawYaml: String?,
)
