package com.dubiza.skryf.feature.editor

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dubiza.skryf.core.model.NoteSummary

sealed interface ActiveAutocomplete {
    data class WikiLink(val triggerStart: Int, val query: String) : ActiveAutocomplete
    data class Tag(val triggerStart: Int, val query: String) : ActiveAutocomplete
}

fun detectActiveAutocomplete(text: String, cursor: Int): ActiveAutocomplete? {
    val safeCursor = cursor.coerceIn(0, text.length)
    val prefix = text.substring(0, safeCursor)

    val wikiOpen = prefix.lastIndexOf("[[")
    if (wikiOpen != -1) {
        val afterOpen = prefix.substring(wikiOpen + 2)
        if ("]]" !in afterOpen && '\n' !in afterOpen) {
            return ActiveAutocomplete.WikiLink(triggerStart = wikiOpen, query = afterOpen)
        }
    }

    val lastWhitespace = prefix.indexOfLast { it.isWhitespace() }
    val tokenStart = lastWhitespace + 1
    if (tokenStart < safeCursor && prefix[tokenStart] == '#') {
        val tagQuery = prefix.substring(tokenStart + 1)
        if (tagQuery.none { it.isWhitespace() || it == '#' }) {
            return ActiveAutocomplete.Tag(triggerStart = tokenStart, query = tagQuery)
        }
    }
    return null
}

@Composable
fun AutocompleteBar(
    autocomplete: ActiveAutocomplete?,
    notes: List<NoteSummary>,
    tags: List<Pair<String, Int>>,
    onInsertWikiLink: (ActiveAutocomplete.WikiLink, NoteSummary) -> Unit,
    onInsertTag: (ActiveAutocomplete.Tag, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (autocomplete == null) return

    when (autocomplete) {
        is ActiveAutocomplete.WikiLink -> {
            val q = autocomplete.query.trim().lowercase()
            val matches = notes.filter {
                q.isEmpty() ||
                    it.title.lowercase().contains(q) ||
                    it.basename.lowercase().contains(q) ||
                    it.path.lowercase().contains(q) ||
                    it.aliases.any { alias -> alias.lowercase().contains(q) }
            }.take(8)
            if (matches.isEmpty()) return

            Surface(
                modifier = modifier.fillMaxWidth(),
                tonalElevation = 4.dp,
            ) {
                Row(
                    modifier = Modifier
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    matches.forEach { note ->
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier.clickable { onInsertWikiLink(autocomplete, note) },
                        ) {
                            Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                                Text(
                                    text = note.basename,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                                if (note.folder.isNotEmpty()) {
                                    Text(
                                        text = note.folder,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        is ActiveAutocomplete.Tag -> {
            val q = autocomplete.query.trim().lowercase()
            val matches = tags.map { it.first }.filter { q.isEmpty() || it.contains(q) }.take(10)
            if (matches.isEmpty()) return

            Surface(
                modifier = modifier.fillMaxWidth(),
                tonalElevation = 4.dp,
            ) {
                Row(
                    modifier = Modifier
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    matches.forEach { tag ->
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            modifier = Modifier.clickable { onInsertTag(autocomplete, tag) },
                        ) {
                            Text(
                                text = "#$tag",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
