package com.habitgame.domain.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncRulesTest {
    private val day30 = ProgressSummary(activeDays = 30, level = 6, xp = 100, lastActive = "2026-11-22")
    private val day67 = ProgressSummary(activeDays = 67, level = 11, xp = 300, lastActive = "2026-12-29")
    private val none = ProgressSummary(0, 1, 0, "")

    private fun decide(
        first: Boolean = false, ours: Boolean = false, savedAt: Long, lastSynced: Long, changed: Long = 0,
        phone: ProgressSummary, cloud: ProgressSummary
    ) = SyncRules.decide(first, ours, savedAt, lastSynced, changed, phone, cloud)

    @Test
    fun anOldPhoneComingBackCantWipeTheNewOne() {
        // The S24 (67 days) gets the A82's fresh save of its 30-day copy: asks instead of replacing
        assertEquals(SyncAction.ASK, decide(savedAt = 2_000, lastSynced = 1_000, phone = day67, cloud = day30))
        // The A82 changed something after the account got the S24's 67 days: asks instead of uploading over them
        assertEquals(SyncAction.ASK, decide(savedAt = 1_000, lastSynced = 500, changed = 2_000, phone = day30, cloud = day67))
    }

    @Test
    fun anotherPhonesNewerProgressComesIn() {
        assertEquals(SyncAction.APPLY, decide(savedAt = 2_000, lastSynced = 1_000, phone = day30, cloud = day67))
        // Same days, a few more ticks on the other phone
        assertEquals(SyncAction.APPLY, decide(savedAt = 2_000, lastSynced = 1_000, phone = day67, cloud = day67.copy(xp = 350)))
    }

    @Test
    fun changesHereGoUp() {
        assertEquals(SyncAction.UPLOAD, decide(savedAt = 1_000, lastSynced = 1_000, changed = 1_500, phone = day67, cloud = day30))
        assertEquals(SyncAction.UPLOAD, decide(savedAt = 1_000, lastSynced = 900, changed = 1_500, phone = day67, cloud = day67))
        assertEquals(SyncAction.NOTHING, decide(savedAt = 1_000, lastSynced = 1_000, phone = day67, cloud = day67))
    }

    @Test
    fun aSaveThatNeverArrivedIsSentAgain() {
        assertEquals(SyncAction.UPLOAD, decide(ours = true, savedAt = 900, lastSynced = 1_000, phone = day67, cloud = day67))
        // The account holds the copy this phone last matched, yet this phone has far more: the account missed its saves
        assertEquals(SyncAction.UPLOAD, decide(savedAt = 1_000, lastSynced = 1_000, phone = day67, cloud = day30))
    }

    @Test
    fun changesMadeBeforeTheAccountAnsweredDontBeatANewerSave() {
        // Recorded as "just after the last match" (1_001), so another phone's later save still wins
        assertEquals(SyncAction.APPLY, decide(savedAt = 5_000, lastSynced = 1_000, changed = 1_001, phone = day30, cloud = day67))
    }

    @Test
    fun signingIn() {
        assertEquals(SyncAction.APPLY, decide(first = true, savedAt = 1_000, lastSynced = 0, phone = none, cloud = day30))
        assertEquals(SyncAction.APPLY, decide(first = true, savedAt = 1_000, lastSynced = 0, phone = day30, cloud = day67))
        // This phone has more than the account: asks
        assertEquals(SyncAction.ASK, decide(first = true, savedAt = 1_000, lastSynced = 0, phone = day67, cloud = day30))
    }

    @Test
    fun behindMeansFewerDaysOrALowerLevel() {
        assertTrue(day30.isBehind(day67))
        assertFalse(day67.isBehind(day30))
        assertFalse(day67.isBehind(day67.copy(xp = 999)))
        assertTrue(day67.copy(level = 10).isBehind(day67))
        assertTrue(none.isEmpty)
    }
}
