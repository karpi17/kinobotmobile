package com.asystent.kinowy.network;

import android.util.Log;

import com.asystent.kinowy.models.GlobalShift;
import com.asystent.kinowy.models.Shift;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.InputStream;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Serwis parsujący pliki .xlsx z grafikami pracy kina.
 * <p>
 * Logika oparta na referencyjnej implementacji w Pythonie (bot.py — parse_schedule / calculate_hours).
 * Korzysta z Apache POI do odczytu plików Excel.
 *
 * <h3>Struktura pliku .xlsx:</h3>
 * <ul>
 *   <li><b>Wiersz 3</b> (0-indexed): daty w kolumnach 2, 5, 8, 11, 14, 17, 20 (co 3 kolumny, 7 dni)</li>
 *   <li><b>Wiersz 4</b>: nazwy dni tygodnia</li>
 *   <li><b>Wiersz 5+</b>: dane pracowników — kol[0]=lp, kol[1]=imię i nazwisko</li>
 *   <li>Dla każdego dnia: kol[base]=typ zmiany, kol[base+1]=start, kol[base+2]=koniec</li>
 * </ul>
 */
import com.asystent.kinowy.parsers.ParserWarning;
import com.asystent.kinowy.parsers.ScheduleParseOptions;
import com.asystent.kinowy.parsers.ScheduleParseResult;
import com.asystent.kinowy.parsers.ScheduleParser;

/**
 * Serwis parsujący pliki .xlsx z grafikami pracy kina.
 * Implementuje uniwersalny interfejs {@link ScheduleParser}.
 */
public class ExcelParsingService implements ScheduleParser {

    private static final String TAG = "ExcelParsingService";

    /** Indeks wiersza z datami (0-indexed) */
    private static final int ROW_DATES_IDX = 3;

    /** Pierwszy wiersz z danymi pracowników (0-indexed) */
    private static final int ROW_DATA_START = 5;

    /** Pierwsza kolumna z danymi dni */
    private static final int FIRST_DAY_COL = 2;

    /** Krok między kolumnami dni (typ, start, koniec) */
    private static final int DAY_COL_STEP = 3;

    /** Liczba dni w grafiku tygodniowym */
    private static final int DAYS_COUNT = 7;

    /** Przedział godzin uznawanych za "zamek" (nocna zmiana) */
    private static final LocalTime CLOSING_WINDOW_START = LocalTime.of(0, 0);
    private static final LocalTime CLOSING_WINDOW_END   = LocalTime.of(5, 0);

    /** Skróty nazw zmian (odpowiednik SKROTY_NAZW z Pythona) */
    private static final Map<String, String> SKROTY_NAZW = new HashMap<>();
    static {
        SKROTY_NAZW.put("BAR/OW", "BAR+");
        SKROTY_NAZW.put("SP + bar", "SP+");
        SKROTY_NAZW.put("OBSŁUGA", "OBS");
    }

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");
    private static final Pattern ISO_DATE_PATTERN = Pattern.compile("^(\\d{4})-(\\d{1,2})-(\\d{1,2})$");
    private static final Pattern DMY_DATE_PATTERN = Pattern.compile("^(\\d{1,2})[./-](\\d{1,2})[./-](\\d{4})$");
    private static final Pattern ROMAN_DATE_PATTERN = Pattern.compile("^(\\d{1,2})\\.([IVXLCDM]+)\\.(\\d{4})$", Pattern.CASE_INSENSITIVE);
    private static final Pattern TIME_TEXT_PATTERN = Pattern.compile("^(\\d{1,2}):(\\d{2})(?::\\d{2})?$");

    // ─── Implementacja ScheduleParser ────────────────────────────────────

    @Override
    public boolean supports(String mimeType) {
        if (mimeType == null) return false;
        String lower = mimeType.toLowerCase();
        return lower.contains("spreadsheet") || lower.contains("excel")
                || lower.contains("xlsx") || lower.contains("xls");
    }

    @Override
    public ScheduleParseResult parse(InputStream inputStream, ScheduleParseOptions options) throws Exception {
        ParseResult legacyResult = parseFullSchedule(inputStream);
        if (legacyResult == null) {
            List<ParserWarning> warnings = new ArrayList<>();
            warnings.add(new ParserWarning(ParserWarning.Type.LOW_CONFIDENCE, "Nie udało się sparsować pliku Excel."));
            return new ScheduleParseResult(null, null, null, null, warnings, 0.0f, "Excel");
        }

        String sourceId = "EXCEL_STAFF";
        if (legacyResult.getAllDates() != null && !legacyResult.getAllDates().isEmpty()) {
            String firstDate = legacyResult.getAllDates().get(0);
            String lastDate = legacyResult.getAllDates().get(legacyResult.getAllDates().size() - 1);
            if (firstDate != null && firstDate.length() >= 7) {
                String firstMonth = firstDate.substring(0, 7);
                String lastMonth = (lastDate != null && lastDate.length() >= 7) ? lastDate.substring(0, 7) : firstMonth;
                sourceId = firstMonth.equals(lastMonth)
                        ? "EXCEL_STAFF:" + firstMonth
                        : "EXCEL_STAFF:" + firstMonth + ".." + lastMonth;
            }
        }

        List<GlobalShift> globalShifts = generateGlobalShifts(legacyResult);
        List<ParserWarning> warnings = new ArrayList<>();
        float confidence = 0.95f;

        ScheduleParseResult unifiedResult = new ScheduleParseResult(
                legacyResult.getScheduleByName(),
                legacyResult.getAllDates(),
                getFormattedEmployeeNames(legacyResult),
                globalShifts,
                warnings,
                confidence,
                "Grafik Excel (.xlsx)"
        );
        unifiedResult.setSourceType(GlobalShift.SOURCE_EXCEL_STAFF);
        unifiedResult.setSourceId(sourceId);

        if (options != null && options.getTargetUserName() != null && !options.getTargetUserName().isEmpty()) {
            List<Shift> userShifts = parseScheduleFromParsedResult(legacyResult, options.getTargetUserName());
            if (!userShifts.isEmpty()) {
                unifiedResult.setTargetUserShifts(userShifts);
            } else {
                // Tryb obserwatora: imię użytkownika nie istnieje w tym grafiku.
                // Zamiast pustego wyniku, zwróć wszystkich jako "ekipę" bez wyróżnionego użytkownika.
                Log.w(TAG, "Tryb obserwatora: brak imienia '" + options.getTargetUserName() + "' w starym grafiku. Wyświetlam ekipy wszystkich pracowników.");
                // targetUserShifts pozostaje null - ImportPreviewFragment powinien wyświetlić wszystkich pracowników
            }
        }

        Log.d(TAG, "============ PODSUMOWANIE PARSOWANIA EXCEL (STARY FORMAT) ============");
        List<String> names = legacyResult.getFoundNames();
        Log.d(TAG, "Wykryte osoby (" + (names != null ? names.size() : 0) + "): " + (names != null ? names.toString() : "brak"));
        List<Shift> userShifts = unifiedResult.getTargetUserShifts();
        int shiftCount = userShifts != null ? userShifts.size() : 0;
        Log.d(TAG, "Zmiany użytkownika '" + options.getTargetUserName() + "': " + shiftCount);
        if (userShifts != null) {
            for (int i = 0; i < userShifts.size(); i++) {
                Shift s = userShifts.get(i);
                String ekipa = s.getClosingCrew() != null ? s.getClosingCrew() : "Brak danych";
                Log.d(TAG, "  " + (i + 1) + ". " + s.getDate() + " " + s.getStartTime() + "-" + s.getEndTime() + " (" + s.getCategory() + ") | Ekipa: " + ekipa);
            }
        }
        Log.d(TAG, "======================================================================");

        return unifiedResult;
    }

    // ─── Publiczne API ───────────────────────────────────────────────────

    /**
     * Wynik parsowania grafiku. Zawiera mapę pracownik → lista zmian
     * oraz listę wszystkich dat.
     */
    public static class ParseResult {
        private final Map<String, List<Shift>> scheduleByName;
        private final List<String> allDates;
        private final List<String> foundNames;

        public ParseResult(Map<String, List<Shift>> scheduleByName,
                           List<String> allDates,
                           List<String> foundNames) {
            this.scheduleByName = scheduleByName;
            this.allDates = allDates;
            this.foundNames = foundNames;
        }

        public Map<String, List<Shift>> getScheduleByName() { return scheduleByName; }
        public List<String> getAllDates() { return allDates; }
        public List<String> getFoundNames() { return foundNames; }
    }

    /**
     * Parsuje plik .xlsx i zwraca zmiany dla podanego pracownika.
     * <p>
     * Po wyodrębnieniu zmian użytkownika, uruchamia algorytm zamków:
     * oznacza nocne zmiany (isClosingShift) i wyciąga ekipę zamykającą (closingCrew).
     *
     * @param excelFileStream strumień z plikiem .xlsx
     * @param targetUserName  imię i nazwisko pracownika (case-insensitive, z/bez kropki)
     * @return lista obiektów {@link Shift} dla danego pracownika, posortowana wg daty
     */
    public List<Shift> parseSchedule(InputStream excelFileStream, String targetUserName) {
        ParseResult result = parseFullSchedule(excelFileStream);
        return parseScheduleFromParsedResult(result, targetUserName);
    }

    public List<Shift> parseScheduleFromParsedResult(ParseResult result, String targetUserName) {
        if (result == null || result.scheduleByName == null) return new ArrayList<>();

        // Szukamy pracownika (case-insensitive, ignorujemy kropki)
        String targetNorm = normalize(targetUserName);
        String matchedName = null;
        for (String name : result.scheduleByName.keySet()) {
            if (normalize(name).equals(targetNorm)) {
                matchedName = name;
                break;
            }
        }

        if (matchedName == null) {
            Log.w(TAG, "Nie znaleziono pracownika: " + targetUserName);
            return new ArrayList<>();
        }

        List<Shift> userShifts = result.scheduleByName.get(matchedName);
        if (userShifts == null) return new ArrayList<>();

        // ═════════════════════════════════════════════════════════════
        // ALGORYTM ZAMKÓW — oznaczanie nocnych zmian i ekipy zamykającej
        // ═════════════════════════════════════════════════════════════
        for (Shift shift : userShifts) {
            if (isClosingTime(shift.getEndTime())) {
                shift.setClosingShift(true);
                String crew = findClosingCrew(result, matchedName, shift);
                if (crew != null && !crew.isEmpty()) {
                    shift.setClosingCrew(crew);
                }
            }
        }

        return userShifts;
    }

    /**
     * Parsuje plik .xlsx i zwraca pełny wynik (wszyscy pracownicy).
     *
     * @param excelFileStream strumień z plikiem .xlsx
     * @return {@link ParseResult} lub {@code null} w przypadku błędu
     */
    public ParseResult parseFullSchedule(InputStream excelFileStream) {
        Map<String, List<Shift>> scheduleByName = new LinkedHashMap<>();
        Set<String> allDatesSet = new LinkedHashSet<>();
        List<String> foundNames = new ArrayList<>();

        try (Workbook workbook = new XSSFWorkbook(excelFileStream)) {

            // Opcjonalny fallback tylko dla arkuszy bez żadnego własnego wiersza nagłówków dat
            Map<Integer, String> fallbackColToDate = new LinkedHashMap<>();

            for (int s = 0; s < workbook.getNumberOfSheets(); s++) {
                Sheet sheet = workbook.getSheetAt(s);
                if (sheet.getPhysicalNumberOfRows() < 2) continue;

                // Skanujemy arkusz od góry do dołu, obsługując wiele bloków tygodniowych ułożonych pionowo
                Map<Integer, String> activeColToDate = null;

                for (int rowIdx = 0; rowIdx <= sheet.getLastRowNum(); rowIdx++) {
                    Row row = sheet.getRow(rowIdx);
                    if (row == null) continue;

                    Map<Integer, String> headerDates = readDateHeadersFromRow(row);
                    if (isDateHeaderRow(row, headerDates)) {
                        activeColToDate = headerDates;
                        allDatesSet.addAll(headerDates.values());
                        if (fallbackColToDate.isEmpty()) {
                            fallbackColToDate = headerDates;
                        }
                        continue;
                    }

                    if (activeColToDate == null) {
                        if (rowIdx >= ROW_DATA_START && !fallbackColToDate.isEmpty()) {
                            activeColToDate = fallbackColToDate;
                        } else {
                            continue;
                        }
                    }

                    // Kolumna 0 = lp (musi być liczbą całkowitą)
                    String lpStr = getCellString(row, 0).trim();
                    if (lpStr.isEmpty() || !isIntegerString(lpStr)) continue;

                    // Kolumna 1 = nazwisko i imię
                    String name = getCellString(row, 1).trim();
                    if (name.isEmpty()) continue;

                    if (!foundNames.contains(name)) foundNames.add(name);
                    if (!scheduleByName.containsKey(name)) {
                        scheduleByName.put(name, new ArrayList<>());
                    }

                    // Dla każdego dnia aktywnego bloku parsuj (typ, start, koniec)
                    for (Map.Entry<Integer, String> dateEntry : activeColToDate.entrySet()) {
                        int colIdx = dateEntry.getKey();
                        String dateStr = dateEntry.getValue();

                        Shift shift = parseShiftFromRow(row, colIdx, dateStr);
                        if (shift != null) {
                            List<Shift> existingShifts = scheduleByName.get(name);
                            addOrReplace(existingShifts, shift);
                        }
                    }
                }
            }

            for (List<Shift> empShifts : scheduleByName.values()) {
                empShifts.sort(Comparator.comparing(Shift::getDate, Comparator.nullsLast(String::compareTo)));
            }

        } catch (Exception e) {
            Log.e(TAG, "Błąd parsowania pliku Excel", e);
            return null;
        }

        List<String> allDates = new ArrayList<>(allDatesSet);
        allDates.sort(String::compareTo);

        return new ParseResult(scheduleByName, allDates, foundNames);
    }

    // ─── Algorytm Zamków ────────────────────────────────────────────────

    /**
     * Sprawdza, czy godzina zakończenia zmiany wpada w "okno zamkowe" (00:00–05:00).
     *
     * @param endTime godzina zakończenia w formacie "HH:mm"
     * @return true jeśli to zmiana zamykająca (nocna)
     */
    private boolean isClosingTime(String endTime) {
        if (endTime == null || endTime.isEmpty()) return false;
        try {
            LocalTime end = LocalTime.parse(endTime, TIME_FMT);
            // 00:00 to midnight (LocalTime.MIDNIGHT), 05:00 to granica
            // Warunek: end >= 00:00 AND end <= 05:00
            // LocalTime.MIDNIGHT (00:00) jest mniejsze niż 05:00, więc:
            return !end.isAfter(CLOSING_WINDOW_END); // 00:00–05:00 włącznie
        } catch (Exception e) {
            Log.w(TAG, "Nie można sparsować godziny zamka: " + endTime, e);
            return false;
        }
    }

    /**
     * Szuka ekipy zamykającej — innych pracowników, których zmiana tego samego
     * dnia RÓWNIEŻ kończy się w oknie 00:00–05:00.
     *
     * @param result     pełny wynik parsowania (wszyscy pracownicy)
     * @param targetName imię użytkownika (do pominięcia)
     * @param userShift  zmiana użytkownika oznaczona jako zamek
     * @return ciąg imion rozdzielonych przecinkami, lub null
     */
    private String findClosingCrew(ParseResult result, String targetName, Shift userShift) {
        List<String> crewNames = new ArrayList<>();
        String shiftDate = userShift.getDate();

        for (Map.Entry<String, List<Shift>> entry : result.getScheduleByName().entrySet()) {
            String otherName = entry.getKey();

            // Pomiń samego użytkownika
            if (otherName.equals(targetName)) continue;

            // Szukaj zmiany tego pracownika w tym samym dniu
            for (Shift otherShift : entry.getValue()) {
                if (shiftDate.equals(otherShift.getDate())) {
                    // Czy ta osoba też kończy w oknie zamkowym?
                    if (isClosingTime(otherShift.getEndTime())) {
                        // Wyciągnij samo imię (bez nazwiska) do czytelniejszego wyświetlenia
                        String shortName = extractShortName(otherName);
                        crewNames.add(shortName);
                    }
                    break; // Jedna zmiana na dzień na osobę
                }
            }
        }

        if (crewNames.isEmpty()) return null;
        return String.join(", ", crewNames);
    }

    /**
     * Zwraca skróconą formę imienia z grafiku.
     * Format kinowy: "Kacper W.", "Aleksandra G." — zwracamy cały string,
     * bo jest już wystarczająco krótki i jednoznaczny.
     */
    private String extractShortName(String fullName) {
        if (fullName == null || fullName.isEmpty()) return fullName;
        return fullName.trim();
    }

    // ─── Parsowanie nagłówków dat ────────────────────────────────────────

    /**
     * Odczytuje daty z podanego wiersza (kolumny 2, 5, 8, 11, 14, 17, 20).
     */
    private Map<Integer, String> readDateHeadersFromRow(Row dateRow) {
        Map<Integer, String> colToDate = new LinkedHashMap<>();
        if (dateRow == null) return colToDate;

        int currentCol = FIRST_DAY_COL;
        for (int i = 0; i < DAYS_COUNT; i++) {
            if (currentCol >= dateRow.getLastCellNum()) break;

            Cell cell = dateRow.getCell(currentCol);
            if (cell != null) {
                String dateStr = extractDateFromCell(cell);
                if (dateStr != null && !dateStr.isEmpty()) {
                    colToDate.put(currentCol, dateStr);
                }
            }
            currentCol += DAY_COL_STEP;
        }

        return colToDate;
    }

    /**
     * Sprawdza, czy wiersz jest właściwym wierszem nagłówka dat bloku tygodniowego
     * (odrzuca m.in. wiersze banera "Grafik ważny w dniach" z formułami w L/O bez daty w kolumnie C
     * oraz wiersze pracowników zaczynające się od numeru lp).
     */
    private boolean isDateHeaderRow(Row row, Map<Integer, String> headerDates) {
        if (row == null || headerDates == null || headerDates.isEmpty()) return false;
        String lpStr = getCellString(row, 0).trim();
        if (!lpStr.isEmpty() && isIntegerString(lpStr)) return false;
        if (!headerDates.containsKey(FIRST_DAY_COL)) return false;
        return headerDates.size() >= 2 || row.getRowNum() == ROW_DATES_IDX;
    }

    private boolean isIntegerString(String str) {
        if (str == null || str.isEmpty()) return false;
        for (int i = 0; i < str.length(); i++) {
            if (!Character.isDigit(str.charAt(i))) return false;
        }
        return true;
    }

    /**
     * Wyciąga datę z komórki jako String w formacie yyyy-MM-dd.
     * Komórka może być typem DATE (Excel datetime), FORMULA lub STRING z poprawną datą.
     */
    private String extractDateFromCell(Cell cell) {
        if (cell == null) return null;

        try {
            CellType effectiveType = cell.getCellType();
            if (effectiveType == CellType.FORMULA) {
                effectiveType = cell.getCachedFormulaResultType();
            }

            if (effectiveType == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
                LocalDateTime ldt = DateUtil.getLocalDateTime(cell.getNumericCellValue());
                if (ldt == null) return null;
                LocalDate ld = ldt.toLocalDate();
                // Odrzuć czyste komórki czasu (1899-12-31 / 1900-01-01)
                if (ld.getYear() < 2000 || ld.getYear() > 2100) return null;
                return ld.format(DATE_FMT);
            } else if (effectiveType == CellType.STRING) {
                String raw = cell.getStringCellValue();
                if (raw == null) return null;
                String val = raw.trim().split("\\s+")[0];
                if (val.isEmpty() || val.equalsIgnoreCase("nan")) return null;
                return parseStrictDateString(val);
            }
        } catch (Exception e) {
            Log.w(TAG, "Nie można odczytać daty z komórki: " + cell, e);
        }
        return null;
    }

    private String parseStrictDateString(String val) {
        try {
            Matcher iso = ISO_DATE_PATTERN.matcher(val);
            if (iso.matches()) {
                int y = Integer.parseInt(iso.group(1));
                int m = Integer.parseInt(iso.group(2));
                int d = Integer.parseInt(iso.group(3));
                if (y < 2000 || y > 2100) return null;
                return LocalDate.of(y, m, d).format(DATE_FMT);
            }
            Matcher dmy = DMY_DATE_PATTERN.matcher(val);
            if (dmy.matches()) {
                int d = Integer.parseInt(dmy.group(1));
                int m = Integer.parseInt(dmy.group(2));
                int y = Integer.parseInt(dmy.group(3));
                if (y < 2000 || y > 2100) return null;
                return LocalDate.of(y, m, d).format(DATE_FMT);
            }
            Matcher roman = ROMAN_DATE_PATTERN.matcher(val);
            if (roman.matches()) {
                int d = Integer.parseInt(roman.group(1));
                int m = romanMonthToInt(roman.group(2));
                int y = Integer.parseInt(roman.group(3));
                if (m < 1 || m > 12 || y < 2000 || y > 2100) return null;
                return LocalDate.of(y, m, d).format(DATE_FMT);
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    private int romanMonthToInt(String roman) {
        if (roman == null) return -1;
        switch (roman.toUpperCase(Locale.ROOT)) {
            case "I": return 1;
            case "II": return 2;
            case "III": return 3;
            case "IV": return 4;
            case "V": return 5;
            case "VI": return 6;
            case "VII": return 7;
            case "VIII": return 8;
            case "IX": return 9;
            case "X": return 10;
            case "XI": return 11;
            case "XII": return 12;
            default: return -1;
        }
    }

    // ─── Parsowanie zmiany z wiersza ─────────────────────────────────────

    /**
     * Parsuje pojedynczą zmianę z wiersza dla danej daty.
     *
     * @param row     wiersz Excel
     * @param colIdx  kolumna bazowa (typ zmiany)
     * @param dateStr data zmiany (yyyy-MM-dd)
     * @return obiekt Shift lub null jeśli brak danych
     */
    private Shift parseShiftFromRow(Row row, int colIdx, String dateStr) {
        // col[colIdx]   = typ zmiany (BAR, OW, SP, BAR/OW...)
        // col[colIdx+1] = godzina startu
        // col[colIdx+2] = godzina końca
        String typ = getCellString(row, colIdx).trim();
        LocalTime startTime = extractTimeFromCell(row, colIdx + 1);
        LocalTime endTime = extractTimeFromCell(row, colIdx + 2);

        // Pomijamy puste komórki
        if (typ.isEmpty() && startTime == null) return null;

        // Budowanie opisu (odpowiednik Pythonowego `desc`)
        String startStr = startTime != null ? startTime.format(TIME_FMT) : "";
        String endStr = endTime != null ? endTime.format(TIME_FMT) : "";

        StringBuilder desc = new StringBuilder(typ);
        if (!startStr.isEmpty()) {
            desc.append(" (").append(startStr);
            if (!endStr.isEmpty()) desc.append("-").append(endStr);
            desc.append(")");
        }

        // Kategoryzacja zmian
        String category = "UNKNOWN";
        String typUpper = typ.trim().toUpperCase();
        if (typUpper.matches(".*\\bBAR\\b.*") || typUpper.matches(".*\\bMARATON\\b.*")) {
            category = "BAR";
        } else if (typUpper.matches(".*\\bOW\\b.*") || typUpper.matches(".*\\bSP\\b.*") || typUpper.matches(".*\\bTEL\\b.*")) {
            category = "OW";
        }

        // Utwórz Shift (godziny obliczane na żądanie przez calculateHours())
        // confirmed = false (do potwierdzenia przez użytkownika)
        Shift shift = new Shift(dateStr, startStr, endStr, desc.toString(), false, false, category);
        shift.setSourceType(GlobalShift.SOURCE_EXCEL_STAFF);
        if (dateStr != null && dateStr.length() >= 7) {
            shift.setSourceId("EXCEL_STAFF:" + dateStr.substring(0, 7));
        } else {
            shift.setSourceId("EXCEL_STAFF");
        }
        return shift;
    }

    /**
     * Wyciąga godzinę (LocalTime) z komórki Excel.
     * Komórka może być typem TIME, DATETIME, STRING lub liczbą (ułamek dnia).
     */
    private LocalTime extractTimeFromCell(Row row, int colIdx) {
        if (row == null) return null;
        Cell cell = row.getCell(colIdx);
        if (cell == null) return null;

        try {
            CellType effectiveType = cell.getCellType();
            if (effectiveType == CellType.FORMULA) {
                effectiveType = cell.getCachedFormulaResultType();
            }

            if (effectiveType == CellType.NUMERIC) {
                double val = cell.getNumericCellValue();
                if (val >= 0 && (DateUtil.isCellDateFormatted(cell) || val <= 2.0)) {
                    double frac = val - Math.floor(val);
                    int totalMinutes = ((int) Math.round(frac * 24 * 60)) % (24 * 60);
                    return LocalTime.of(totalMinutes / 60, totalMinutes % 60);
                }
            } else if (effectiveType == CellType.STRING) {
                String raw = cell.getStringCellValue().trim();
                if (raw.isEmpty() || raw.equalsIgnoreCase("nan")) return null;
                String clean = raw.contains(" ") ? raw.substring(raw.lastIndexOf(' ') + 1) : raw;
                Matcher m = TIME_TEXT_PATTERN.matcher(clean);
                if (m.matches()) {
                    int h = Integer.parseInt(m.group(1));
                    int min = Integer.parseInt(m.group(2));
                    if (h == 24 && min == 0) return LocalTime.MIDNIGHT;
                    if (h >= 0 && h <= 23 && min >= 0 && min <= 59) {
                        return LocalTime.of(h, min);
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Nie można odczytać czasu z komórki [" + colIdx + "]: " + cell, e);
        }
        return null;
    }

    // ─── Obliczanie godzin ───────────────────────────────────────────────

    /**
     * Oblicza liczbę przepracowanych godzin na podstawie czasu start/koniec.
     * <p>
     * Odpowiednik Pythonowego {@code calculate_hours(start_time, end_time)}.
     * Obsługuje zmiany przechodzące przez północ (np. 22:00→06:00).
     *
     * @param startTime godzina rozpoczęcia
     * @param endTime   godzina zakończenia
     * @return liczba godzin (z dokładnością do 2 miejsc po przecinku)
     */
    public static double calculateHours(LocalTime startTime, LocalTime endTime) {
        if (startTime == null || endTime == null) return 0;

        Duration duration;
        if (endTime.isBefore(startTime)) {
            // Zmiana przechodzi przez północ: 22:00→06:00 = 8h
            Duration toMidnight = Duration.between(startTime, LocalTime.MAX).plusNanos(1);
            Duration fromMidnight = Duration.between(LocalTime.MIN, endTime);
            duration = toMidnight.plus(fromMidnight);
        } else {
            duration = Duration.between(startTime, endTime);
        }

        double hours = duration.toMinutes() / 60.0;
        return Math.round(hours * 100.0) / 100.0; // zaokrąglij do 2 miejsc
    }

    // ─── Metody pomocnicze ───────────────────────────────────────────────

    /**
     * Pobiera wartość komórki jako String.
     * Obsługuje typy: STRING, NUMERIC, BOOLEAN, BLANK.
     */
    private String getCellString(Row row, int colIdx) {
        if (row == null) return "";
        Cell cell = row.getCell(colIdx);
        if (cell == null) return "";

        switch (cell.getCellType()) {
            case STRING:
                String val = cell.getStringCellValue();
                return (val != null && !val.equalsIgnoreCase("nan")) ? val : "";
            case NUMERIC:
                if (DateUtil.isCellDateFormatted(cell)) {
                    return ""; // Daty obsługujemy osobno
                }
                double num = cell.getNumericCellValue();
                if (num == (int) num) return String.valueOf((int) num);
                return String.valueOf(num);
            case BOOLEAN:
                return String.valueOf(cell.getBooleanCellValue());
            case BLANK:
            default:
                return "";
        }
    }

    /**
     * Normalizuje nazwisko do porównania (lowercase, bez kropek, przycięte).
     */
    private String normalize(String name) {
        if (name == null) return "";
        return name.toLowerCase().replace(".", "").trim();
    }

    /**
     * Dodaje zmianę do listy lub zastępuje istniejącą (dla tego samego dnia),
     * jeśli nowa ma lepsze dane (godziny startu/końca).
     */
    private void addOrReplace(List<Shift> shifts, Shift newShift) {
        for (int i = 0; i < shifts.size(); i++) {
            if (shifts.get(i).getDate().equals(newShift.getDate())) {
                // Zastąp tylko jeśli nowa zmiana ma godziny, a stara nie
                Shift existing = shifts.get(i);
                boolean existingHasTime = !existing.getStartTime().isEmpty();
                boolean newHasTime = !newShift.getStartTime().isEmpty();
                if (!existingHasTime || newHasTime) {
                    shifts.set(i, newShift);
                }
                return;
            }
        }
        shifts.add(newShift);
    }

    /**
     * Zwraca mapę skrótów nazw zmian.
     * Odpowiednik Pythonowego {@code SKROTY_NAZW}.
     */
    public static Map<String, String> getSkrotyNazw() {
        return new HashMap<>(SKROTY_NAZW);
    }

    // ─── Globalny Grafik ─────────────────────────────────────────────────

    /**
     * Generuje płaską listę {@link GlobalShift} z pełnego wyniku parsowania.
     * <p>
     * Każda poprawnie odczytana zmiana każdego pracownika staje się obiektem
     * GlobalShift. Lista jest gotowa do hurtowego zapisu przez
     * {@code GlobalShiftDao.insertAll()} z {@code INSERT OR IGNORE}.
     *
     * @param result wynik z {@link #parseFullSchedule(InputStream)}
     * @return lista GlobalShift (może być pusta, nigdy null)
     */
    public static List<GlobalShift> generateGlobalShifts(ParseResult result) {
        List<GlobalShift> globalShifts = new ArrayList<>();
        if (result == null || result.getScheduleByName() == null) return globalShifts;

        for (Map.Entry<String, List<Shift>> entry : result.getScheduleByName().entrySet()) {
            String rawName = entry.getKey();
            String cleanName = cleanEmployeeName(rawName);
            if (cleanName == null || cleanName.isEmpty()) continue;

            for (Shift shift : entry.getValue()) {
                // Pomijamy zmiany bez daty lub bez godzin
                if (shift.getDate() == null || shift.getDate().isEmpty()) continue;
                if (shift.getStartTime() == null || shift.getStartTime().isEmpty()) continue;

                GlobalShift gs = new GlobalShift(
                    cleanName,
                    shift.getDate(),
                    shift.getStartTime(),
                    shift.getEndTime(),
                    shift.getCategory()
                );
                gs.setSourceType(GlobalShift.SOURCE_EXCEL_STAFF);
                String srcId = (shift.getSourceId() != null && !shift.getSourceId().isEmpty())
                        ? shift.getSourceId()
                        : (shift.getDate().length() >= 7 ? "EXCEL_STAFF:" + shift.getDate().substring(0, 7) : "EXCEL_STAFF");
                gs.setSourceId(srcId);
                globalShifts.add(gs);
            }
        }

        return globalShifts;
    }

    // ─── Słownik pracowników ───────────────────────────────────────────

    /**
     * Czyści imię pracownika pobrane z grafiku Excel.
     * <p>
     * Wykonuje 3 operacje:
     * <ol>
     *   <li>Usuwa białe znaki z początku i końca (trim)</li>
     *   <li>Redukuje podwójne spacje w środku do pojedynczych</li>
     *   <li>Usuwa kropkę z końca stringa, jeśli istnieje</li>
     * </ol>
     * Zwraca pełne imię i nazwisko dokładnie tak, jak jest w Excelu
     * (bez ucinania, bez inicjałów).
     *
     * @param fullName surowa nazwa z kolumny grafikowej
     * @return oczyszczona nazwa lub oryginał jeśli null/pusty
     */
    public static String cleanEmployeeName(String fullName) {
        if (fullName == null || fullName.trim().isEmpty()) return fullName;

        // 1. Trim + redukcja podwójnych spacji
        String cleaned = fullName.trim().replaceAll("\\s+", " ");

        // 2. Usuń kropkę z końca (jeśli jest)
        if (cleaned.endsWith(".")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1).trim();
        }

        return cleaned;
    }

    /**
     * Wyodrębnia i czyści imiona wszystkich pracowników z wyniku parsowania.
     * Do użycia przy zasilaniu słownika {@code active_employees}.
     *
     * @param result wynik z {@link #parseFullSchedule(InputStream)}
     * @return lista unikalnych, oczyszczonych imion (np. ["Wiśniewski Kacper", "Kowalska Zuzanna"])
     */
    public static List<String> getFormattedEmployeeNames(ParseResult result) {
        List<String> formatted = new ArrayList<>();
        if (result == null || result.getFoundNames() == null) return formatted;

        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String rawName : result.getFoundNames()) {
            String name = cleanEmployeeName(rawName);
            if (name != null && !name.isEmpty() && seen.add(name)) {
                formatted.add(name);
            }
        }
        return formatted;
    }
}
