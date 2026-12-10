package com.familyvault.app.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.io.File

@Database(
    entities = [
        FamilyMemberEntity::class,
        MemberAliasEntity::class,
        DocumentEntity::class,
        DocumentAttachmentEntity::class,
        DocumentHistoryEntity::class,
        AuditLogEntity::class,
        ImportSourceEntity::class
    ],
    version = 3,
    exportSchema = false
)
abstract class VaultDatabase : RoomDatabase() {

    abstract fun vaultDao(): VaultDao

    companion object {
        const val DB_NAME = "family_vault_v2_encrypted.db"

        fun databaseFile(context: Context): File = context.applicationContext.getDatabasePath(DB_NAME)

        /** v1 -> v2: adds the hash-chained activity log. Existing data is untouched. */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `audit_log` (" +
                        "`log_id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`timestamp` INTEGER NOT NULL, " +
                        "`actor` TEXT NOT NULL, " +
                        "`action` TEXT NOT NULL, " +
                        "`entity_type` TEXT NOT NULL, " +
                        "`entity_id` INTEGER, " +
                        "`details` TEXT NOT NULL, " +
                        "`prev_hash` TEXT NOT NULL, " +
                        "`entry_hash` TEXT NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_audit_log_timestamp` ON `audit_log` (`timestamp`)")
                createFtsIfMissing(db)
            }
        }

        /** v2 -> v3: remembers which original files were imported (folder import de-duplication). */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `import_sources` (" +
                        "`source_id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`source_sha256` TEXT NOT NULL, " +
                        "`doc_id` INTEGER NOT NULL, " +
                        "`relative_path` TEXT NOT NULL, " +
                        "`imported_at` INTEGER NOT NULL, " +
                        "FOREIGN KEY(`doc_id`) REFERENCES `documents`(`doc_id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_import_sources_doc_id` ON `import_sources` (`doc_id`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_import_sources_source_sha256` ON `import_sources` (`source_sha256`)")
            }
        }

        /**
         * Opens the encrypted database. Failures are thrown to the caller; the database is never
         * deleted automatically (the previous build silently wiped the vault on any open error).
         */
        fun open(context: Context, passphraseBytes: ByteArray): VaultDatabase {
            System.loadLibrary("sqlcipher")
            val appContext = context.applicationContext
            val factory = SupportOpenHelperFactory(passphraseBytes.copyOf())
            return Room.databaseBuilder(appContext, VaultDatabase::class.java, DB_NAME)
                .openHelperFactory(factory)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .addCallback(FtsBootstrapCallback())
                .build()
                .also { db -> db.openHelper.writableDatabase }
        }

        /** Deletes every trace of the vault. Only called after explicit, typed user confirmation. */
        fun deleteVaultFiles(context: Context) {
            val appContext = context.applicationContext
            appContext.deleteDatabase(DB_NAME)
            File(appContext.filesDir, VAULT_SCAN_DIR).deleteRecursively()
            com.familyvault.app.importer.ImportStagingStore.wipe(appContext)
        }

        const val VAULT_SCAN_DIR = "vault_encrypted_scans"

        internal fun createFtsIfMissing(db: SupportSQLiteDatabase) {
            try {
                db.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS documents_fts USING fts5(name_on_document, document_number, issuing_authority, extra_attributes_json, raw_extracted_text, content='documents', content_rowid='doc_id', tokenize='trigram');"
                )
            } catch (_: Throwable) {
                db.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS documents_fts USING fts5(name_on_document, document_number, issuing_authority, extra_attributes_json, raw_extracted_text, content='documents', content_rowid='doc_id');"
                )
            }
            db.execSQL(
                "CREATE TRIGGER IF NOT EXISTS documents_ai AFTER INSERT ON documents BEGIN INSERT INTO documents_fts(rowid, name_on_document, document_number, issuing_authority, extra_attributes_json, raw_extracted_text) VALUES (new.doc_id, new.name_on_document, new.document_number, new.issuing_authority, new.extra_attributes_json, new.raw_extracted_text); END;"
            )
            db.execSQL(
                "CREATE TRIGGER IF NOT EXISTS documents_ad AFTER DELETE ON documents BEGIN INSERT INTO documents_fts(documents_fts, rowid, name_on_document, document_number, issuing_authority, extra_attributes_json, raw_extracted_text) VALUES ('delete', old.doc_id, old.name_on_document, old.document_number, old.issuing_authority, old.extra_attributes_json, old.raw_extracted_text); END;"
            )
            db.execSQL(
                "CREATE TRIGGER IF NOT EXISTS documents_au AFTER UPDATE ON documents BEGIN INSERT INTO documents_fts(documents_fts, rowid, name_on_document, document_number, issuing_authority, extra_attributes_json, raw_extracted_text) VALUES ('delete', old.doc_id, old.name_on_document, old.document_number, old.issuing_authority, old.extra_attributes_json, old.raw_extracted_text); INSERT INTO documents_fts(rowid, name_on_document, document_number, issuing_authority, extra_attributes_json, raw_extracted_text) VALUES (new.doc_id, new.name_on_document, new.document_number, new.issuing_authority, new.extra_attributes_json, new.raw_extracted_text); END;"
            )
        }
    }

    private class FtsBootstrapCallback : Callback() {
        override fun onCreate(db: SupportSQLiteDatabase) {
            super.onCreate(db)
            createFtsIfMissing(db)
        }
    }
}
