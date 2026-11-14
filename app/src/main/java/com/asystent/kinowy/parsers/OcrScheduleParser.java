package com.asystent.kinowy.parsers;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import com.asystent.kinowy.models.GlobalShift;
import com.asystent.kinowy.models.Shift;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.io.InputStream;
import java.time.LocalDate;
import java.time.Year;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Parser zdjęć grafików ze skanera OCR (ML Kit).
 */
public class OcrScheduleParser implements ScheduleParser {

    private static final String TAG = "OcrScheduleParser";

    @Override
    public boolean supports(String mimeType) {
        if (mimeType == null) return false;
        String lower = mimeType.toLowerCase();
        return lower.contains("image") || lower.contains("jpg") || lower.contains("jpeg") || lower.contains("png");
    }

    @Override
    public ScheduleParseResult parse(InputStream inputStream, ScheduleParseOptions options) throws Exception {
        Log.d(TAG, "Parsowanie obrazu OCR...");
        List<ParserWarning> warnings = new ArrayList<>();
        warnings.add(new ParserWarning(ParserWarning.Type.LOW_CONFIDENCE,
                "Skaner OCR wyciągnął dane najlepiej jak potrafił. Proszę dokładnie sprawdzić i ewentualnie poprawić godziny zmian w podglądzie."));

        byte[] imageBytes;
        try {
            imageBytes = readAllBytes(inputStream);
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("Nie można odczytać obrazu z podanego pliku.", e);
        }
        BitmapFactory.Options boundsOptions = new BitmapFactory.Options();
        boundsOptions.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.length, boundsOptions);
        if (boundsOptions.outWidth <= 0 || boundsOptions.outHeight <= 0) {
            throw new IllegalArgumentException("Nie można odczytać obrazu z podanego pliku.");
        }

        BitmapFactory.Options decodeOptions = new BitmapFactory.Options();
        decodeOptions.inSampleSize = calculateOcrInSampleSize(boundsOptions.outWidth, boundsOptions.outHeight);
        Bitmap bitmap = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.length, decodeOptions);
        if (bitmap == null) {
            throw new IllegalArgumentException("Nie można odczytać obrazu z podanego pliku.");
        }

        // Preprocessing przed OCR: ML Kit wymaga min ~30px wysokości tekstu.
        // WhatsApp mocno kompresuje zdjęcia (225kB, 1205x741 → tekst ~15px).
        // Skalujemy obraz 2.5x jeśli tekst może być za mały.
        bitmap = preprocessBitmapForOcr(bitmap);
        final int imageWidth = bitmap.getWidth();
        final int imageHeight = bitmap.getHeight();

        InputImage image = InputImage.fromBitmap(bitmap, 0);
        TextRecognizer recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);

        Text result;
        try {
            result = Tasks.await(recognizer.process(image));
        } finally {
            recognizer.close();
            if (bitmap != null && !bitmap.isRecycled()) {
                bitmap.recycle();
            }
        }

        // 1. Zbieranie wszystkich linii tekstu
        List<Text.Line> allLines = new ArrayList<>();
        for (Text.TextBlock block : result.getTextBlocks()) {
            allLines.addAll(block.getLines());
        }

        Log.d(TAG, "OCR wyodrębnił " + allLines.size() + " linii z obrazu (wymiary: " + imageWidth + "x" + imageHeight + "):");
        for (int idx = 0; idx < allLines.size(); idx++) {
            Log.d(TAG, "  [OCR Line " + idx + "] '" + allLines.get(idx).getText() + "' bbox: " + allLines.get(idx).getBoundingBox());
        }

        // 2. Sortowanie po Y (z góry na dół)
        allLines.sort((l1, l2) -> {
            if (l1.getBoundingBox() == null || l2.getBoundingBox() == null) return 0;
            return Integer.compare(l1.getBoundingBox().top, l2.getBoundingBox().top);
        });



        // 3. Grupowanie w rzędy
        List<List<Text.Line>> rows = new ArrayList<>();
        List<Text.Line> currentRow = new ArrayList<>();
        int currentRowCenterY = -1;

        for (Text.Line line : allLines) {
            if (line.getBoundingBox() == null) continue;
            int centerY = line.getBoundingBox().centerY();
            
            if (currentRow.isEmpty()) {
                currentRow.add(line);
                currentRowCenterY = centerY;
            } else {
                int height = line.getBoundingBox().height();
                if (Math.abs(centerY - currentRowCenterY) < height) {
                    currentRow.add(line);
                    // Aktualizuj środek rzędu
                    currentRowCenterY = (currentRowCenterY * (currentRow.size() - 1) + centerY) / currentRow.size();
                } else {
                    rows.add(currentRow);
                    currentRow = new ArrayList<>();
                    currentRow.add(line);
                    currentRowCenterY = centerY;
                }
            }
        }
        if (!currentRow.isEmpty()) rows.add(currentRow);

        // 4. Sortowanie rzędów po X (od lewej do prawej)
        for (List<Text.Line> row : rows) {
            row.sort((l1, l2) -> {
                if (l1.getBoundingBox() == null || l2.getBoundingBox() == null) return 0;
                return Integer.compare(l1.getBoundingBox().left, l2.getBoundingBox().left);
            });
        }

        // --- Ekstrakcja danych (Podobna logika do NewFormatExcelParser) ---
        // Z racji niedoskonałości OCR, używamy NewFormatExcelParser.parseShiftText do parsowania tekstu.
        NewFormatExcelParser shiftParser = new NewFormatExcelParser();
        int currentYear = (options != null && options.getSelectedYear() > 0) ? options.getSelectedYear() : java.time.Year.now().getValue();
        int monthValue = java.time.LocalDate.now().getMonthValue(); 
        
        // Szukamy nazwy miesiąca w pierwszych rzędach OCR (zabezpieczenie na wypadek, gdyby miesiąc importu różnił się od bieżącego)
        for (int i = 0; i < Math.min(15, allLines.size()); i++) {
            String line = allLines.get(i).getText().toLowerCase();
            if (line.contains("jan")) { monthValue = 1; break; }
            else if (line.contains("feb")) { monthValue = 2; break; }
            else if (line.contains("mar")) { monthValue = 3; break; }
            else if (line.contains("apr")) { monthValue = 4; break; }
            else if (line.contains("may") || line.contains("maj")) { monthValue = 5; break; }
            else if (line.contains("jun")) { monthValue = 6; break; }
            else if (line.contains("jul") || line.contains("lip")) { monthValue = 7; break; }
            else if (line.contains("aug") || line.contains("sie")) { monthValue = 8; break; }
            else if (line.contains("sep")) { monthValue = 9; break; }
            else if (line.contains("oct")) { monthValue = 10; break; }
            else if (line.contains("nov")) { monthValue = 11; break; }
            else if (line.contains("dec")) { monthValue = 12; break; }
        }

        // ── Cross-check: weryfikacja miesiąca z dniami tygodnia z obrazu ─────────
        // Nagłówek może mieć błędny miesiąc (menedżer zapomniał go zmienić).
        // Sprawdzamy czy układ "dzień tygodnia przy numerze dnia" pasuje do wykrytego miesiąca.
        {
            java.util.Map<String, Integer> dayMap = new java.util.LinkedHashMap<>();
            dayMap.put("monday", 1); dayMap.put("tuesday", 2); dayMap.put("wednesday", 3);
            dayMap.put("thursday", 4); dayMap.put("friday", 5);
            dayMap.put("saturday", 6); dayMap.put("sunday", 7);
            dayMap.put("poniedziałek", 1); dayMap.put("wtorek", 2); dayMap.put("środa", 3);
            dayMap.put("czwartek", 4); dayMap.put("piątek", 5);
            dayMap.put("sobota", 6); dayMap.put("niedziela", 7);

            // Zbierz pary (dayNum, dayOfWeekValue) z linii OCR dopasowując numery do nazw po Y
            java.util.Map<Integer, Integer> dayNumToY  = new java.util.LinkedHashMap<>();
            java.util.Map<Integer, Integer> dowValToY  = new java.util.LinkedHashMap<>();
            java.util.List<int[]> filePairs = new java.util.ArrayList<>();

            for (com.google.mlkit.vision.text.Text.Line l : allLines) {
                if (l.getBoundingBox() == null) continue;
                int cy  = l.getBoundingBox().centerY();
                String txt = l.getText().trim().toLowerCase(java.util.Locale.ROOT);
                try { int n = Integer.parseInt(txt); if (n >= 1 && n <= 31) dayNumToY.put(n, cy); }
                catch (NumberFormatException ignored) {}
                if (dayMap.containsKey(txt)) dowValToY.put(dayMap.get(txt), cy);
            }

            // Dopasuj numer dnia do nazwy dnia po współrzędnej Y (tolerancja ±30px)
            for (java.util.Map.Entry<Integer, Integer> numEntry : dayNumToY.entrySet()) {
                int dayNum = numEntry.getKey();
                int numY   = numEntry.getValue();
                for (java.util.Map.Entry<Integer, Integer> nameEntry : dowValToY.entrySet()) {
                    if (Math.abs(numY - nameEntry.getValue()) <= 30) {
                        filePairs.add(new int[]{dayNum, nameEntry.getKey()});
                        break;
                    }
                }
                if (filePairs.size() >= 5) break;
            }

            if (!filePairs.isEmpty()) {
                int[] corrected = crossCheckOcrMonth(monthValue, currentYear, filePairs);
                int correctedMonth = corrected[0];
                int correctedYear = corrected[1];
                if (correctedMonth != monthValue || correctedYear != currentYear) {
                    String detectedName  = java.time.Month.of(monthValue).getDisplayName(
                            java.time.format.TextStyle.FULL, new java.util.Locale("pl", "PL"));
                    String correctedName = java.time.Month.of(correctedMonth).getDisplayName(
                            java.time.format.TextStyle.FULL, new java.util.Locale("pl", "PL"));
                    warnings.add(new ParserWarning(ParserWarning.Type.OTHER,
                            "⚠️ UWAGA: Nagłówek grafiku wskazuje na " + detectedName.toUpperCase()
                            + ", ale układ dni tygodnia na zdjęciu odpowiada " + correctedName.toUpperCase() + " " + correctedYear
                            + ". Menedżer prawdopodobnie zapomniał zmienić nazwę miesiąca. "
                            + "Automatycznie przyjęto: " + correctedName + " " + correctedYear + "."));
                    android.util.Log.w(TAG, "⚠️ OCR auto-korekta miesiąca: " + detectedName + " → " + correctedName + " (" + correctedYear + ")");
                    monthValue = correctedMonth;
                    currentYear = correctedYear;
                }
            }
        }

        String ocrSourceId = "OCR:" + String.format(Locale.US, "%04d-%02d", currentYear, monthValue);

        Map<String, List<Shift>> scheduleByName = new LinkedHashMap<>();

        List<String> allDates = new ArrayList<>();
        List<String> foundNames = new ArrayList<>();
        List<GlobalShift> allGlobalShifts = new ArrayList<>();
        List<Shift> targetUserShifts = new ArrayList<>();

        String targetUserName = options != null ? options.getTargetUserName() : "Kacper";
        String targetRole = options != null ? options.getTargetRole() : null;
        Text.Line targetUserElement = null;
        List<Text.Line> namesRow = null;
        boolean ambiguousUserMatch = false;

        // KROK 1: Szukamy wszystkich wystąpień imienia
        List<Text.Line> nameCandidates = new ArrayList<>();
        List<List<Text.Line>> rowCandidates = new ArrayList<>();
        for (List<Text.Line> row : rows) {
            for (Text.Line line : row) {
                if (nameMatches(line.getText(), targetUserName)) {
                    nameCandidates.add(line);
                    rowCandidates.add(row);
                }
            }
        }

        if (!nameCandidates.isEmpty()) {
            if (nameCandidates.size() == 1) {
                targetUserElement = nameCandidates.get(0);
                namesRow = rowCandidates.get(0);
                Log.d(TAG, "Wybrano jedyne dopasowanie imienia: " + targetUserElement.getText());
            } else {
                // Wiele osób o tym samym imieniu.
                // Priorytet: 1. explicit targetRole, 2. Team Leader, 3. Manager/Deputy, 4. pierwszy z brzegu
                String roleToSearch = (targetRole != null && !targetRole.isEmpty()) ? targetRole : "team leader";
                Log.d(TAG, "Znaleziono " + nameCandidates.size() + " os\u00f3b o imieniu " + targetUserName + ". Szukam roli: " + roleToSearch);
                for (int i = 0; i < nameCandidates.size(); i++) {
                    Text.Line candidate = nameCandidates.get(i);
                    List<Text.Line> cRow = rowCandidates.get(i);
                    int rowIndex = rows.indexOf(cRow);
                    if (rowIndex > 0) {
                        List<Text.Line> roleRow = rows.get(rowIndex - 1);
                        Text.Line bestRole = null;
                        int minDiff = Integer.MAX_VALUE;
                        int roleTolerance = Math.max(260, imageWidth / 6);
                        for (Text.Line roleCell : roleRow) {
                            if (roleCell.getBoundingBox() == null || candidate.getBoundingBox() == null) continue;
                            int diff = Math.abs(roleCell.getBoundingBox().centerX() - candidate.getBoundingBox().centerX());
                            if (diff < minDiff && diff < roleTolerance) {
                                minDiff = diff;
                                bestRole = roleCell;
                            }
                        }
                        if (bestRole != null && bestRole.getText().toLowerCase().contains(roleToSearch.toLowerCase())) {
                            targetUserElement = candidate;
                            namesRow = cRow;
                            Log.d(TAG, "Dopasowano osob\u0119 na podstawie roli '" + roleToSearch + "': " + bestRole.getText());
                            break;
                        }
                    }
                }
                // Fallback 2: jeśli Team Leader nie znaleziony, spróbuj podaną explicit rolę (lub Deputy Manager)
                if (targetUserElement == null && targetRole != null && !targetRole.isEmpty()) {
                    int roleTolerance = Math.max(260, imageWidth / 6);
                    for (int i = 0; i < nameCandidates.size(); i++) {
                        Text.Line candidate = nameCandidates.get(i);
                        List<Text.Line> cRow = rowCandidates.get(i);
                        int rowIndex = rows.indexOf(cRow);
                        if (rowIndex > 0) {
                            List<Text.Line> roleRow = rows.get(rowIndex - 1);
                            for (Text.Line roleCell : roleRow) {
                                if (roleCell.getBoundingBox() == null || candidate.getBoundingBox() == null) continue;
                                int diff = Math.abs(roleCell.getBoundingBox().centerX() - candidate.getBoundingBox().centerX());
                                if (diff < roleTolerance && roleCell.getText().toLowerCase().contains(targetRole.toLowerCase())) {
                                    targetUserElement = candidate;
                                    namesRow = cRow;
                                    Log.d(TAG, "Fallback: dopasowano na podstawie explicit roli '" + targetRole + "'");
                                    break;
                                }
                            }
                        }
                        if (targetUserElement != null) break;
                    }
                }
                // Fallback 3: nie przypisuj na ślepo pierwszej pasującej kolumny przy niejednoznacznym imieniu
                if (targetUserElement == null) {
                    namesRow = rowCandidates.get(0);
                    ambiguousUserMatch = true;
                    warnings.add(new ParserWarning(
                            ParserWarning.Type.UNKNOWN_NAME,
                            "Wykryto kilka osób o imieniu \"" + targetUserName + "\", ale żadna rola nie była jednoznaczna — pominięto automatyczne przypisanie Twojej zmiany i zaimportowano wyłącznie obsadę ekipy."
                    ));
                    Log.w(TAG, "Niejednoznaczne dopasowanie imienia " + targetUserName + " — pominięto przypisanie zmian użytkownika.");
                }
            }
        }

        // KROK 2: Jeśli nie ma targetUserName (ktoś nie podał imienia w apce), szukamy wiersza z imionami na podstawie ról.
        if (namesRow == null) {
            Log.w(TAG, "Nie znaleziono imienia " + targetUserName + " w żadnym wierszu. Szukam wiersza z rolami.");
            for (int i = 0; i < rows.size(); i++) {
                List<Text.Line> row = rows.get(i);
                boolean hasRole = false;
                for (Text.Line line : row) {
                    String text = line.getText().trim().toLowerCase();
                    if (text.contains("team leader") || text.contains("leader") || text.contains("manager") || text.contains("deputy") || text.equals("tl") || text.equals("dm") || text.contains("kasa") || text.contains("obsługa")) {
                        hasRole = true;
                        break;
                    }
                }
                if (hasRole) {
                    // Znaleźliśmy wiersz z rolami. Imiona mogą być w tym samym bloku (wieloliniowe) albo w następnym wierszu.
                    // Sprawdźmy, czy ten wiersz ma jakieś imiona (nie tylko role)
                    namesRow = row;
                    if (i + 1 < rows.size()) {
                        List<Text.Line> nextRow = rows.get(i + 1);
                        boolean hasDayName = false;
                        for (Text.Line line : row) {
                            String lText = line.getText().toLowerCase();
                            if (lText.matches(".*(pon|wt|śr|czw|pt|sob|ndz|monday|tue|wed|thu|fri|sat|sun).*")) {
                                hasDayName = true;
                                break;
                            }
                        }
                        boolean isDaysRow = false;
                        for (Text.Line nl : nextRow) {
                            if (nl.getText().toLowerCase().matches(".*(pon|wt|śr|czw|pt|sob|ndz|monday|tuesday).*")) {
                                isDaysRow = true;
                                break;
                            }
                        }
                        if (!isDaysRow && nextRow.size() > 2) {
                            namesRow = nextRow;
                        }
                    }
                    break;
                }
            }
        }

        if (namesRow == null || namesRow.isEmpty()) {
            throw new IllegalArgumentException("Nie wykryto struktury tabeli ani żadnego imienia w zdjęciu grafiku.");
        }

        if (targetUserElement == null && !ambiguousUserMatch) {
            warnings.add(new ParserWarning(
                    ParserWarning.Type.UNKNOWN_NAME,
                    "Brak Twojej kolumny (" + targetUserName + ") w tym zdjęciu grafiku — zaimportowano wyłącznie zmiany ekipy."
            ));
        }

        int namesRowIndex = rows.indexOf(namesRow);
        List<Text.Line> roleRow = (namesRowIndex > 0) ? rows.get(namesRowIndex - 1) : new ArrayList<>();

        Map<Text.Line, String> uniqueNamesMap = new HashMap<>();
        Map<String, Integer> nameCounts = new HashMap<>();
        
        for (Text.Line nameElement : namesRow) {
            String nameStr = nameElement.getText().trim();
            if (!nameStr.isEmpty() && !nameStr.toLowerCase().contains("godz") && nameStr.length() > 2) {
                
                // Szukamy roli dla tego imienia w wierszu wyżej
                // Nagłówki ról (np. "Deputy Manager", "Team Leader") są scalone nad kilkoma kolumnami,
                // więc sprawdzamy zarówno czy środek imienia mieści się w poszerzonym zakresie komórki roli,
                // jak i najbliższy środek w szerszej tolerancji poziomej.
                String roleSuffix = "";
                int minDiff = Integer.MAX_VALUE;
                int roleTolerance = Math.max(260, imageWidth / 6);
                for (Text.Line roleCell : roleRow) {
                    if (roleCell.getBoundingBox() == null || nameElement.getBoundingBox() == null) continue;
                    int nameCenterX = nameElement.getBoundingBox().centerX();
                    int roleLeft = roleCell.getBoundingBox().left - 90;
                    int roleRight = roleCell.getBoundingBox().right + 90;
                    int diff = Math.abs(roleCell.getBoundingBox().centerX() - nameCenterX);
                    if (nameCenterX >= roleLeft && nameCenterX <= roleRight) {
                        diff = diff / 2; // Preferuj rolę, pod którą bezpośrednio leży imię
                    }
                    if (diff < minDiff && diff < roleTolerance) { // Tolerancja dopasowania w kolumnie
                        minDiff = diff;
                        String roleText = roleCell.getText().toLowerCase(Locale.ROOT);
                        if (roleText.contains("team") || roleText.contains("leader") || roleText.contains("leoder") || roleText.contains("tl")) {
                            roleSuffix = " (TL)";
                        } else if (roleText.contains("z-ca") || roleText.contains("zastępca") || roleText.contains("deputy") || roleText.equals("dm")) {
                            roleSuffix = " (Deputy)";
                        } else if (roleText.contains("manager") || roleText.contains("menadżer") || roleText.contains("kierownik")) {
                            roleSuffix = " (Manager)";
                        }
                    }
                }
                
                // Doklej rolę
                nameStr = nameStr + roleSuffix;

                // Sprawdź duplikaty po doklejeniu roli (np. jeśli byłoby dwóch "Kacper (TL)")
                int count = nameCounts.getOrDefault(nameStr, 0) + 1;
                nameCounts.put(nameStr, count);
                if (count > 1) {
                    nameStr = nameStr + " (" + count + ")"; // Np. Kacper (TL) (2)
                }
                uniqueNamesMap.put(nameElement, nameStr);
                foundNames.add(nameStr);
                scheduleByName.put(nameStr, new ArrayList<>());
            }
        }

        // Budowanie granic kolumn (minX, maxX)
        List<Text.Line> sortedNames = new ArrayList<>(namesRow);
        Collections.sort(sortedNames, (a, b) -> {
            if (a.getBoundingBox() == null || b.getBoundingBox() == null) return 0;
            return Integer.compare(a.getBoundingBox().left, b.getBoundingBox().left);
        });

        Map<Text.Line, Integer> minXMap = new HashMap<>();
        Map<Text.Line, Integer> maxXMap = new HashMap<>();
        for (int i = 0; i < sortedNames.size(); i++) {
            Text.Line current = sortedNames.get(i);
            int minX = 0;
            if (i > 0 && sortedNames.get(i-1).getBoundingBox() != null && current.getBoundingBox() != null) {
                int prevRight = sortedNames.get(i-1).getBoundingBox().right;
                int currLeft = current.getBoundingBox().left;
                minX = (prevRight + currLeft) / 2;
            }
            int maxX = 10000;
            if (i < sortedNames.size() - 1 && current.getBoundingBox() != null && sortedNames.get(i+1).getBoundingBox() != null) {
                int currRight = current.getBoundingBox().right;
                int nextLeft = sortedNames.get(i+1).getBoundingBox().left;
                maxX = (currRight + nextLeft) / 2;
            }
            minXMap.put(current, minX);
            maxXMap.put(current, maxX);
        }

        int maxDayInMonth = java.time.YearMonth.of(currentYear, monthValue).lengthOfMonth();
        int lastDayNum = 0;
        for (List<Text.Line> row : rows) {
            if (row.isEmpty()) continue;
            
            String firstCell = row.get(0).getText().trim();
            String secondCell = row.size() > 1 ? row.get(1).getText().trim() : "";
            
            int dayNum = -1;
            int parsedNumber = -1;
            try {
                if (firstCell.matches(".*\\d.*")) {
                    String[] parts = firstCell.split("[^0-9]+");
                    for (String part : parts) {
                        if (!part.isEmpty()) {
                            int candidate = Integer.parseInt(part);
                            if (candidate >= 1 && candidate <= maxDayInMonth) {
                                parsedNumber = candidate;
                                break;
                            }
                        }
                    }
                    if (parsedNumber < 0) {
                        parsedNumber = Integer.parseInt(firstCell.replaceAll("[^0-9]", ""));
                    }
                } else if (secondCell.matches(".*\\d.*")) {
                    String[] parts = secondCell.split("[^0-9]+");
                    for (String part : parts) {
                        if (!part.isEmpty()) {
                            int candidate = Integer.parseInt(part);
                            if (candidate >= 1 && candidate <= maxDayInMonth) {
                                parsedNumber = candidate;
                                break;
                            }
                        }
                    }
                    if (parsedNumber < 0) {
                        parsedNumber = Integer.parseInt(secondCell.replaceAll("[^0-9]", ""));
                    }
                }
            } catch (NumberFormatException e) {}
            
            boolean hasDayName = false;
            for (int ci = 0; ci < Math.min(row.size(), 4); ci++) {
                String txt = row.get(ci).getText().toLowerCase();
                if (txt.matches(".*(pon|wt|śr|czw|pt|sob|ndz|monday|tuesday|wednesday|thursday|friday|saturday|sunday).*")) {
                    hasDayName = true;
                    break;
                }
            }
            if (!hasDayName && parsedNumber != lastDayNum + 1) {
                continue;
            }


            if (parsedNumber == lastDayNum + 1 && parsedNumber <= maxDayInMonth) {
                dayNum = parsedNumber;
            } else if (hasDayName && lastDayNum + 1 <= maxDayInMonth) {
                // Skoro to jest nazwa dnia, to po prostu wchodzimy w kolejny wiersz siatki kalendarza!
                // Olej błędy OCR (np. OCR wyczytał '25' zamiast '23' w '23 Sunday').
                dayNum = lastDayNum + 1;
            } else if (parsedNumber > lastDayNum && parsedNumber <= maxDayInMonth) {
                dayNum = parsedNumber;
            }
            
            if (dayNum < 1 || dayNum > maxDayInMonth) continue;
            // Zabezpieczenie przed losowymi numerami z sumowania
            // Dzień musi rosnąć (nie może być mniejszy niż poprzedni o ile to nie z nazwy dnia, chociaż nazwa podbija lastDayNum + 1)
            // I nie może urosnąć o więcej niż 5.
            if ((dayNum - lastDayNum > 5 || dayNum < lastDayNum) && !hasDayName && lastDayNum != 0) continue;
            lastDayNum = dayNum;

            String dateStr = String.format(Locale.US, "%04d-%02d-%02d", currentYear, monthValue, dayNum);
            if (!allDates.contains(dateStr)) allDates.add(dateStr);

            List<GlobalShift> otherShiftsForDay = new ArrayList<>();

            Map<Text.Line, List<Text.Line>> personToCells = new HashMap<>();

            for (Text.Line cellEl : row) {
                String cText = cellEl.getText().trim();
                String lowerCText = cText.toLowerCase();
                boolean isDayNum = lowerCText.matches("^[0-9]{1,2}$");
                boolean isDayName = lowerCText.matches(".*(pon|wt|śr|czw|pt|sob|ndz|monday|tue|wed|thu|fri|sat|sun).*");
                if (isDayNum || isDayName) {
                    continue;
                }
                
                if (cellEl.getBoundingBox() != null) {
                    int cellX = cellEl.getBoundingBox().centerX();
                    Text.Line matchedPerson = null;
                    for (Text.Line nameEl : sortedNames) {
                        if (cellX >= minXMap.get(nameEl) && cellX < maxXMap.get(nameEl)) {
                            matchedPerson = nameEl;
                            break;
                        }
                    }
                    if (matchedPerson != null) {
                        personToCells.computeIfAbsent(matchedPerson, k -> new ArrayList<>()).add(cellEl);
                    }
                }
            }

            for (Text.Line nameEl : namesRow) {
                List<Text.Line> assigned = personToCells.get(nameEl);
                if (assigned == null || assigned.isEmpty()) continue;

                Collections.sort(assigned, (a, b) -> {
                    if (a.getBoundingBox() == null || b.getBoundingBox() == null) return 0;
                    return Integer.compare(a.getBoundingBox().centerX(), b.getBoundingBox().centerX());
                });

                StringBuilder fullText = new StringBuilder();
                int sumDiff = 0;
                for (Text.Line c : assigned) {
                    fullText.append(c.getText().trim()).append(" ");
                    sumDiff += Math.abs(c.getBoundingBox().centerX() - nameEl.getBoundingBox().centerX());
                }
                
                String rawText = fullText.toString().trim();
                NewFormatExcelParser.ParsedShiftInfo info = shiftParser.parseShiftText(rawText);
                String empName = uniqueNamesMap.containsKey(nameEl) ? uniqueNamesMap.get(nameEl) : nameEl.getText().trim();
                boolean isTargetUser = (targetUserElement != null && nameEl == targetUserElement);

                // Diagnostyka: loguj rawText dla użytkownika oraz dla każdego kto dostał WOLNE
                if (isTargetUser && !info.isShift) {
                    Log.d(TAG, "[" + dateStr + "] KACPER WOLNE — rawText='" + rawText + "'");
                } else if (isTargetUser) {
                    Log.d(TAG, "[" + dateStr + "] Kacper zmiana: '" + rawText + "' → " + info.startTime + "-" + info.endTime + " (" + info.category + ")");
                }

                if (info.isShift) {
                    GlobalShift gs = new GlobalShift(empName, dateStr, info.startTime, info.endTime, info.category);
                    gs.setManuallyEdited(false);
                    gs.setSourceType(GlobalShift.SOURCE_OCR);
                    gs.setSourceId(ocrSourceId);
                    allGlobalShifts.add(gs);

                    String effDesc = (info.description != null && !info.description.isEmpty()) ? info.description : info.category;

                    if (isTargetUser) {
                        Shift userShift = new Shift(
                                dateStr, info.startTime, info.endTime, effDesc,
                                true, false, info.category
                        );
                        userShift.setClosingShift(info.isClosingShift);
                        userShift.setClosingCrew("");
                        userShift.setSourceType(GlobalShift.SOURCE_OCR);
                        userShift.setSourceId(ocrSourceId);
                        
                        boolean alreadyHasShift = false;
                        for (Shift s : targetUserShifts) {
                            if (dateStr.equals(s.getDate())) {
                                alreadyHasShift = true;
                                break;
                            }
                        }
                        if (!alreadyHasShift) {
                            targetUserShifts.add(userShift);
                            String n = uniqueNamesMap.containsKey(targetUserElement) ? uniqueNamesMap.get(targetUserElement) : targetUserElement.getText().trim();
                            if (scheduleByName.containsKey(n)) scheduleByName.get(n).add(userShift);
                        }
                    } else {
                        otherShiftsForDay.add(gs);
                        Shift empShift = new Shift(
                                dateStr, info.startTime, info.endTime, effDesc,
                                true, false, info.category
                        );
                        empShift.setClosingShift(info.isClosingShift);
                        empShift.setClosingCrew("");
                        empShift.setSourceType(GlobalShift.SOURCE_OCR);
                        empShift.setSourceId(ocrSourceId);
                        if (scheduleByName.containsKey(empName)) {
                            scheduleByName.get(empName).add(empShift);
                        }
                    }
                } else if (isTargetUser) {
                     Shift userShift = new Shift(dateStr, "", "", "WOLNE", false, false, "WOLNE");
                     userShift.setClosingCrew("");
                     userShift.setSourceType(GlobalShift.SOURCE_OCR);
                     userShift.setSourceId(ocrSourceId);
                     targetUserShifts.add(userShift);
                     String n = uniqueNamesMap.containsKey(targetUserElement) ? uniqueNamesMap.get(targetUserElement) : targetUserElement.getText().trim();
                     if (scheduleByName.containsKey(n)) scheduleByName.get(n).add(userShift);
                }
            }

            // Jeśli kolumna Kacpra była pusta (OCR nie wychwycił żadnej komórki) →
            // dodaj WOLNE żeby dzień nie zniknął całkowicie z listy
            boolean targetUserHasEntryForToday = false;
            for (Shift s : targetUserShifts) {
                if (dateStr.equals(s.getDate())) {
                    targetUserHasEntryForToday = true;
                    break;
                }
            }
            if (targetUserElement != null && !targetUserHasEntryForToday) {
                Log.d(TAG, "[" + dateStr + "] KACPER WOLNE — rawText='(brak komórki OCR)'");
                Shift userShift = new Shift(dateStr, "", "", "WOLNE", false, false, "WOLNE");
                userShift.setClosingCrew("");
                userShift.setSourceType(GlobalShift.SOURCE_OCR);
                userShift.setSourceId(ocrSourceId);
                targetUserShifts.add(userShift);
                String n = uniqueNamesMap.containsKey(targetUserElement) ? uniqueNamesMap.get(targetUserElement) : targetUserElement.getText().trim();
                if (scheduleByName.containsKey(n)) scheduleByName.get(n).add(userShift);
            }
            // Po iteracji po wszystkich osobach, uzupełniamy closingCrew WYŁĄCZNIE dla zmian nakładających się czasowo
            for (int si = targetUserShifts.size() - 1; si >= 0; si--) {
                Shift us = targetUserShifts.get(si);
                if (us.getDate() != null && us.getDate().equals(dateStr)) {
                    if (us.isWorkDay()) {
                        String overlappingCrew = com.asystent.kinowy.utils.ShiftUtils.buildOverlappingCrewString(
                                us.getStartTime(), us.getEndTime(), us.getCategory(), "", otherShiftsForDay);
                        us.setClosingCrew(overlappingCrew);
                    } else {
                        us.setClosingCrew("");
                    }
                    break;
                }
            }
        }

        String latestDate = allDates.isEmpty() ? null : allDates.get(allDates.size() - 1);
        List<com.asystent.kinowy.models.ActiveEmployee> detectedEmployees = new ArrayList<>();
        for (String fn : foundNames) {
            boolean isLeader = com.asystent.kinowy.utils.ReplacementFinder.isLeadershipCategory(fn);
            String empRole = isLeader
                    ? com.asystent.kinowy.models.ActiveEmployee.ROLE_TL
                    : com.asystent.kinowy.models.ActiveEmployee.ROLE_EMPLOYEE;
            detectedEmployees.add(new com.asystent.kinowy.models.ActiveEmployee(fn, true, empRole, latestDate));
        }

        ScheduleParseResult parseResult = new ScheduleParseResult(
                scheduleByName,
                allDates,
                foundNames,
                allGlobalShifts,
                warnings,
                0.75f,
                "OCR ML Kit"
        );
        int workShiftCount = 0;
        for (Shift s : targetUserShifts) {
            if (s != null && s.getStartTime() != null && !s.getStartTime().trim().isEmpty()
                    && s.getEndTime() != null && !s.getEndTime().trim().isEmpty()) {
                workShiftCount++;
            }
        }
        if (workShiftCount == 0 && !targetUserShifts.isEmpty()) {
            targetUserShifts.clear();
        }
        parseResult.setTargetUserShifts(targetUserShifts);
        parseResult.setDetectedEmployees(detectedEmployees);
        parseResult.setSourceType(GlobalShift.SOURCE_OCR);
        parseResult.setSourceId(ocrSourceId);

        int shiftCount = targetUserShifts.size();
        Log.d(TAG, "============ PODSUMOWANIE PARSOWANIA OCR ============");
        Log.d(TAG, "Wykryte osoby: " + String.join(", ", foundNames));
        Log.d(TAG, "Zmiany Kacpra: " + shiftCount);
        for (int i = 0; i < targetUserShifts.size(); i++) {
            Shift s = targetUserShifts.get(i);
            String crew = s.getClosingCrew() != null && !s.getClosingCrew().isEmpty()
                    ? " | Ekipa: " + s.getClosingCrew() : "";
            Log.d(TAG, "  " + (i + 1) + ". " + s.getDate() + " " + s.getStartTime() +
                    "-" + s.getEndTime() + " (" + s.getCategory() + ")" + crew);
        }
        Log.d(TAG, "=====================================================");
        return parseResult;
    }

        private boolean nameMatches(String empName, String targetUserName) {
        if (empName == null || targetUserName == null) return false;
        String e = empName.trim().toLowerCase(Locale.ROOT);
        String t = targetUserName.trim().toLowerCase(Locale.ROOT);
        if (e.equals(t) || e.contains(t) || t.contains(e)) return true;
        String[] tParts = t.split("\\s+");
        if (tParts.length > 0 && e.equals(tParts[0])) return true;
        String[] eParts = e.split("\\s+");
        if (eParts.length > 0 && t.equals(eParts[0])) return true;
        return false;
    }

    private static class MatchPair {
        Text.Line person;
        Text.Line cell;
        int diff;

        MatchPair(Text.Line person, Text.Line cell, int diff) {
            this.person = person;
            this.cell = cell;
            this.diff = diff;
        }
    }

    /**
     * Preprocessing bitmpy przed OCR:
     * 1. Skaluje obraz jeśli tekst jest za mały dla ML Kit (poniżej ~750px wysokości = wiersze grafiku ~20px każdy)
     * 2. Zwiększa kontrast żeby poprawić wykrywalność tekstu na skompresowanych zdjęciach (WhatsApp, Telegram)
     *
     * ML Kit Latin OCR działa optymalnie gdy tekst ma min 30-40px wysokości.
     * WhatsApp 225kB zdjęcie 1205x741 → tekst ~15px → za mały.
     * Po skalowaniu 2.5x → 3012x1852 → tekst ~37px → w zakresie dobrego OCR.
     */
    private static Bitmap preprocessBitmapForOcr(Bitmap original) {
        int w = original.getWidth();
        int h = original.getHeight();

        // Szacujemy wysokość wiersza: grafik ma ~30+ wierszy, więc wys. wiersza ≈ h / 32
        // Przy h=741 → ~23px. ML Kit potrzebuje min ~30px. Skalujemy do h=1850 (skala ~2.5x).
        float scale = 1.0f;
        int targetH = 1850;
        if (h < targetH) {
            scale = (float) targetH / h;
        }

        // Nie skalujemy jeśli obraz jest już wystarczająco duży
        if (scale <= 1.05f) {
            Log.d(TAG, "Preprocessing OCR: obraz wystarczająco duży (" + w + "x" + h + "), brak skalowania.");
            return original;
        }

        // Ogranicz maksymalny rozmiar do 4000px szerokości żeby nie wybuchnąć pamięcią
        int newW = (int)(w * scale);
        int newH = (int)(h * scale);
        if (newW > 4000) {
            scale = 4000f / w;
            newW = 4000;
            newH = (int)(h * scale);
        }

        Log.d(TAG, "Preprocessing OCR: skaluję " + w + "x" + h + " → " + newW + "x" + newH + " (x" + String.format("%.1f", scale) + ")");

        Bitmap scaled = Bitmap.createScaledBitmap(original, newW, newH, true);

        // Zwiększenie kontrastu przez ColorMatrix (kontrast x1.4, jasność -20)
        android.graphics.Bitmap result = Bitmap.createBitmap(newW, newH, Bitmap.Config.ARGB_8888);
        android.graphics.Canvas canvas = new android.graphics.Canvas(result);
        android.graphics.ColorMatrix cm = new android.graphics.ColorMatrix();
        float contrast = 1.4f;
        float brightness = -30f;
        cm.set(new float[]{
            contrast, 0, 0, 0, brightness,
            0, contrast, 0, 0, brightness,
            0, 0, contrast, 0, brightness,
            0, 0, 0, 1, 0
        });
        android.graphics.Paint paint = new android.graphics.Paint();
        paint.setColorFilter(new android.graphics.ColorMatrixColorFilter(cm));
        canvas.drawBitmap(scaled, 0, 0, paint);
        if (scaled != original && !scaled.isRecycled()) {
            scaled.recycle();
        }
        if (result != original && !original.isRecycled()) {
            original.recycle();
        }

        return result;
    }

    private static byte[] readAllBytes(java.io.InputStream inputStream) throws java.io.IOException {
        if (inputStream == null) {
            throw new java.io.IOException("Pusty strumień obrazu");
        }
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int read;
        while ((read = inputStream.read(chunk)) != -1) {
            buffer.write(chunk, 0, read);
        }
        return buffer.toByteArray();
    }

    private static int calculateOcrInSampleSize(int width, int height) {
        int inSampleSize = 1;
        while ((width / inSampleSize) > 4000
                || (height / inSampleSize) > 4000
                || ((long) (width / inSampleSize) * (height / inSampleSize)) > 12_000_000L) {
            inSampleSize *= 2;
        }
        return inSampleSize;
    }

    /**
     * Cross-check miesiąca na podstawie par (dayNum, dayOfWeekValue) z obrazu OCR.
     * Identyczna logika jak NewFormatExcelParser.crossCheckMonthWithDaysOfWeek().
     * @return tablica {poprawiony miesiąc (1-12), rok}; równa {detectedMonth, year} jeśli brak konfliktu
     */
    private int[] crossCheckOcrMonth(int detectedMonth, int year, java.util.List<int[]> pairs) {
        if (ocrMonthMatchesPairs(detectedMonth, year, pairs)) {
            android.util.Log.d(TAG, "crossCheck OCR: miesiąc " + detectedMonth + " PASUJE ✅");
            return new int[]{detectedMonth, year};
        }
        android.util.Log.w(TAG, "crossCheck OCR: miesiąc " + detectedMonth + " NIE pasuje — szukam korekty...");
        for (int delta = 1; delta <= 3; delta++) {
            for (int sign : new int[]{1, -1}) {
                int candidate = ((detectedMonth - 1 + sign * delta + 12) % 12) + 1;
                int candYear = year;
                if (candidate == 12 && sign == -1 && detectedMonth <= 3) candYear--;
                if (candidate == 1  && sign ==  1 && detectedMonth >= 11) candYear++;
                if (ocrMonthMatchesPairs(candidate, candYear, pairs)) {
                    android.util.Log.w(TAG, "crossCheck OCR: auto-korekta " + detectedMonth + " → " + candidate + " (" + candYear + ")");
                    return new int[]{candidate, candYear};
                }
            }
        }
        android.util.Log.w(TAG, "crossCheck OCR: nie znaleziono pasującego miesiąca");
        return new int[]{detectedMonth, year};
    }

    private boolean ocrMonthMatchesPairs(int month, int year, java.util.List<int[]> pairs) {
        int matches = 0;
        for (int[] pair : pairs) {
            try {
                java.time.LocalDate date = java.time.LocalDate.of(year, month, pair[0]);
                // DayOfWeek.getValue(): Monday=1 ... Sunday=7
                if (date.getDayOfWeek().getValue() == pair[1]) matches++;
            } catch (Exception ignored) {}
        }
        int needed = Math.max(2, pairs.size() - 1);
        return matches >= needed;
    }
}

