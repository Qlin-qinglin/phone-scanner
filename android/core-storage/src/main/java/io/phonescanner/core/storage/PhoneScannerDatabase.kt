package io.phonescanner.core.storage

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Local-only SQLite/Room database. Never uses destructive migration so scan history
 * and persisted BLE Outbox events are preserved across app upgrades.
 */
@Database(
    entities = [ScanEventEntity::class, BleFaultIncidentEntity::class, BleFaultStateEntity::class],
    version = 4,
    exportSchema = false
)
abstract class PhoneScannerDatabase : RoomDatabase() {
    abstract fun scanEventDao(): ScanEventDao
    abstract fun bleFaultDao(): BleFaultDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE scan_events ADD COLUMN append_enter INTEGER")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS ble_fault_incidents (
                        incident_id TEXT NOT NULL PRIMARY KEY,
                        device_id TEXT NOT NULL,
                        session_id TEXT NOT NULL,
                        fault_code TEXT NOT NULL,
                        fault_source TEXT NOT NULL,
                        occurred_at INTEGER NOT NULL,
                        platform_status TEXT,
                        hci_status INTEGER,
                        diagnostic_details TEXT NOT NULL,
                        confirmation_level TEXT NOT NULL,
                        synced_to_peer INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS ble_fault_state (
                        id INTEGER NOT NULL PRIMARY KEY,
                        degraded_queue_only INTEGER NOT NULL DEFAULT 0,
                        active_fault_id TEXT,
                        updated_at INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE scan_events ADD COLUMN target_peer_address TEXT")
                db.execSQL("ALTER TABLE ble_fault_incidents ADD COLUMN peer_address TEXT")
                db.execSQL("ALTER TABLE ble_fault_state ADD COLUMN target_peer_address TEXT")
            }
        }

        @Volatile
        private var INSTANCE: PhoneScannerDatabase? = null

        fun getInstance(context: Context): PhoneScannerDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    PhoneScannerDatabase::class.java,
                    "phone_scanner_history.db"
                ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4).build().also { INSTANCE = it }
            }
        }
    }
}
