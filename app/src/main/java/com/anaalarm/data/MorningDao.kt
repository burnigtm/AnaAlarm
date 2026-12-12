package com.anaalarm.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "adventure_days")
data class AdventureDay(
    @PrimaryKey val date: String,
    val chapter: Int,
    val previousChoice: Int,
    val choice: Int? = null
)

@Entity(tableName = "wake_outcomes")
data class WakeOutcome(
    @PrimaryKey val started: Long,
    val alarmId: Long,
    val brief: Boolean,
    val snoozes: Int,
    val responseMs: Long?,
    val outcome: String,
    val helpful: Boolean? = null
)

object MorningStrategy {
    const val OFF = 0
    const val ASK = 1
    const val AUTO = 2

    // Require at least two explicit votes and unanimity among the latest three.
    // Missing feedback is ignored. A third, conflicting vote vetoes the change.
    fun recommendation(history: List<WakeOutcome>): Boolean? {
        val votes = history.mapNotNull { row -> row.helpful?.let { it == row.brief } }.take(3)
        return votes.firstOrNull()?.takeIf { votes.size >= 2 && votes.all { vote -> vote == it } }
    }
}

@Dao
abstract class MorningDao {
    @Query("SELECT * FROM adventure_days ORDER BY date DESC LIMIT 1")
    abstract fun observeDay(): Flow<AdventureDay?>

    @Query("SELECT * FROM adventure_days ORDER BY date DESC LIMIT 1")
    abstract suspend fun latest(): AdventureDay?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertDay(day: AdventureDay)

    @Transaction
    open suspend fun unlock(date: String): AdventureDay {
        val prior = latest()
        if (prior != null && (prior.date >= date || prior.choice == null)) return prior
        val day = AdventureDay(date, (prior?.chapter ?: -1) + 1, prior?.choice ?: 0)
        insertDay(day)
        return day
    }

    @Query("UPDATE adventure_days SET choice = :choice WHERE date = :date AND choice IS NULL AND :choice IN (0, 1)")
    abstract suspend fun choose(date: String, choice: Int): Int

    @Query("SELECT * FROM adventure_days WHERE date < :date AND choice IS NOT NULL ORDER BY date DESC LIMIT 1")
    abstract suspend fun scenery(date: String): AdventureDay?

    @Query("SELECT * FROM wake_outcomes ORDER BY started DESC LIMIT 1")
    abstract fun lastWake(): Flow<WakeOutcome?>

    @Query("SELECT * FROM wake_outcomes WHERE alarmId=:id AND helpful IS NOT NULL ORDER BY started DESC LIMIT 3")
    abstract suspend fun ratings(id: Long): List<WakeOutcome>

    @Query("SELECT * FROM alarms WHERE id=:id")
    protected abstract suspend fun alarm(id: Long): AlarmEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertWake(row: WakeOutcome)

    @Query("DELETE FROM wake_outcomes WHERE alarmId=:id")
    abstract suspend fun reset(id: Long)

    @Query("DELETE FROM wake_outcomes WHERE started < :cutoff")
    protected abstract suspend fun expire(cutoff: Long)

    @Transaction
    open suspend fun record(row: WakeOutcome) {
        val current = alarm(row.alarmId) ?: return
        if (current.learningMode == MorningStrategy.OFF) return
        insertWake(row)
        expire(row.started - 30L * 86_400_000L)
    }

    @Query("UPDATE wake_outcomes SET helpful=:helpful WHERE started=:started AND helpful IS NULL")
    protected abstract suspend fun rateOnce(started: Long, helpful: Boolean): Int

    @Query("UPDATE alarms SET briefGreeting=:brief WHERE id=:id AND learningMode != 0")
    abstract suspend fun setBrief(id: Long, brief: Boolean)

    @Transaction
    open suspend fun rate(row: WakeOutcome, helpful: Boolean) {
        val current = alarm(row.alarmId) ?: return
        if (current.learningMode == MorningStrategy.OFF || rateOnce(row.started, helpful) == 0) return
        if (current.learningMode == MorningStrategy.AUTO) {
            MorningStrategy.recommendation(ratings(current.id))?.let { setBrief(current.id, it) }
        }
    }
}
