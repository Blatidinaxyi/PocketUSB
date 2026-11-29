import io.pocketusb.app.JOURNAL_MAX_CHARS
import io.pocketusb.app.JournalEntry
import io.pocketusb.app.journalRetentionMillis
import io.pocketusb.app.retainJournal
import org.junit.Assert.assertEquals
import org.junit.Test

class JournalPolicyTest {
    @Test
    fun expiresOldRecordsAndKeepsRecentMultilineRecords() {
        val now = journalRetentionMillis + 100L
        val expired = JournalEntry(99L, "old")
        val boundary = JournalEntry(100L, "within retention")
        val recent = JournalEntry(now, "line one\nline two")
        assertEquals(listOf(boundary, recent), retainJournal(listOf(expired, boundary, recent), now))
    }

    @Test
    fun dropsOldestRecordsWhenTheLimitIsReached() {
        val now = journalRetentionMillis + 100L
        val earlier = JournalEntry(now - 1, "earlier")
        val latest = JournalEntry(now, "x".repeat(JOURNAL_MAX_CHARS - 1))
        assertEquals(listOf(latest), retainJournal(listOf(earlier, latest), now))
    }
}
