package com.asystent.kinowy.db;

import android.content.Context;

import androidx.room.Database;
import androidx.room.Room;
import androidx.room.RoomDatabase;

import com.asystent.kinowy.models.ActiveEmployee;
import com.asystent.kinowy.models.GlobalShift;
import com.asystent.kinowy.models.Loss;
import com.asystent.kinowy.models.MonthlyReport;
import com.asystent.kinowy.models.RateHistory;
import com.asystent.kinowy.models.Shift;
import com.asystent.kinowy.models.Tip;

import androidx.room.migration.Migration;
import androidx.sqlite.db.SupportSQLiteDatabase;

import com.asystent.kinowy.models.ScheduleImportLog;

/**
 * Główna baza danych Room dla aplikacji Asystent Kinowy.
 * Singleton — dostęp przez {@link #getInstance(Context)}.
 *
 * Historia wersji:
 *  v3 → v4 : dodano kolumnę `category` w shifts + tabela monthly_reports
 *  v5 → v6 : dodano kolumnę `is_replacement` w shifts
 *  v6 → v7 : dodano kolumny `is_closing_shift` i `closing_crew` w shifts
 *  v7 → v8 : dodano tabelę `active_employees` (słownik pracowników)
 *  v8 → v9 : dodano tabelę `global_shifts` (globalny grafik ekipy)
 *  v12 → v13: dodano tabelę `import_log` (historia importów grafików)
 *  v13 → v14: dodano tabelę `rate_history` (historia stawek godzinowych)
 *  v14 → v15: dodano unikalny indeks na rate_history.active_from (jedna stawka na dzień)
 *  v15 → v16: dodano kolumny is_active, role i last_seen_date do active_employees
 *  v16 → v17: dodano kolumny source_type i source_id do global_shifts oraz shifts
 *  v17 → v18: klasyfikacja starszych rekordów UNKNOWN i unikalny indeks global_shifts z source_type
 */
@Database(
    entities = {Shift.class, Loss.class, Tip.class, MonthlyReport.class, ActiveEmployee.class, GlobalShift.class, ScheduleImportLog.class, RateHistory.class},
    version = 18,
    exportSchema = true
)
public abstract class AppDatabase extends RoomDatabase {

    private static final String DATABASE_NAME = "asystent_kinowy_db";
    private static volatile AppDatabase INSTANCE;

    // -------------------------------------------------------------------------
    // Abstrakcyjne metody DAO
    // -------------------------------------------------------------------------

    public abstract ShiftDao shiftDao();

    public abstract LossDao lossDao();

    public abstract TipDao tipDao();

    public abstract MonthlyReportDao monthlyReportDao();

    public abstract EmployeeDao employeeDao();

    public abstract GlobalShiftDao globalShiftDao();

    public abstract ImportLogDao importLogDao();

    public abstract RateHistoryDao rateHistoryDao();

    // -------------------------------------------------------------------------
    // Migracje
    // -------------------------------------------------------------------------

    /**
     * v3 → v4
     * Dodaje kolumnę `category` do shifts i tworzy tabelę monthly_reports.
     */
    static final Migration MIGRATION_3_4 = new Migration(3, 4) {
        @Override
        public void migrate(@androidx.annotation.NonNull SupportSQLiteDatabase database) {
            database.execSQL(
                "ALTER TABLE shifts ADD COLUMN category TEXT DEFAULT 'UNKNOWN'"
            );
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS `monthly_reports` (" +
                "`monthYear` TEXT NOT NULL, " +
                "`calculatedHours` REAL NOT NULL, " +
                "`paperHours` REAL NOT NULL, " +
                "`calculatedSalary` REAL NOT NULL, " +
                "`actualSalary` REAL NOT NULL, " +
                "PRIMARY KEY(`monthYear`))"
            );
        }
    };

    /**
     * v4 → v5
     * Domyka lukę migracyjną między v4 a v5.
     */
    static final Migration MIGRATION_4_5 = new Migration(4, 5) {
        @Override
        public void migrate(@androidx.annotation.NonNull SupportSQLiteDatabase database) {
            // Brak zmian strukturalnych pomiędzy v4 a v5
        }
    };

    /**
     * v5 → v6
     * Dodaje kolumnę `is_replacement` do shifts.
     * Każda kolumna wymaga osobnego ALTER TABLE w SQLite.
     */
    static final Migration MIGRATION_5_6 = new Migration(5, 6) {
        @Override
        public void migrate(@androidx.annotation.NonNull SupportSQLiteDatabase database) {
            // Pobieramy listę wszystkich kolumn w tabeli 'shifts'
            android.database.Cursor cursor = database.query("PRAGMA table_info(shifts)");
            boolean hasIsReplacement = false;
            
            int nameIndex = cursor.getColumnIndex("name");
            if (nameIndex != -1) {
                while (cursor.moveToNext()) {
                    String columnName = cursor.getString(nameIndex);
                    if ("is_replacement".equals(columnName)) {
                        hasIsReplacement = true;
                        break;
                    }
                }
            }
            cursor.close();

            // Jeśli kolumny nie ma, dopiero wtedy wykonujemy ALTER TABLE
            if (!hasIsReplacement) {
                database.execSQL(
                    "ALTER TABLE shifts ADD COLUMN is_replacement INTEGER NOT NULL DEFAULT 0"
                );
            }
        }
    };

    /**
     * v6 → v7
     * Dodaje dwie nowe kolumny do obsługi zmian zamknięcia kina.
     * SQLite nie pozwala na dodanie wielu kolumn w jednym ALTER TABLE —
     * wymagane są dwa osobne zapytania.
     */
    static final Migration MIGRATION_6_7 = new Migration(6, 7) {
        @Override
        public void migrate(@androidx.annotation.NonNull SupportSQLiteDatabase database) {
            android.database.Cursor cursor = database.query("PRAGMA table_info(shifts)");
            boolean hasIsClosingShift = false;
            boolean hasClosingCrew = false;
            
            int nameIndex = cursor.getColumnIndex("name");
            if (nameIndex != -1) {
                while (cursor.moveToNext()) {
                    String columnName = cursor.getString(nameIndex);
                    if ("is_closing_shift".equals(columnName)) hasIsClosingShift = true;
                    if ("closing_crew".equals(columnName)) hasClosingCrew = true;
                }
            }
            cursor.close();

            // Dodajemy tylko to, czego brakuje
            if (!hasIsClosingShift) {
                database.execSQL(
                    "ALTER TABLE shifts ADD COLUMN is_closing_shift INTEGER NOT NULL DEFAULT 0"
                );
            }
            if (!hasClosingCrew) {
                database.execSQL(
                    "ALTER TABLE shifts ADD COLUMN closing_crew TEXT"
                );
            }
        }
    };

    /**
     * v7 → v8
     * Tworzy tabelę `active_employees` — słownik pracowników
     * zasilany automatycznie z parsera Excela.
     */
    static final Migration MIGRATION_7_8 = new Migration(7, 8) {
        @Override
        public void migrate(@androidx.annotation.NonNull SupportSQLiteDatabase database) {
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS `active_employees` (" +
                "`name` TEXT NOT NULL, " +
                "PRIMARY KEY(`name`))"
            );
        }
    };

    /**
     * v8 → v9
     * Tworzy tabelę `global_shifts` — pełny grafik ekipy kina.
     * Append Only — nigdy nie usuwamy, INSERT OR IGNORE chroni przed duplikatami.
     * Indeksy: po dacie (szybkie lookup) + unikalny composite (deduplikacja).
     */
    static final Migration MIGRATION_8_9 = new Migration(8, 9) {
        @Override
        public void migrate(@androidx.annotation.NonNull SupportSQLiteDatabase database) {
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS `global_shifts` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`name` TEXT NOT NULL, " +
                "`date` TEXT NOT NULL, " +
                "`start_time` TEXT, " +
                "`end_time` TEXT, " +
                "`category` TEXT DEFAULT 'UNKNOWN')"
            );
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_global_shifts_date` ON `global_shifts` (`date`)"
            );
            database.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_global_shifts_name_date_start_time_end_time` " +
                "ON `global_shifts` (`name`, `date`, `start_time`, `end_time`)"
            );
        }
    };

    /**
     * v9 → v10
     * Dodaje kolumnę `is_manually_edited` do global_shifts.
     * Chroni ręczne zmiany użytkownika przed nadpisaniem przez parser Excela.
     */
    static final Migration MIGRATION_9_10 = new Migration(9, 10) {
        @Override
        public void migrate(@androidx.annotation.NonNull SupportSQLiteDatabase database) {
            database.execSQL(
                "ALTER TABLE global_shifts ADD COLUMN is_manually_edited INTEGER NOT NULL DEFAULT 0"
            );
        }
    };

    /**
     * v10 → v11
     * Dodaje kolumnę `is_deleted` do global_shifts (soft delete).
     * Usunięte rekordy pozostają w bazie, blokując parser przed ponownym wstawieniem.
     */
    static final Migration MIGRATION_10_11 = new Migration(10, 11) {
        @Override
        public void migrate(@androidx.annotation.NonNull SupportSQLiteDatabase database) {
            database.execSQL(
                "ALTER TABLE global_shifts ADD COLUMN is_deleted INTEGER NOT NULL DEFAULT 0"
            );
        }
    };

    /**
     * v11 → v12
     * Dodaje kolumny alarmu do global_shifts.
     * has_alarm — czy użytkownik ustawił budzik na tę zmianę.
     * alarm_offset_minutes — ile minut przed startTime ma się włączyć.
     */
    static final Migration MIGRATION_11_12 = new Migration(11, 12) {
        @Override
        public void migrate(@androidx.annotation.NonNull SupportSQLiteDatabase database) {
            database.execSQL(
                "ALTER TABLE global_shifts ADD COLUMN has_alarm INTEGER NOT NULL DEFAULT 0"
            );
            database.execSQL(
                "ALTER TABLE global_shifts ADD COLUMN alarm_offset_minutes INTEGER NOT NULL DEFAULT 0"
            );
        }
    };

    public static final Migration MIGRATION_12_13 = new Migration(12, 13) {
        @Override
        public void migrate(SupportSQLiteDatabase database) {
            database.execSQL("CREATE TABLE IF NOT EXISTS `import_log` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`source_type` TEXT, " +
                    "`source_file` TEXT, " +
                    "`imported_at` TEXT, " +
                    "`shifts_added` INTEGER NOT NULL, " +
                    "`shifts_skipped` INTEGER NOT NULL, " +
                    "`confidence` REAL NOT NULL)");
        }
    };

    /**
     * v13 → v14
     * Tworzy tabelę `rate_history` — historia stawek godzinowych.
     * Pozwala precyzyjnie obliczyć wypłatę przy podwyżce w trakcie miesiąca
     * (każda zmiana jest mnożona przez stawkę obowiązującą w jej dniu).
     *
     * UWAGA: Seed początkowej stawki jest wykonywany przez MainViewModel
     * przy pierwszym uruchomieniu po migracji (z SharedPreferences).
     */
    public static final Migration MIGRATION_13_14 = new Migration(13, 14) {
        @Override
        public void migrate(SupportSQLiteDatabase database) {
            // UWAGA: active_from musi być TEXT (nullable) — bez NOT NULL,
            // żeby pasować do @ColumnInfo w RateHistory.java (notNull=false domyślnie).
            // Brak CREATE INDEX — Room nie deklaruje @Index w encji, więc nie może go tu być.
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS `rate_history` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`active_from` TEXT, " +
                "`rate` REAL NOT NULL, " +
                "`note` TEXT)"
            );
        }
    };


    /**
     * v14 → v15
     * Dodaje unikalny indeks na kolumnie active_from w rate_history.
     * Gwarantuje zasadę "jedna obowiązująca stawka na jeden dzień".
     * Przy próbie dodania drugiej stawki z tą samą datą — Room wykona REPLACE.
     *
     * UWAGA: SQLite nie obsługuje ALTER INDEX — trzeba upuścić dane
     * i odtworzyć tabelę ze świeżym indeksem.
     */
    public static final Migration MIGRATION_14_15 = new Migration(14, 15) {
        @Override
        public void migrate(SupportSQLiteDatabase database) {
            // 1. Utwórz tabelę tymczasową
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS `rate_history_new` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`active_from` TEXT, " +
                "`rate` REAL NOT NULL, " +
                "`note` TEXT)"
            );
            // 2. Przenieś dane — przy duplikatach active_from zachowaj tylko ostatnio wstawiony (MAX(id))
            database.execSQL(
                "INSERT INTO rate_history_new (id, active_from, rate, note) " +
                "SELECT id, active_from, rate, note FROM rate_history " +
                "WHERE id IN (SELECT MAX(id) FROM rate_history GROUP BY active_from) " +
                "ORDER BY id ASC"
            );
            // 3. Usuń starą tabelę
            database.execSQL("DROP TABLE IF EXISTS `rate_history`");
            // 4. Przemianuj nową na właściwą
            database.execSQL("ALTER TABLE `rate_history_new` RENAME TO `rate_history`");
            // 5. Utwórz unikalny indeks
            database.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_rate_history_active_from` " +
                "ON `rate_history` (`active_from`)"
            );
        }
    };

    /**
     * v15 → v16
     * Dodaje kolumny `is_active`, `role` oraz `last_seen_date` do tabeli active_employees.
     * Pozwala rozróżniać Team Leaderów / Menadżerów od zwykłych pracowników oraz
     * ukrywać nieaktywne osoby, które już nie pracują w kinie.
     */
    public static final Migration MIGRATION_15_16 = new Migration(15, 16) {
        @Override
        public void migrate(@androidx.annotation.NonNull SupportSQLiteDatabase database) {
            android.database.Cursor cursor = database.query("PRAGMA table_info(active_employees)");
            boolean hasIsActive = false;
            boolean hasRole = false;
            boolean hasLastSeen = false;
            int nameIndex = cursor.getColumnIndex("name");
            if (nameIndex != -1) {
                while (cursor.moveToNext()) {
                    String col = cursor.getString(nameIndex);
                    if ("is_active".equals(col)) hasIsActive = true;
                    if ("role".equals(col)) hasRole = true;
                    if ("last_seen_date".equals(col)) hasLastSeen = true;
                }
            }
            cursor.close();

            if (!hasIsActive) {
                database.execSQL(
                    "ALTER TABLE `active_employees` ADD COLUMN `is_active` INTEGER NOT NULL DEFAULT 1"
                );
            }
            if (!hasRole) {
                database.execSQL(
                    "ALTER TABLE `active_employees` ADD COLUMN `role` TEXT NOT NULL DEFAULT 'EMPLOYEE'"
                );
            }
            if (!hasLastSeen) {
                database.execSQL(
                    "ALTER TABLE `active_employees` ADD COLUMN `last_seen_date` TEXT"
                );
            }
        }
    };

    /**
     * v16 → v17
     * Dodaje kolumny `source_type` oraz `source_id` do tabel `global_shifts` i `shifts`
     * w celu bezpiecznej izolacji danych z wielu źródeł importu (OCR, Grafik Biurowy, Grafik Pracowniczy, Manual).
     */
    public static final Migration MIGRATION_16_17 = new Migration(16, 17) {
        @Override
        public void migrate(@androidx.annotation.NonNull SupportSQLiteDatabase database) {
            ensureSourceColumns(database, "global_shifts");
            ensureSourceColumns(database, "shifts");
            backfillUnknownSourceTypes(database);
        }

        private void ensureSourceColumns(SupportSQLiteDatabase database, String tableName) {
            android.database.Cursor cursor = database.query("PRAGMA table_info(" + tableName + ")");
            boolean hasSourceType = false;
            boolean hasSourceId = false;
            int nameIndex = cursor.getColumnIndex("name");
            if (nameIndex != -1) {
                while (cursor.moveToNext()) {
                    String col = cursor.getString(nameIndex);
                    if ("source_type".equals(col)) hasSourceType = true;
                    if ("source_id".equals(col)) hasSourceId = true;
                }
            }
            cursor.close();

            if (!hasSourceType) {
                database.execSQL(
                    "ALTER TABLE `" + tableName + "` ADD COLUMN `source_type` TEXT NOT NULL DEFAULT 'UNKNOWN'"
                );
            }
            if (!hasSourceId) {
                database.execSQL(
                    "ALTER TABLE `" + tableName + "` ADD COLUMN `source_id` TEXT NOT NULL DEFAULT ''"
                );
            }
        }
    };

    private static void backfillUnknownSourceTypes(SupportSQLiteDatabase database) {
        database.execSQL(
            "UPDATE `global_shifts` SET `source_type` = CASE " +
            "WHEN `is_manually_edited` = 1 OR `is_deleted` = 1 THEN 'MANUAL' " +
            "WHEN `name` LIKE '%(TL)%' OR `name` LIKE '%(Manager)%' OR `name` LIKE '%(Deputy)%' " +
            "  OR UPPER(`category`) IN ('OPEN', 'ZAMEK', 'MIĘDZYZMIANA') THEN 'EXCEL_OFFICE' " +
            "ELSE 'EXCEL_STAFF' END " +
            "WHERE `source_type` = 'UNKNOWN' OR `source_type` = ''"
        );
        database.execSQL(
            "UPDATE `shifts` SET `source_type` = CASE " +
            "WHEN `isManual` = 1 THEN 'MANUAL' " +
            "WHEN UPPER(`category`) IN ('OPEN', 'ZAMEK', 'MIĘDZYZMIANA') " +
            "  OR `description` LIKE '%(TL)%' OR `description` LIKE '%(Manager)%' OR `description` LIKE '%(Deputy)%' THEN 'EXCEL_OFFICE' " +
            "ELSE 'EXCEL_STAFF' END " +
            "WHERE `source_type` = 'UNKNOWN' OR `source_type` = ''"
        );
    }

    /**
     * v17 → v18
     * Backfilluje ewentualne rekordy UNKNOWN z v17 oraz rozszerza unikalny indeks global_shifts
     * o kolumnę `source_type`, pozwalając na niezależne przechowywanie tych samych zmian z różnych źródeł.
     */
    public static final Migration MIGRATION_17_18 = new Migration(17, 18) {
        @Override
        public void migrate(@androidx.annotation.NonNull SupportSQLiteDatabase database) {
            backfillUnknownSourceTypes(database);
            database.execSQL("DROP INDEX IF EXISTS `index_global_shifts_name_date_start_time_end_time`");
            database.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_global_shifts_name_date_start_time_end_time_source_type` " +
                "ON `global_shifts` (`name`, `date`, `start_time`, `end_time`, `source_type`)"
            );
        }
    };

    // -------------------------------------------------------------------------
    // Singleton
    // -------------------------------------------------------------------------

    public static AppDatabase getInstance(Context context) {
        if (INSTANCE == null) {
            synchronized (AppDatabase.class) {
                if (INSTANCE == null) {
                    INSTANCE = Room.databaseBuilder(
                            context.getApplicationContext(),
                            AppDatabase.class,
                            DATABASE_NAME
                    )
                    .addMigrations(
                        MIGRATION_3_4,   // v3 → v4
                        MIGRATION_4_5,   // v4 → v5
                        MIGRATION_5_6,   // v5 → v6
                        MIGRATION_6_7,   // v6 → v7
                        MIGRATION_7_8,   // v7 → v8 (słownik pracowników)
                        MIGRATION_8_9,   // v8 → v9 (globalny grafik ekipy)
                        MIGRATION_9_10,  // v9 → v10 (manual override flag)
                        MIGRATION_10_11, // v10 → v11 (soft delete)
                        MIGRATION_11_12, // v11 → v12 (alarm budzik)
                        MIGRATION_12_13, // v12 → v13 (historia importu)
                        MIGRATION_13_14, // v13 → v14 (historia stawek)
                        MIGRATION_14_15, // v14 → v15 (unikalny indeks na active_from)
                        MIGRATION_15_16, // v15 → v16 (aktywność i role pracowników)
                        MIGRATION_16_17, // v16 → v17 (izolacja źródeł importu)
                        MIGRATION_17_18  // v17 → v18 (backfill UNKNOWN + indeks source_type)
                    )
                    // Fallback wyłącznie dla przestarzałych odsłon (v1 i v2) przed uruchomieniem wczesnych archiwizowanych migracji
                    .fallbackToDestructiveMigrationFrom(1, 2)
                    .build();
                }
            }
        }
        return INSTANCE;
    }
}
