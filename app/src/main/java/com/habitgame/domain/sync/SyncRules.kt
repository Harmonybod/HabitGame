package com.habitgame.domain.sync

import com.habitgame.core.database.entity.UserEntity
import com.habitgame.domain.transfer.TransferPayload

/** How much progress a copy holds: enough to tell an old copy from a newer one. */
data class ProgressSummary(val activeDays: Int, val level: Int, val xp: Long, val lastActive: String) {
    /** Clearly behind [other]: fewer days with anything done, or a lower level. */
    fun isBehind(other: ProgressSummary): Boolean = activeDays < other.activeDays || level < other.level

    val isEmpty: Boolean get() = activeDays == 0 && level <= 1 && xp == 0L

    companion object {
        /** [activeDates]: ISO dates on which anything was earned or done. */
        fun of(user: UserEntity, activeDates: Collection<String>) =
            ProgressSummary(activeDates.toSet().size, user.level, user.currentXp, user.lastActiveDate)

        fun of(payload: TransferPayload) = of(
            payload.user,
            payload.xpLog.map { it.date } + payload.habitCompletions.map { it.date } + payload.streakDays.map { it.date }
        )
    }
}

enum class SyncAction {
    NOTHING,   // already in step
    UPLOAD,    // this phone's copy goes to the account
    APPLY,     // the account's copy replaces this phone's (backed up first)
    ASK        // one of them would lose progress: the user picks
}

object SyncRules {
    /**
     * What to do when the account's copy (saved at [savedAt], by this phone if [cloudFromThisPhone]) arrives.
     * [lastSyncedAt] is the account copy this phone last matched, [localChangedAt] when this phone last changed
     * something not in the account yet (0 = nothing). A copy is never swapped for one with less progress
     * without asking, whichever way round: an old phone coming back must not wipe a newer one.
     */
    fun decide(
        firstSync: Boolean,
        cloudFromThisPhone: Boolean,
        savedAt: Long,
        lastSyncedAt: Long,
        localChangedAt: Long,
        phone: ProgressSummary,
        cloud: ProgressSummary
    ): SyncAction = when {
        // Signing in: the account's progress comes to this phone, unless this phone has more
        firstSync -> if (!phone.isEmpty && cloud.isBehind(phone)) SyncAction.ASK else SyncAction.APPLY
        // The account still holds the copy this phone last matched. If this phone holds clearly more
        // anyway, the account missed some of its saves: send it.
        savedAt == lastSyncedAt -> when {
            localChangedAt == 0L -> if (cloud.isBehind(phone)) SyncAction.UPLOAD else SyncAction.NOTHING
            phone.isBehind(cloud) -> SyncAction.ASK
            else -> SyncAction.UPLOAD
        }
        // This phone's latest save never reached the account: send it again
        cloudFromThisPhone && savedAt < lastSyncedAt -> SyncAction.UPLOAD
        // Changed here after the account's copy was saved
        localChangedAt > savedAt -> if (phone.isBehind(cloud)) SyncAction.ASK else SyncAction.UPLOAD
        // Another phone's newer copy, but with less progress than this one
        cloud.isBehind(phone) -> SyncAction.ASK
        else -> SyncAction.APPLY
    }
}
