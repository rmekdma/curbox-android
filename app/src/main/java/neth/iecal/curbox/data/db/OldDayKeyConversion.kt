package neth.iecal.curbox.data.db

import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import neth.iecal.curbox.services.FeatureFailures
import neth.iecal.curbox.utils.TimeTools

/**
 * Moves usage rows that older versions stored under a date in the device language, such as
 * "26 December 2026", to [TimeTools.dayKey]. It runs each time the database opens and finds nothing
 * to do after the first time. A date in another language than the current one stays as it is.
 *
 * This is not a Room migration because the tables keep their shape, and a version change makes Room
 * delete every table when an older app is installed again.
 */
internal object OldDayKeyConversion : RoomDatabase.Callback() {
    private val tables = listOf("app_usage_stats", "website_stats", "reel_stats", "reel_usage_stats")

    override fun onOpen(db: SupportSQLiteDatabase) {
        // The accessibility service reads this database, so a failure here must not keep it closed.
        try {
            convert(db)
        } catch (error: Exception) {
            FeatureFailures.report(error)
        }
    }

    private fun convert(db: SupportSQLiteDatabase) {
        val oldFormat = DateTimeFormatter.ofPattern("dd MMMM yyyy", Locale.getDefault())
        for (table in tables) {
            for (oldKey in oldKeys(db, table)) {
                val date = runCatching { LocalDate.parse(oldKey, oldFormat) }.getOrNull() ?: continue
                db.execSQL(
                    "UPDATE OR IGNORE $table SET date = ? WHERE date = ?",
                    arrayOf(TimeTools.dayKey(date), oldKey)
                )
            }
        }
    }

    private fun oldKeys(db: SupportSQLiteDatabase, table: String): List<String> =
        db.query("SELECT DISTINCT date FROM $table WHERE date NOT GLOB '????-??-??'").use { rows ->
            buildList { while (rows.moveToNext()) add(rows.getString(0)) }
        }
}
