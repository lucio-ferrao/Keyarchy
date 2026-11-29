// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.settings.screens

import android.content.Context
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import helium314.keyboard.latin.CorrectionMemory
import helium314.keyboard.latin.R
import helium314.keyboard.latin.common.LocaleUtils.localizedDisplayName
import helium314.keyboard.latin.dictionary.history.UserHistoryDictUtils
import helium314.keyboard.latin.utils.SubtypeSettings
import helium314.keyboard.latin.utils.getSecondaryLocales
import helium314.keyboard.latin.utils.locale
import helium314.keyboard.settings.SearchScreen
import helium314.keyboard.settings.dialogs.ConfirmationDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

/** A line of the list: a title (the corrections, a language), a choice remembered, or a word learned in a language. */
private sealed interface LearnedLine {
    class Title(val name: String) : LearnedLine
    class Choice(val typed: String, val chosen: String) : LearnedLine
    class Word(val word: String, val locale: Locale) : LearnedLine
}

/**
 * The corrections remembered ([CorrectionMemory]: what was typed and what was chosen for it, the newest first), and
 * the words learned from typing (the user history) in the languages of the keyboard, by language and the most used
 * first; to delete single ones or all of them.
 */
@Composable
fun LearnedWordsScreen(
    onClickBack: () -> Unit,
) {
    val ctx = LocalContext.current
    var words by remember { mutableStateOf<Map<Locale, List<String>>>(emptyMap()) }
    var choices by remember { mutableStateOf<List<CorrectionMemory.Choice>>(emptyList()) }
    var showClearDialog by remember { mutableStateOf(false) }
    val correctionsTitle = stringResource(R.string.learned_words_corrections)
    LaunchedEffect(Unit) {
        CorrectionMemory.init(ctx)
        choices = withContext(Dispatchers.IO) { CorrectionMemory.all() }
        words = withContext(Dispatchers.IO) { learnedWords(ctx) }
    }
    SearchScreen(
        onClickBack = onClickBack,
        title = { Text(stringResource(R.string.learned_words)) },
        menu = listOf(stringResource(R.string.learned_words_clear) to { showClearDialog = true }),
        filteredItems = { term ->
            val shownChoices = choices.filter { it.typed.contains(term, true) || it.word.contains(term, true) }
            (if (shownChoices.isEmpty()) emptyList()
                else listOf(LearnedLine.Title(correctionsTitle)) + shownChoices.map { LearnedLine.Choice(it.typed, it.word) }) +
            words.flatMap { (locale, list) ->
                val shown = list.filter { it.contains(term, true) }
                if (shown.isEmpty()) emptyList()
                else listOf(LearnedLine.Title(locale.localizedDisplayName(ctx.resources))) + shown.map { LearnedLine.Word(it, locale) }
            }
        },
        itemContent = { line ->
            when (line) {
                is LearnedLine.Title -> Text(
                    line.name, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 16.dp, bottom = 4.dp)
                )
                is LearnedLine.Word -> Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(line.word, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    IconButton({
                        UserHistoryDictUtils.getUserHistoryDictionary(ctx, line.locale).removeUnigramEntryDynamically(line.word)
                        words = words + (line.locale to words[line.locale].orEmpty().minus(line.word))
                    }) { Icon(painterResource(R.drawable.ic_bin), stringResource(R.string.delete)) }
                }
                is LearnedLine.Choice -> Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (line.chosen.equals(line.typed, true)) line.chosen else "${line.typed} → ${line.chosen}",
                        style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    IconButton({
                        CorrectionMemory.forget(line.typed)
                        choices = choices.filterNot { it.typed == line.typed }
                    }) { Icon(painterResource(R.drawable.ic_bin), stringResource(R.string.delete)) }
                }
            }
        },
    )
    if (showClearDialog)
        ConfirmationDialog(
            onDismissRequest = { showClearDialog = false },
            onConfirmed = {
                words.keys.forEach { UserHistoryDictUtils.getUserHistoryDictionary(ctx, it).clear() }
                words = emptyMap()
                CorrectionMemory.clear()
                choices = emptyList()
            },
            content = { Text(stringResource(R.string.learned_words_clear_confirm)) },
        )
}

/** the words of the user history of each language of the keyboard, the most used first */
private suspend fun learnedWords(context: Context): Map<Locale, List<String>> {
    val locales = SubtypeSettings.getEnabledSubtypes(true)
        .flatMap { listOf(it.locale()) + getSecondaryLocales(it.extraValue) }.distinct()
    return locales.associateWith { locale ->
        val dictionary = UserHistoryDictUtils.getUserHistoryDictionary(context, locale)
        // a dictionary not opened yet by the keyboard loads in the background
        var properties = dictionary.wordProperties
        repeat(5) {
            if (properties.isNotEmpty()) return@repeat
            delay(200)
            properties = dictionary.wordProperties
        }
        properties.sortedByDescending { it.mProbabilityInfo.mProbability }.map { it.mWord }.distinct()
    }.filterValues { it.isNotEmpty() }
}
