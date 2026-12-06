package com.anaalarm.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HabitRetentionTest {

    @Test
    fun `opening the database drops habit marks older than the streak window`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val today = LocalDate.of(2026, 12, 6)
        val name = "habit-retention-test.db"
        context.deleteDatabase(name)
        Room.databaseBuilder(context, AnaDatabase::class.java, name).build().apply {
            habitEventDao().upsert(HabitEventEntity(name = "water", date = today.minusDays(61).toString(), done = true))
            habitEventDao().upsert(HabitEventEntity(name = "water", date = today.minusDays(60).toString(), done = true))
            close()
        }

        val reopened = Room.databaseBuilder(context, AnaDatabase::class.java, name)
            .addCallback(AnaDatabase.habitEventRetentionCallback { today })
            .build()
        val remaining = reopened.habitEventDao().getSince("2000-01-01").map { it.date }
        reopened.close()

        assertEquals(listOf(today.minusDays(60).toString()), remaining)
    }
}
