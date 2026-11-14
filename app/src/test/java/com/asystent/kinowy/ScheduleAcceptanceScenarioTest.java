package com.asystent.kinowy;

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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Zestaw testów akceptacyjnych obejmujących izolację źródeł importu,
 * walidację niepoprawnych zakresów godzinowych, rozpoznawanie ekipy oraz reguły BHP.
 */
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
}
