package io.pocketusb.app

import android.content.SharedPreferences
import org.json.JSONArray
import java.util.concurrent.TimeUnit

internal data class JournalEntry(val time: Long, val text: String)

internal val journalRetentionMillis = TimeUnit.DAYS.toMillis(7)
internal const val JOURNAL_MAX_CHARS = 64_000

internal fun retainJournal(entries: List<JournalEntry>, now: Long): List<JournalEntry> {
    val cutoff = now - journalRetentionMillis
    val recent = entries.filter { it.time >= cutoff }
    var remaining = JOURNAL_MAX_CHARS
    val newestFirst = recent.asReversed().takeWhile { entry ->
        remaining -= entry.text.length + 1
        remaining >= 0
    }
    return newestFirst.asReversed()
}

internal class OperationJournal(private val preferences: SharedPreferences) {
    @Synchronized
    fun append(text: String) {
        val now = System.currentTimeMillis()
        val entry = JournalEntry(now, text.takeLast(JOURNAL_MAX_CHARS - 1))
        store(retainJournal(load(now) + entry, now))
    }

    @Synchronized
    fun text(): String = current().joinToString("\n") { it.text }

    @Synchronized
    fun prune() {
        current()
    }

    private fun current(): List<JournalEntry> {
        val now = System.currentTimeMillis()
        val entries = load(now)
        val retained = retainJournal(entries, now)
        if (entries != retained || preferences.contains(LEGACY_KEY)) store(retained)
        return retained
    }

    private fun load(now: Long): List<JournalEntry> {
        val encoded = preferences.getString(ENTRIES_KEY, null)
        if (encoded == null) {
            val legacy = preferences.getString(LEGACY_KEY, null).orEmpty()
            if (legacy.isBlank()) return emptyList()
            return listOf(JournalEntry(now, legacy.takeLast(JOURNAL_MAX_CHARS - 1)))
        }
        val array = runCatching { JSONArray(encoded) }.getOrNull() ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONArray(index) ?: continue
                val time = item.optLong(0, -1)
                val text = item.optString(1)
                if (time >= 0 && text.isNotBlank()) add(JournalEntry(time, text))
            }
        }
    }

    private fun store(entries: List<JournalEntry>) {
        val editor = preferences.edit().remove(LEGACY_KEY)
        if (entries.isEmpty()) {
            editor.remove(ENTRIES_KEY).apply()
            return
        }
        val array = JSONArray()
        entries.forEach { array.put(JSONArray().put(it.time).put(it.text)) }
        editor.putString(ENTRIES_KEY, array.toString()).apply()
    }

    private companion object {
        const val ENTRIES_KEY = "datedEntries"
        const val LEGACY_KEY = "entries"
    }
}
