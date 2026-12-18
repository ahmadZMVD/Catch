package io.github.ahmadzmvd.catchapp.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [CapturedSongEntity::class],
    version = 2,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun capturedSongDao(): CapturedSongDao

    companion object {
        private const val DATABASE_NAME = "catch_song_library.db"

        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE captured_songs ADD COLUMN isDownloaded INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE captured_songs ADD COLUMN downloadedAtEpochMillis INTEGER")
                db.execSQL("ALTER TABLE captured_songs ADD COLUMN telegramDeliveryState TEXT NOT NULL DEFAULT 'IDLE'")
                db.execSQL("ALTER TABLE captured_songs ADD COLUMN telegramDeliveredAtEpochMillis INTEGER")
                db.execSQL("ALTER TABLE captured_songs ADD COLUMN telegramErrorReason TEXT")
            }
        }

        @Volatile
        private var instance: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    DATABASE_NAME
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { instance = it }
            }
        }

        fun createInMemory(context: Context): AppDatabase {
            return Room.inMemoryDatabaseBuilder(
                context.applicationContext,
                AppDatabase::class.java
            )
                .addMigrations(MIGRATION_1_2)
                .allowMainThreadQueries()
                .build()
        }

        fun setTestInstance(db: AppDatabase?) {
            synchronized(this) {
                instance = db
            }
        }
    }
}
