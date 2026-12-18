package com.asystent.kinowy;

import android.app.AlarmManager;
import android.content.Context;
import android.content.Intent;
import android.database.sqlite.SQLiteDatabase;

import androidx.room.Room;
import androidx.test.core.app.ApplicationProvider;

import com.asystent.kinowy.alarm.AlarmScheduler;
import com.asystent.kinowy.alarm.BootAlarmReceiver;
import com.asystent.kinowy.db.AppDatabase;
import com.asystent.kinowy.models.BhpAlert;
import com.asystent.kinowy.models.GlobalShift;
import com.asystent.kinowy.models.Shift;
import com.asystent.kinowy.parsers.NewFormatExcelParser;
import com.asystent.kinowy.parsers.ScheduleParseOptions;
import com.asystent.kinowy.parsers.ScheduleParseResult;
import com.asystent.kinowy.utils.BhpGuard;
import com.asystent.kinowy.utils.ShiftUtils;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlarmManager;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Zestaw testów akceptacyjnych i integracyjnych SQLite Room obejmujących izolację źródeł importu,
 * indeks multi-source, czyszczenie WOLNE w Gmail sync, migrację v16→v18 oraz alarmy po rebocie/zmianie uprawnień.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class ScheduleAcceptanceScenarioTest {

    private byte[] createScheduleWorkbook(String monthHeader, String roleHeader,
                                          String userShiftDay1, String userShiftDay2, String userShiftDay3,
                                          String coworkerName, String coworkerShiftDay1) throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet("Grafik");

            // Wiersz 0: miesiąc + rola
            Row row0 = sheet.createRow(0);
            row0.createCell(0).setCellValue(monthHeader);
            row0.createCell(2).setCellValue(roleHeader);
            row0.createCell(3).setCellValue(roleHeader);

            // Wiersz 1: nagłówki kolumn i imiona
            Row row1 = sheet.createRow(1);
            row1.createCell(0).setCellValue("dzień");
            row1.createCell(1).setCellValue("data");
            row1.createCell(2).setCellValue("Kacper");
            row1.createCell(3).setCellValue(coworkerName);

            // Dni listopada 2026: 1=nd, 2=pn, 3=wt, 4=śr (min 3 pary dla crossCheckMonthWithDaysOfWeek)
            String[] dayNames = {"niedziela", "poniedziałek", "wtorek", "środa"};
            String[] userShifts = {userShiftDay1, userShiftDay2, userShiftDay3, "WOLNE"};
            for (int d = 0; d < 4; d++) {
                Row r = sheet.createRow(2 + d);
                r.createCell(0).setCellValue(dayNames[d]);
                r.createCell(1).setCellValue(d + 1);
                r.createCell(2).setCellValue(userShifts[d]);
                if (d == 0) {
                    r.createCell(3).setCellValue(coworkerShiftDay1);
                } else {
                    r.createCell(3).setCellValue("WOLNE");
                }
            }

            workbook.write(out);
            return out.toByteArray();
        }
    }

    @Test
    public void excelParser_separatesOfficeAndStaffSources_andRejectsInvalidHourRange() throws Exception {
        NewFormatExcelParser parser = new NewFormatExcelParser();

        byte[] officeBytes = createScheduleWorkbook(
                "Listopad", "Team Leader",
                "close", "open", "17-29",
                "Anna", "17:00-01:00"
        );
        byte[] staffBytes = createScheduleWorkbook(
                "Listopad", "Bar",
                "10:00-18:00", "WOLNE", "close od 29",
                "Ola", "17:00-23:00"
        );

        ScheduleParseOptions options = new ScheduleParseOptions("Kacper", "Team Leader", 2026, true);
        ScheduleParseResult officeResult = parser.parse(new ByteArrayInputStream(officeBytes), options);
        ScheduleParseResult staffResult = parser.parse(new ByteArrayInputStream(staffBytes), options);

        assertEquals(GlobalShift.SOURCE_EXCEL_OFFICE, officeResult.getSourceType());
        assertEquals(GlobalShift.SOURCE_EXCEL_STAFF, staffResult.getSourceType());
        assertNotEquals(officeResult.getSourceId(), staffResult.getSourceId());
        assertEquals("EXCEL_OFFICE:2026-11", officeResult.getSourceId());
        assertEquals("EXCEL_STAFF:2026-11", staffResult.getSourceId());

        assertFalse(officeResult.getAllGlobalShifts().isEmpty());
        for (GlobalShift gs : officeResult.getAllGlobalShifts()) {
            assertEquals(GlobalShift.SOURCE_EXCEL_OFFICE, gs.getSourceType());
            assertEquals("EXCEL_OFFICE:2026-11", gs.getSourceId());
            assertNotEquals("2026-11-03", gs.getDate()); // "17-29" odrzucone
        }
        for (GlobalShift gs : staffResult.getAllGlobalShifts()) {
            assertEquals(GlobalShift.SOURCE_EXCEL_STAFF, gs.getSourceType());
            assertEquals("EXCEL_STAFF:2026-11", gs.getSourceId());
            assertNotEquals("2026-11-03", gs.getDate()); // "close od 29" odrzucone
        }

        // Zweryfikuj, że błędne wpisy użytkownika w dniu 03 nie utworzyły fałszywych zmian roboczych 17:00-01:00
        for (Shift s : officeResult.getTargetUserShifts()) {
            if ("2026-11-03".equals(s.getDate())) {
                assertFalse(s.isWorkDay());
            }
            assertEquals(GlobalShift.SOURCE_EXCEL_OFFICE, s.getSourceType());
        }
    }

    @Test
    public void shiftUtils_distinguishesMultipleEmployeesWithSameStartTime() {
        GlobalShift userShift = new GlobalShift("Kacper (TL)", "2026-11-14", "17:00", "01:00", "ZAMEK");
        GlobalShift otherKacper = new GlobalShift("Kacper (Deputy)", "2026-11-14", "17:00", "01:00", "ZAMEK");
        GlobalShift manager = new GlobalShift("Anna (Manager)", "2026-11-14", "17:00", "23:00", "MIĘDZYZMIANA");
        GlobalShift barWorker = new GlobalShift("Ola", "2026-11-14", "17:00", "23:00", "BAR");
        List<GlobalShift> dayShifts = Arrays.asList(userShift, otherKacper, manager, barWorker);

        assertTrue(ShiftUtils.isSelfShift(userShift, "Kacper", "17:00", "01:00"));
        assertFalse(ShiftUtils.isSelfShift(otherKacper, "Kacper", "17:00", "01:00"));
        assertFalse(ShiftUtils.isSelfShift(barWorker, "Kacper", "17:00", "01:00"));

        String crew = ShiftUtils.buildOverlappingCrewString("17:00", "01:00", "ZAMEK", "Kacper", dayShifts);
        assertNotNull(crew);
        assertTrue(crew.contains("Kacper (Deputy)"));
        assertTrue(crew.contains("Anna (Manager)"));
        assertFalse(crew.contains("Kacper (TL)"));
        assertFalse(crew.contains("Ola"));
        assertEquals(4, ShiftUtils.getOverlappingShifts("17:00", "01:00", dayShifts).size());
    }

    @Test
    public void sourceMetadata_normalizesNullValuesSafely() {
        GlobalShift gs = new GlobalShift("Jan", "2026-11-14", "09:00", "17:00", "BAR");
        assertEquals(GlobalShift.SOURCE_UNKNOWN, gs.getSourceType());
        assertEquals("", gs.getSourceId());

        gs.setSourceType(null);
        gs.setSourceId(null);
        assertEquals(GlobalShift.SOURCE_UNKNOWN, gs.getSourceType());
        assertEquals("", gs.getSourceId());

        Shift s = new Shift("2026-11-14", "09:00", "17:00", "BAR", true, false, "BAR");
        assertEquals(GlobalShift.SOURCE_UNKNOWN, s.getSourceType());
        assertEquals("", s.getSourceId());

        s.setSourceType(null);
        s.setSourceId(null);
        assertEquals(GlobalShift.SOURCE_UNKNOWN, s.getSourceType());
        assertEquals("", s.getSourceId());
    }

    @Test
    public void bhpGuard_handlesNightShiftAndSameDayClopenWithoutCrashes() {
        List<Shift> shifts = Arrays.asList(
                new Shift("2026-11-14", "09:00", "13:00", "Biuro", true, false, "BAR"),
                new Shift("2026-11-14", "17:00", "02:00", "Zamek", true, false, "ZAMEK"),
                new Shift("2026-11-15", "09:00", "17:00", "Open", true, false, "OPEN")
        );

        List<BhpAlert> alerts = BhpGuard.checkSchedule(shifts);
        boolean hasClopenOnNextMorning = false;
        for (BhpAlert alert : alerts) {
            if ("CLOPEN".equals(alert.getType()) && "2026-11-15".equals(alert.getDate())) {
                hasClopenOnNextMorning = true;
                break;
            }
        }
        assertTrue(hasClopenOnNextMorning);
    }

    @Test
    public void room_multiSourceImport_ocrOfficeAndStaffCoexistWithoutDataLoss() {
        Context context = ApplicationProvider.getApplicationContext();
        AppDatabase db = Room.inMemoryDatabaseBuilder(context, AppDatabase.class)
                .allowMainThreadQueries()
                .build();
        try {
            GlobalShift ocrGlobal = new GlobalShift("Kacper (TL)", "2026-11-14", "17:00", "01:00", "ZAMEK");
            ocrGlobal.setSourceType(GlobalShift.SOURCE_OCR);
            ocrGlobal.setSourceId("OCR:2026-11");
            Shift ocrUser = new Shift("2026-11-14", "17:00", "01:00", "Zamek OCR", true, false, "ZAMEK");
            ocrUser.setSourceType(GlobalShift.SOURCE_OCR);
            ocrUser.setSourceId("OCR:2026-11");
            db.globalShiftDao().insertAllSafe(Collections.singletonList(ocrGlobal));
            db.shiftDao().insert(ocrUser);

            // Import grafiku biurowego na ten sam dzień (nie może skasować OCR!)
            db.globalShiftDao().deleteNonManualGlobalShiftsForDateNameAndSource(
                    "2026-11-14", "Kacper (TL)", GlobalShift.SOURCE_EXCEL_OFFICE);
            db.shiftDao().deleteNonManualShiftsForDateAndSource("2026-11-14", GlobalShift.SOURCE_EXCEL_OFFICE);

            GlobalShift officeGlobal = new GlobalShift("Anna (Manager)", "2026-11-14", "09:00", "17:00", "OPEN");
            officeGlobal.setSourceType(GlobalShift.SOURCE_EXCEL_OFFICE);
            officeGlobal.setSourceId("EXCEL_OFFICE:2026-11");
            Shift officeUser = new Shift("2026-11-14", "09:00", "17:00", "Open Biuro", true, false, "OPEN");
            officeUser.setSourceType(GlobalShift.SOURCE_EXCEL_OFFICE);
            officeUser.setSourceId("EXCEL_OFFICE:2026-11");
            db.globalShiftDao().insertAllSafe(Collections.singletonList(officeGlobal));
            db.shiftDao().insert(officeUser);

            // Import grafiku pracowniczego (nie może skasować ani OCR, ani Biurowego!)
            db.globalShiftDao().deleteNonManualGlobalShiftsForDateNameAndSource(
                    "2026-11-14", "Ola", GlobalShift.SOURCE_EXCEL_STAFF);
            db.shiftDao().deleteNonManualShiftsForDateAndSource("2026-11-14", GlobalShift.SOURCE_EXCEL_STAFF);

            GlobalShift staffGlobal = new GlobalShift("Ola", "2026-11-14", "16:00", "23:00", "BAR");
            staffGlobal.setSourceType(GlobalShift.SOURCE_EXCEL_STAFF);
            staffGlobal.setSourceId("EXCEL_STAFF:2026-11");
            db.globalShiftDao().insertAllSafe(Collections.singletonList(staffGlobal));

            List<GlobalShift> globalForDay = db.globalShiftDao().getShiftsByDate("2026-11-14");
            assertEquals(3, globalForDay.size());

            List<Shift> userForDay = db.shiftDao().getShiftsByDateSync("2026-11-14");
            assertEquals(2, userForDay.size());
        } finally {
            db.close();
        }
    }

    @Test
    public void room_identicalShiftFromTwoSources_survivesWhenOneSourceRemoved() {
        Context context = ApplicationProvider.getApplicationContext();
        AppDatabase db = Room.inMemoryDatabaseBuilder(context, AppDatabase.class)
                .allowMainThreadQueries()
                .build();
        try {
            GlobalShift office = new GlobalShift("Anna (Manager)", "2026-11-14", "09:00", "17:00", "OPEN");
            office.setSourceType(GlobalShift.SOURCE_EXCEL_OFFICE);
            office.setSourceId("EXCEL_OFFICE:2026-11");

            GlobalShift ocr = new GlobalShift("Anna (Manager)", "2026-11-14", "09:00", "17:00", "OPEN");
            ocr.setSourceType(GlobalShift.SOURCE_OCR);
            ocr.setSourceId("OCR:2026-11");

            db.globalShiftDao().insertAllSafe(Arrays.asList(office, ocr));

            // W bazie istnieją oba źródła, ale odczyt widoku ekipy deduplikuje wpis dla UI
            assertEquals(2, db.globalShiftDao().getShiftsByDateRaw("2026-11-14").size());
            assertEquals(1, db.globalShiftDao().getShiftsByDate("2026-11-14").size());

            // Usunięcie źródła EXCEL_OFFICE zachowuje wpis ze źródła OCR
            db.globalShiftDao().deleteNonManualGlobalShiftsForDateNameAndSource(
                    "2026-11-14", "Anna (Manager)", GlobalShift.SOURCE_EXCEL_OFFICE);

            List<GlobalShift> remaining = db.globalShiftDao().getShiftsByDate("2026-11-14");
            assertEquals(1, remaining.size());
            assertEquals(GlobalShift.SOURCE_OCR, remaining.get(0).getSourceType());
        } finally {
            db.close();
        }
    }

    @Test
    public void room_gmailWolneOverwrite_deletesPreviousShiftFromSameSourceOnly() {
        Context context = ApplicationProvider.getApplicationContext();
        AppDatabase db = Room.inMemoryDatabaseBuilder(context, AppDatabase.class)
                .allowMainThreadQueries()
                .build();
        try {
            Shift excelShift = new Shift("2026-11-18", "17:00", "01:00", "Zamek Gmail", true, false, "ZAMEK");
            excelShift.setSourceType(GlobalShift.SOURCE_EXCEL_OFFICE);
            excelShift.setSourceId("GMAIL_1");

            Shift ocrShift = new Shift("2026-11-18", "10:00", "16:00", "OCR", true, false, "BAR");
            ocrShift.setSourceType(GlobalShift.SOURCE_OCR);
            ocrShift.setSourceId("OCR:2026-11");

            db.shiftDao().insert(excelShift);
            db.shiftDao().insert(ocrShift);

            // Nowy mail z tego samego źródła oznacza dzień jako WOLNE -> kasuje starą zmianę tego źródła
            int deleted = db.shiftDao().deleteNonManualShiftsForDateAndSource(
                    "2026-11-18", GlobalShift.SOURCE_EXCEL_OFFICE);
            assertEquals(1, deleted);

            List<Shift> remaining = db.shiftDao().getShiftsByDateSync("2026-11-18");
            assertEquals(1, remaining.size());
            assertEquals(GlobalShift.SOURCE_OCR, remaining.get(0).getSourceType());
        } finally {
            db.close();
        }
    }

    @Test
    public void room_migration16To18_preservesDataBackfillsSourcesAndUpdatesUniqueIndex() {
        Context context = ApplicationProvider.getApplicationContext();
        File dbFile = new File(context.getCacheDir(), "migration_v16_to_v18_test.db");
        if (dbFile.exists()) dbFile.delete();

        SQLiteDatabase rawDb = SQLiteDatabase.openOrCreateDatabase(dbFile, null);
        try {
            rawDb.execSQL("CREATE TABLE IF NOT EXISTS `shifts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `date` TEXT, `start_time` TEXT, `end_time` TEXT, `description` TEXT, `confirmed` INTEGER NOT NULL, `isManual` INTEGER NOT NULL, `is_replacement` INTEGER NOT NULL DEFAULT false, `category` TEXT DEFAULT 'UNKNOWN', `is_closing_shift` INTEGER NOT NULL DEFAULT 0, `closing_crew` TEXT)");
            rawDb.execSQL("CREATE TABLE IF NOT EXISTS `losses` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `date` TEXT, `amount` REAL NOT NULL, `description` TEXT)");
            rawDb.execSQL("CREATE TABLE IF NOT EXISTS `tips` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `date` TEXT, `amount` REAL NOT NULL, `description` TEXT)");
            rawDb.execSQL("CREATE TABLE IF NOT EXISTS `monthly_reports` (`monthYear` TEXT NOT NULL, `calculatedHours` REAL NOT NULL, `paperHours` REAL NOT NULL, `calculatedSalary` REAL NOT NULL, `actualSalary` REAL, PRIMARY KEY(`monthYear`))");
            rawDb.execSQL("CREATE TABLE IF NOT EXISTS `active_employees` (`name` TEXT NOT NULL, `is_active` INTEGER NOT NULL DEFAULT 1, `role` TEXT NOT NULL DEFAULT 'EMPLOYEE', `last_seen_date` TEXT, PRIMARY KEY(`name`))");
            rawDb.execSQL("CREATE TABLE IF NOT EXISTS `global_shifts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `date` TEXT NOT NULL, `start_time` TEXT, `end_time` TEXT, `category` TEXT DEFAULT 'UNKNOWN', `is_manually_edited` INTEGER NOT NULL DEFAULT 0, `is_deleted` INTEGER NOT NULL DEFAULT 0, `has_alarm` INTEGER NOT NULL DEFAULT 0, `alarm_offset_minutes` INTEGER NOT NULL DEFAULT 0)");
            rawDb.execSQL("CREATE INDEX IF NOT EXISTS `index_global_shifts_date` ON `global_shifts` (`date`)");
            rawDb.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_global_shifts_name_date_start_time_end_time` ON `global_shifts` (`name`, `date`, `start_time`, `end_time`)");
            rawDb.execSQL("CREATE TABLE IF NOT EXISTS `import_log` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `source_type` TEXT, `source_file` TEXT, `imported_at` TEXT, `shifts_added` INTEGER NOT NULL, `shifts_skipped` INTEGER NOT NULL, `confidence` REAL NOT NULL)");
            rawDb.execSQL("CREATE TABLE IF NOT EXISTS `rate_history` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `active_from` TEXT, `rate` REAL NOT NULL, `note` TEXT)");
            rawDb.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_rate_history_active_from` ON `rate_history` (`active_from`)");
            rawDb.execSQL("CREATE TABLE IF NOT EXISTS `room_master_table` (id INTEGER PRIMARY KEY, identity_hash TEXT)");
            rawDb.execSQL("INSERT OR REPLACE INTO `room_master_table` (id, identity_hash) VALUES (42, '56d22f38e43292d22483b44b1dc9b23f')");

            rawDb.execSQL("INSERT INTO `global_shifts` (name, date, start_time, end_time, category, is_manually_edited, is_deleted, has_alarm, alarm_offset_minutes) VALUES ('Kacper (TL)', '2026-11-10', '17:00', '01:00', 'ZAMEK', 0, 0, 1, 60)");
            rawDb.execSQL("INSERT INTO `global_shifts` (name, date, start_time, end_time, category, is_manually_edited, is_deleted, has_alarm, alarm_offset_minutes) VALUES ('Ola', '2026-11-10', '16:00', '23:00', 'BAR', 0, 0, 0, 0)");
            rawDb.execSQL("INSERT INTO `global_shifts` (name, date, start_time, end_time, category, is_manually_edited, is_deleted, has_alarm, alarm_offset_minutes) VALUES ('Jan', '2026-11-11', '09:00', '17:00', 'BAR', 1, 0, 0, 0)");

            rawDb.execSQL("INSERT INTO `shifts` (date, start_time, end_time, description, confirmed, isManual, is_replacement, category, is_closing_shift, closing_crew) VALUES ('2026-11-10', '17:00', '01:00', 'Zamek', 1, 0, 0, 'ZAMEK', 1, 'Ola')");
            rawDb.execSQL("INSERT INTO `shifts` (date, start_time, end_time, description, confirmed, isManual, is_replacement, category, is_closing_shift, closing_crew) VALUES ('2026-11-11', '10:00', '18:00', 'Bar ręczny', 1, 1, 0, 'BAR', 0, '')");
            rawDb.setVersion(16);
        } finally {
            rawDb.close();
        }

        AppDatabase migratedDb = Room.databaseBuilder(context, AppDatabase.class, dbFile.getAbsolutePath())
                .addMigrations(AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18)
                .allowMainThreadQueries()
                .build();
        try {
            List<GlobalShift> migratedGlobals = migratedDb.globalShiftDao().getAllGlobalShiftsRawSync();
            assertEquals(3, migratedGlobals.size());
            for (GlobalShift gs : migratedGlobals) {
                assertNotEquals(GlobalShift.SOURCE_UNKNOWN, gs.getSourceType());
                if ("Kacper (TL)".equals(gs.getName())) {
                    assertEquals(GlobalShift.SOURCE_EXCEL_OFFICE, gs.getSourceType());
                } else if ("Ola".equals(gs.getName())) {
                    assertEquals(GlobalShift.SOURCE_EXCEL_STAFF, gs.getSourceType());
                } else if ("Jan".equals(gs.getName())) {
                    assertEquals(GlobalShift.SOURCE_MANUAL, gs.getSourceType());
                }
            }

            List<Shift> migratedShifts = migratedDb.shiftDao().getAllShiftsSync();
            assertEquals(2, migratedShifts.size());
            for (Shift s : migratedShifts) {
                assertNotEquals(GlobalShift.SOURCE_UNKNOWN, s.getSourceType());
                if (s.isManual()) {
                    assertEquals(GlobalShift.SOURCE_MANUAL, s.getSourceType());
                } else {
                    assertEquals(GlobalShift.SOURCE_EXCEL_OFFICE, s.getSourceType());
                }
            }

            // Nowy indeks 5-kolumnowy pozwala na wstawienie tej samej zmiany z drugiego źródła (OCR)
            GlobalShift ocrDup = new GlobalShift("Ola", "2026-11-10", "16:00", "23:00", "BAR");
            ocrDup.setSourceType(GlobalShift.SOURCE_OCR);
            ocrDup.setSourceId("OCR:2026-11");
            long insertedId = migratedDb.globalShiftDao().insertGlobalShift(ocrDup);
            assertTrue(insertedId > 0);
        } finally {
            migratedDb.close();
            if (dbFile.exists()) dbFile.delete();
        }
    }

    @Test
    public void room_alarmPreservationAndBootPermissionReschedule_isolatedToUser() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        context.getSharedPreferences("asystent_kinowy_prefs", Context.MODE_PRIVATE)
                .edit()
                .putString("user_name", "Kacper")
                .commit();

        AlarmManager alarmManager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        ShadowAlarmManager shadowAlarmManager = Shadows.shadowOf(alarmManager);
        shadowAlarmManager.getScheduledAlarms().clear();

        AppDatabase db = AppDatabase.getInstance(context);
        ExecutorService dbExecutor = Executors.newSingleThreadExecutor();
        try {
            List<GlobalShift> userAlarms = dbExecutor.submit(() -> {
                db.runInTransaction(() -> {
                    db.getOpenHelper().getWritableDatabase().execSQL("DELETE FROM global_shifts");
                    db.getOpenHelper().getWritableDatabase().execSQL("DELETE FROM shifts");
                });

                GlobalShift userAlarmShift = new GlobalShift("Kacper (TL)", "2099-11-14", "17:00", "01:00", "ZAMEK");
                userAlarmShift.setSourceType(GlobalShift.SOURCE_EXCEL_OFFICE);
                userAlarmShift.setHasAlarm(true);
                userAlarmShift.setAlarmOffsetMinutes(45);

                GlobalShift coworkerShift = new GlobalShift("Anna", "2099-11-14", "17:00", "01:00", "BAR");
                coworkerShift.setSourceType(GlobalShift.SOURCE_EXCEL_STAFF);
                coworkerShift.setHasAlarm(false);

                db.globalShiftDao().insertAll(Arrays.asList(userAlarmShift, coworkerShift));
                return db.globalShiftDao().getUserShiftsWithAlarms("Kacper");
            }).get();

            assertEquals(1, userAlarms.size());
            assertEquals("Kacper (TL)", userAlarms.get(0).getName());

            BootAlarmReceiver receiver = new BootAlarmReceiver();
            receiver.onReceive(context, new Intent(Intent.ACTION_BOOT_COMPLETED));
            for (int i = 0; i < 200 && shadowAlarmManager.getScheduledAlarms().isEmpty(); i++) {
                Thread.sleep(25);
            }
            assertEquals(1, shadowAlarmManager.getScheduledAlarms().size());

            shadowAlarmManager.getScheduledAlarms().clear();
            receiver.onReceive(context, new Intent("android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"));
            for (int i = 0; i < 200 && shadowAlarmManager.getScheduledAlarms().isEmpty(); i++) {
                Thread.sleep(25);
            }
            assertEquals(1, shadowAlarmManager.getScheduledAlarms().size());

            // Upewnij się, że współpracownik o tej samej godzinie startu pozostał bez alarmu
            List<GlobalShift> dayShifts = dbExecutor.submit(
                    () -> db.globalShiftDao().getShiftsByDate("2099-11-14")).get();
            for (GlobalShift gs : dayShifts) {
                if ("Anna".equals(gs.getName())) {
                    assertFalse(gs.isHasAlarm());
                }
            }
            AlarmScheduler.cancelAlarm(context, userAlarms.get(0));
        } finally {
            dbExecutor.submit(() -> db.runInTransaction(() -> {
                db.getOpenHelper().getWritableDatabase().execSQL("DELETE FROM global_shifts");
                db.getOpenHelper().getWritableDatabase().execSQL("DELETE FROM shifts");
            })).get();
            dbExecutor.shutdown();
        }
    }
}
