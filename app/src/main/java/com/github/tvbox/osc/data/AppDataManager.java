package com.github.tvbox.osc.data;

import android.annotation.SuppressLint;
import android.database.Cursor;
import android.database.sqlite.SQLiteException;

import androidx.annotation.NonNull;
import androidx.room.Room;
import androidx.room.RoomDatabase;
import androidx.room.migration.Migration;
import androidx.sqlite.db.SupportSQLiteDatabase;

import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.util.FileUtils;

import java.io.File;
import java.io.IOException;


/**
 * 类描述:
 *
 * @author pj567
 * @since 2020/5/15
 */
public class AppDataManager {
    private static final int DB_FILE_VERSION = 3;
    private static final String DB_NAME = "tvbox";
    private static volatile AppDataManager manager;
    private static volatile AppDataBase dbInstance;

    private AppDataManager() {
    }

    public static void init() {
        if (manager == null) {
            synchronized (AppDataManager.class) {
                if (manager == null) {
                    manager = new AppDataManager();
                }
            }
        }
    }

    static final Migration MIGRATION_1_2 = new Migration(1, 2) {
        @Override
        public void migrate(SupportSQLiteDatabase database) {
            try {
                database.execSQL("ALTER TABLE sourceState ADD COLUMN tidSort TEXT");
            } catch (SQLiteException e) {
                e.printStackTrace();
            }
        }
    };

    static final Migration MIGRATION_2_3 = new Migration(2, 3) {
        @SuppressLint("Range")
        @Override
        public void migrate(SupportSQLiteDatabase database) {
            database.execSQL("CREATE TABLE IF NOT EXISTS `vodRecordTmp` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `vodId` TEXT, `updateTime` INTEGER NOT NULL, `sourceKey` TEXT, `data` BLOB, `dataJson` TEXT, `testMigration` INTEGER NOT NULL)");

            // Read every thing from the former Expense table
            Cursor cursor = database.query("SELECT * FROM vodRecord");

            int id;
            int vodId;
            long updateTime;
            String sourceKey;
            String dataJson;

            while (cursor.moveToNext()) {
                id = cursor.getInt(cursor.getColumnIndex("id"));
                vodId = cursor.getInt(cursor.getColumnIndex("vodId"));
                updateTime = cursor.getLong(cursor.getColumnIndex("updateTime"));
                sourceKey = cursor.getString(cursor.getColumnIndex("sourceKey"));
                dataJson = cursor.getString(cursor.getColumnIndex("dataJson"));
                database.execSQL("INSERT INTO vodRecordTmp (id, vodId, updateTime, sourceKey, dataJson, testMigration) VALUES" +
                        " ('" + id + "', '" + vodId + "', '" + updateTime + "', '" + sourceKey + "', '" + dataJson + "',0  )");
            }


            // Delete the former table
            database.execSQL("DROP TABLE vodRecord");
            // Rename the current table to the former table name so that all other code continues to work
            database.execSQL("ALTER TABLE vodRecordTmp RENAME TO vodRecord");
        }
    };

    static final Migration MIGRATION_3_4 = new Migration(3, 4) {
        @Override
        public void migrate(SupportSQLiteDatabase database) {
            try {
                database.execSQL("ALTER TABLE vodRecord ADD COLUMN dataJson TEXT");
            } catch (SQLiteException e) {
                e.printStackTrace();
            }
        }
    };

    static final Migration MIGRATION_4_5 = new Migration(4, 5) {
        @Override
        public void migrate(SupportSQLiteDatabase database) {
            try {
                database.execSQL("ALTER TABLE localSource ADD COLUMN type INTEGER NOT NULL DEFAULT 0");
            } catch (SQLiteException e) {
                e.printStackTrace();
            }
        }
    };

    static String dbPath() {
        return DB_NAME + ".v" + DB_FILE_VERSION + ".db";
    }

    public static synchronized AppDataBase get() {
        if (manager == null) {
            throw new RuntimeException("AppDataManager is no init");
        }
        if (dbInstance == null) {
            dbInstance = Room.databaseBuilder(App.getInstance(), AppDataBase.class, dbPath())
                    .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
                    .allowMainThreadQueries()
                    .build();
        }
        return dbInstance;
    }

    public static boolean backup(File path) throws IOException {
        synchronized (AppDataManager.class) {
            if (dbInstance != null) {
                if (dbInstance.isOpen()) {
                    try (Cursor cursor = dbInstance.getOpenHelper().getWritableDatabase()
                            .query("PRAGMA wal_checkpoint(TRUNCATE)")) {
                        if (!cursor.moveToFirst() || cursor.getInt(0) != 0) return false;
                    }
                    dbInstance.close();
                }
                dbInstance = null;
            }
            File db = App.getInstance().getDatabasePath(dbPath());
            if (db.exists()) {
                FileUtils.copyFile(db, path);
                return true;
            } else {
                return false;
            }
        }
    }

    public static synchronized boolean restore(File path) throws IOException {
        File db = App.getInstance().getDatabasePath(dbPath());
        if (path == null || !path.isFile() || path.length() < 100 || path.getCanonicalFile().equals(db.getCanonicalFile())) {
            return false;
        }
        File parent = db.getParentFile();
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) return false;
        File temp = File.createTempFile("restore-", ".db", parent);
        try {
            FileUtils.copyFile(path, temp);
            if (temp.length() != path.length()) return false;
            // Validate the staged copy, never the source on shared storage. No repair or
            // destructive fallback on corruption. A missing/bad backup leaves the live DB intact.
            try (android.database.sqlite.SQLiteDatabase candidate = android.database.sqlite.SQLiteDatabase.openDatabase(
                    temp.getPath(), null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY, ignored -> {});
                 Cursor tables = candidate.rawQuery("SELECT count(*) FROM sqlite_master WHERE type='table' "
                         + "AND name IN ('cache','vodRecord','vodCollect')", null)) {
                if (candidate.getVersion() != 1 || !tables.moveToFirst() || tables.getInt(0) != 3
                        || !candidate.isDatabaseIntegrityOk()) return false;
            } catch (SQLiteException invalid) {
                return false;
            }
            if (dbInstance != null) dbInstance.close();
            dbInstance = null;
            // Never discard uncheckpointed user records, even if the replacement itself is valid.
            File wal = new File(db.getPath() + "-wal");
            if (wal.length() > 0 || new File(db.getPath() + "-journal").length() > 0) return false;
            java.nio.file.Files.deleteIfExists(wal.toPath());
            java.nio.file.Files.deleteIfExists(new File(db.getPath() + "-shm").toPath());
            java.nio.file.Files.move(temp.toPath(), db.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return true;
        } finally {
            android.database.sqlite.SQLiteDatabase.deleteDatabase(temp);
        }
    }
}
