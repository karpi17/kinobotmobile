package com.asystent.kinowy.network;

import com.asystent.kinowy.models.GlobalShift;
import com.asystent.kinowy.models.Shift;
import com.asystent.kinowy.parsers.AutoDetectExcelParser;
import com.asystent.kinowy.parsers.ScheduleParseOptions;
import com.asystent.kinowy.parsers.ScheduleParseResult;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CreationHelper;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class ExcelParsingServiceTest {

    private static void setDateCell(Row row, int col, LocalDate date, CellStyle style) {
        Cell cell = row.createCell(col);
        cell.setCellValue(Date.from(date.atStartOfDay(ZoneId.systemDefault()).toInstant()));
        cell.setCellStyle(style);
    }

    private static void setTimeCell(Row row, int col, double excelTime, CellStyle style) {
        Cell cell = row.createCell(col);
        cell.setCellValue(excelTime);
        cell.setCellStyle(style);
    }

    private static void writeWeekBannerAndHeader(
            Sheet sheet, int bannerRowIdx, int headerRowIdx, LocalDate startDate,
            CellStyle bannerDateStyle, CellStyle headerDateStyle) {
        Row banner = sheet.createRow(bannerRowIdx);
        banner.createCell(1).setCellValue("CC Elbląg");
        banner.createCell(6).setCellValue("Grafik ważny w dniach :");
        // Kolumny L (11) i O (14) zawierają daty graniczne tygodnia — NIE mogą być mylone z wierszem nagłówka!
        setDateCell(banner, 11, startDate, bannerDateStyle);
        banner.createCell(13).setCellValue("-");
        setDateCell(banner, 14, startDate.plusDays(6), bannerDateStyle);

        Row header = sheet.createRow(headerRowIdx);
        header.createCell(0).setCellValue("lp.");
        header.createCell(1).setCellValue("Nazwisko i Imię");
        for (int i = 0; i < 7; i++) {
            setDateCell(header, 2 + i * 3, startDate.plusDays(i), headerDateStyle);
        }

        Row days = sheet.createRow(headerRowIdx + 1);
        String[] dayNames = {"piątek", "sobota", "niedziela", "poniedziałek", "wtorek", "środa", "czwartek"};
        for (int i = 0; i < 7; i++) {
            days.createCell(2 + i * 3).setCellValue(dayNames[i]);
        }
    }

    private static byte[] buildThreeWeekStackedWorkbook() throws Exception {
        try (Workbook wb = new XSSFWorkbook()) {
            CreationHelper ch = wb.getCreationHelper();
            CellStyle headerDateStyle = wb.createCellStyle();
            headerDateStyle.setDataFormat(ch.createDataFormat().getFormat("d.mmm.yyyy"));
            CellStyle bannerDateStyle = wb.createCellStyle();
            bannerDateStyle.setDataFormat(ch.createDataFormat().getFormat("dd/mm/yy"));
            CellStyle timeStyle = wb.createCellStyle();
            timeStyle.setDataFormat(ch.createDataFormat().getFormat("h:mm"));

            Sheet sheet = wb.createSheet("ALL");

            // Blok 1: 18.XII.2026 – 24.XII.2026 (wiersz nagłówka = 3, dane = 5..7)
            writeWeekBannerAndHeader(sheet, 1, 3, LocalDate.of(2026, 12, 18), bannerDateStyle, headerDateStyle);

            Row b1Alina = sheet.createRow(5);
            b1Alina.createCell(0).setCellValue(1);
            b1Alina.createCell(1).setCellValue("Alina M.");
            b1Alina.createCell(2).setCellValue("BAR");
            setTimeCell(b1Alina, 3, 20.0 / 24.0, timeStyle);      // 20:00
            setTimeCell(b1Alina, 4, 1.0 + 4.0 / 24.0, timeStyle); // 04:00 (next day)
            b1Alina.createCell(5).setCellValue("BAR/OW");
            setTimeCell(b1Alina, 6, 13.0 / 24.0, timeStyle);      // 13:00
            setTimeCell(b1Alina, 7, 23.0 / 24.0, timeStyle);      // 23:00

            Row b1JuliaBa = sheet.createRow(6);
            b1JuliaBa.createCell(0).setCellValue(2);
            b1JuliaBa.createCell(1).setCellValue("Julia Ba.");
            b1JuliaBa.createCell(2).setCellValue("BAR/OW");
            setTimeCell(b1JuliaBa, 3, 15.0 / 24.0, timeStyle);
            setTimeCell(b1JuliaBa, 4, 22.0 / 24.0, timeStyle);
            // 19.XII.2026: Julia Ba. ma WOLNE!

            Row b1Sara = sheet.createRow(7);
            b1Sara.createCell(0).setCellValue(3);
            b1Sara.createCell(1).setCellValue("Sara R.");
            b1Sara.createCell(2).setCellValue("Maraton");
            setTimeCell(b1Sara, 3, 21.0 / 24.0, timeStyle);
            setTimeCell(b1Sara, 4, 1.25, timeStyle); // 06:00 (next day)

            // Blok 2: 25.XII.2026 – 31.XII.2026 (wiersz nagłówka = 28, dane = 30..31)
            writeWeekBannerAndHeader(sheet, 26, 28, LocalDate.of(2026, 12, 25), bannerDateStyle, headerDateStyle);

            Row b2Alina = sheet.createRow(30);
            b2Alina.createCell(0).setCellValue(1);
            b2Alina.createCell(1).setCellValue("Alina M.");
            b2Alina.createCell(2).setCellValue("BAR/OW");
            setTimeCell(b2Alina, 3, 16.0 / 24.0, timeStyle);
            setTimeCell(b2Alina, 4, 1.0, timeStyle); // 00:00
            b2Alina.createCell(5).setCellValue("BAR/OW");
            setTimeCell(b2Alina, 6, 15.75 / 24.0, timeStyle); // 15:45
            setTimeCell(b2Alina, 7, 1.0, timeStyle);          // 00:00

            Row b2JuliaBa = sheet.createRow(31);
            b2JuliaBa.createCell(0).setCellValue(2);
            b2JuliaBa.createCell(1).setCellValue("Julia Ba.");
            // 26.XII.2026: Julia Ba. pracuje 09:00-18:00 — NIE może nadpisać wolnego 19.XII!
            b2JuliaBa.createCell(5).setCellValue("BAR");
            setTimeCell(b2JuliaBa, 6, 9.0 / 24.0, timeStyle);
            setTimeCell(b2JuliaBa, 7, 18.0 / 24.0, timeStyle);

            // Legenda pomiędzy blokami (wiersze 50..55)
            Row legend = sheet.createRow(51);
            legend.createCell(1).setCellValue("SZKOLENIE");
            legend.createCell(2).setCellValue("Szk");

            // Blok 3: 01.I.2027 – 07.I.2027 (przełom roku! wiersz nagłówka = 65, dane = 67..68)
            writeWeekBannerAndHeader(sheet, 63, 65, LocalDate.of(2027, 1, 1), bannerDateStyle, headerDateStyle);

            Row b3Alina = sheet.createRow(67);
            b3Alina.createCell(0).setCellValue(1);
            b3Alina.createCell(1).setCellValue("Alina M.");
            b3Alina.createCell(2).setCellValue("BAR");
            setTimeCell(b3Alina, 3, 15.0 / 24.0, timeStyle);
            setTimeCell(b3Alina, 4, 1.0, timeStyle); // 00:00
            b3Alina.createCell(5).setCellValue("OW");
            setTimeCell(b3Alina, 6, 17.0 / 24.0, timeStyle);
            setTimeCell(b3Alina, 7, 1.0 + 1.0 / 24.0, timeStyle); // 01:00

            Row b3JuliaBa = sheet.createRow(68);
            b3JuliaBa.createCell(0).setCellValue(2);
            b3JuliaBa.createCell(1).setCellValue("Julia Ba.");
            // Wszystkie dni puste w bloku 3

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            return out.toByteArray();
        }
    }

    @Test
    public void parseFullSchedule_stackedThreeWeeksInSingleSheet_preservesAllDatesWithoutOverwriting() throws Exception {
        byte[] xlsx = buildThreeWeekStackedWorkbook();
        AutoDetectExcelParser parser = new AutoDetectExcelParser();
        ScheduleParseResult result = parser.parse(
                new ByteArrayInputStream(xlsx),
                new ScheduleParseOptions("Kacper", "Team Leader", 2026, false)
        );

        assertNotNull(result);
        assertEquals(GlobalShift.SOURCE_EXCEL_STAFF, result.getSourceType());
        assertEquals("EXCEL_STAFF:2026-12..2027-01", result.getSourceId());
        assertEquals(21, result.getAllDates().size());
        assertEquals("2026-12-18", result.getAllDates().get(0));
        assertEquals("2027-01-07", result.getAllDates().get(20));

        // Indeksuj globalne zmiany po name|date
        Map<String, GlobalShift> byKey = new HashMap<>();
        for (GlobalShift gs : result.getAllGlobalShifts()) {
            byKey.put(gs.getName() + "|" + gs.getDate(), gs);
        }

        // Blok 1 (18-19.XII) nie został nadpisany przez blok 2 ani blok 3!
        GlobalShift alina18 = byKey.get("Alina M|2026-12-18");
        assertNotNull(alina18);
        assertEquals("20:00", alina18.getStartTime());
        assertEquals("04:00", alina18.getEndTime());
        assertEquals("EXCEL_STAFF:2026-12", alina18.getSourceId());

        GlobalShift alina19 = byKey.get("Alina M|2026-12-19");
        assertNotNull(alina19);
        assertEquals("13:00", alina19.getStartTime());
        assertEquals("23:00", alina19.getEndTime());
        assertEquals("BAR", alina19.getCategory());

        // Julia Ba. ma wolne 19.XII — jej zmiana z 26.XII NIE może wpaść na 19.XII!
        assertNull(byKey.get("Julia Ba|2026-12-19"));
        GlobalShift juliaBa26 = byKey.get("Julia Ba|2026-12-26");
        assertNotNull(juliaBa26);
        assertEquals("09:00", juliaBa26.getStartTime());
        assertEquals("18:00", juliaBa26.getEndTime());

        // Sara R. Maraton 21:00–06:00 (Excel time 1.25)
        GlobalShift sara18 = byKey.get("Sara R|2026-12-18");
        assertNotNull(sara18);
        assertEquals("21:00", sara18.getStartTime());
        assertEquals("06:00", sara18.getEndTime());

        // Blok 2 (25-26.XII) pod właściwymi datami
        GlobalShift alina25 = byKey.get("Alina M|2026-12-25");
        assertNotNull(alina25);
        assertEquals("16:00", alina25.getStartTime());
        assertEquals("00:00", alina25.getEndTime());

        GlobalShift alina26 = byKey.get("Alina M|2026-12-26");
        assertNotNull(alina26);
        assertEquals("15:45", alina26.getStartTime());
        assertEquals("00:00", alina26.getEndTime());

        // Blok 3 (01-02.I.2027) z poprawnym rokiem 2027 i sourceId 2027-01
        GlobalShift alinaJan1 = byKey.get("Alina M|2027-01-01");
        assertNotNull(alinaJan1);
        assertEquals("15:00", alinaJan1.getStartTime());
        assertEquals("00:00", alinaJan1.getEndTime());
        assertEquals("EXCEL_STAFF:2027-01", alinaJan1.getSourceId());

        GlobalShift alinaJan2 = byKey.get("Alina M|2027-01-02");
        assertNotNull(alinaJan2);
        assertEquals("17:00", alinaJan2.getStartTime());
        assertEquals("01:00", alinaJan2.getEndTime());
        assertEquals("OW", alinaJan2.getCategory());
        assertEquals("EXCEL_STAFF:2027-01", alinaJan2.getSourceId());

        // Legenda nie stworzyła fałszywego pracownika
        assertFalse(result.getFoundNames().contains("SZKOLENIE"));
    }

    @Test
    public void parseFullSchedule_multiSheetDifferentWeeks_doesNotOverwriteSheetOneDates() throws Exception {
        byte[] xlsx;
        try (Workbook wb = new XSSFWorkbook()) {
            // Arkusz 1: Tydzień 1 (daty jako stringi z rzymskimi miesiącami)
            Sheet s1 = wb.createSheet("Tydzien1");
            Row h1 = s1.createRow(3);
            h1.createCell(0).setCellValue("lp.");
            h1.createCell(1).setCellValue("Nazwisko i Imię");
            h1.createCell(2).setCellValue("18.XII.2026");
            h1.createCell(5).setCellValue("19.XII.2026");
            Row e1 = s1.createRow(5);
            e1.createCell(0).setCellValue(1);
            e1.createCell(1).setCellValue("Adrian K.");
            e1.createCell(2).setCellValue("OW");
            e1.createCell(3).setCellValue("9:00");
            e1.createCell(4).setCellValue("17:00");

            // Arkusz 2: Tydzień 2 (kolejny tydzień, niezależny nagłówek dat)
            Sheet s2 = wb.createSheet("Tydzien2");
            Row h2 = s2.createRow(3);
            h2.createCell(0).setCellValue("lp.");
            h2.createCell(1).setCellValue("Nazwisko i Imię");
            h2.createCell(2).setCellValue("1.I.2027");
            h2.createCell(5).setCellValue("2.I.2027");
            Row e2 = s2.createRow(5);
            e2.createCell(0).setCellValue(1);
            e2.createCell(1).setCellValue("Adrian K.");
            e2.createCell(2).setCellValue("BAR");
            e2.createCell(3).setCellValue("17:00");
            e2.createCell(4).setCellValue("1:00");

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            xlsx = out.toByteArray();
        }

        ExcelParsingService service = new ExcelParsingService();
        ExcelParsingService.ParseResult res = service.parseFullSchedule(new ByteArrayInputStream(xlsx));
        assertNotNull(res);
        assertEquals(4, res.getAllDates().size());
        assertTrue(res.getAllDates().contains("2026-12-18"));
        assertTrue(res.getAllDates().contains("2027-01-01"));

        List<Shift> adrianShifts = res.getScheduleByName().get("Adrian K.");
        assertNotNull(adrianShifts);
        assertEquals(2, adrianShifts.size());
        assertEquals("2026-12-18", adrianShifts.get(0).getDate());
        assertEquals("09:00", adrianShifts.get(0).getStartTime());
        assertEquals("17:00", adrianShifts.get(0).getEndTime());
        assertEquals("2027-01-01", adrianShifts.get(1).getDate());
        assertEquals("17:00", adrianShifts.get(1).getStartTime());
        assertEquals("01:00", adrianShifts.get(1).getEndTime());
    }
}
