// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.dictionary.history

import android.content.Context
import androidx.core.content.edit

/**
 * How many times each word in no dictionary was typed (and not corrected right after), to add it to the personal
 * dictionary once typed as often as "Learning threshold" says: the user history only has a frequency that decays with
 * time, which can't tell that. Kept in device protected storage, as typing works before the first unlock too.
 */
object LearnedWordCounts {
    private const val FILE = "learned_word_counts"
    /** beyond this many words counted, those typed once are forgotten (mostly typos) */
    private const val MAX_WORDS = 1000

    /** counts one more use of [word], and returns how many there are now */
    @Synchronized
    fun increment(context: Context, word: String): Int {
        val prefs = prefs(context)
        val count = prefs.getInt(word, 0) + 1
        prefs.edit {
            if (prefs.all.size >= MAX_WORDS)
                prefs.all.filterValues { it == 1 }.keys.forEach { remove(it) }
            putInt(word, count)
        }
        return count
    }

    @Synchronized
    fun remove(context: Context, word: String) = prefs(context).edit { remove(word) }

    private fun prefs(context: Context) =
        context.createDeviceProtectedStorageContext().getSharedPreferences(FILE, Context.MODE_PRIVATE)
}
