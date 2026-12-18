package com.asystent.kinowy.utils;

import android.content.Context;
import android.util.Log;

import com.asystent.kinowy.db.AppDatabase;
import com.asystent.kinowy.models.BackupData;
import com.asystent.kinowy.models.GlobalShift;
import com.asystent.kinowy.models.Loss;
import com.asystent.kinowy.models.MonthlyReport;
import com.asystent.kinowy.models.Shift;
import com.asystent.kinowy.models.Tip;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Mózg operacji z zakresu rygora bezpardonowej archiwizacji stanu aplikacji do wszechobecnego standardu JSON
 * oraz inteligentnej reanimacji z backupu pancernego (bez naruszania dotkniętej bazy powtórzonymi wpisami!).
 */
public class BackupManager {

    private static final String TAG = "BackupManager";
    private static final String PREFS_NAME = "asystent_kinowy_prefs";
    private final AppDatabase db;
    private final Gson gson;
    private final Context context;

    public BackupManager(Context context) {
        this.context = context != null ? context.getApplicationContext() : null;
        this.db = AppDatabase.getInstance(context);
        this.gson = new GsonBuilder().setPrettyPrinting().create();
    }

    public BackupManager(AppDatabase database) {
        this.context = null;
        this.db = database;
        this.gson = new GsonBuilder().setPrettyPrinting().create();
    }

    /**
     * Synchronicznie wydobywa całkowity stan Twoich dochodów, zmian, grafiku i strat
     * ze strumienia bazowego w czyste tekstowe ciało zrzutowe gotowe do przechowania z kropką .json.
     * Wywołać w odizolowanym od ekranu UI procesie w tle!
     */
    public String createBackupJsonSync(String currentAppVersion) {
        long startTime = System.currentTimeMillis();
        Log.d(TAG, "Rozpoczynam zrzut bezpieczny danych z kinowej bazy (Backup)...");

        BackupData backup = new BackupData();
        backup.setBackupSchemaVersion(2);
        backup.setAppVersionName(currentAppVersion != null ? currentAppVersion : "unknown");
        backup.setExportTimestamp(new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(new Date()));

        // Wyłapujemy bez LiveData natywne wykazy z baz z każdego sektoru rzędu
        backup.setShifts(db.shiftDao().getAllShiftsSync());
        backup.setGlobalShifts(db.globalShiftDao().getAllGlobalShiftsSync());
        backup.setMonthlyReports(db.monthlyReportDao().getAllReportsSync());
        backup.setLosses(db.lossDao().getAllLossesSync());
        backup.setTips(db.tipDao().getAllTipsSync());
        backup.setRateHistories(db.rateHistoryDao().getAllRatesSync());
        backup.setActiveEmployees(db.employeeDao().getAllActiveEmployeesSync());

        if (context != null) {
            android.content.SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            java.util.Map<String, Object> settings = new java.util.HashMap<>();
            settings.put("user_name", prefs.getString("user_name", ""));
            settings.put("hourly_rate", prefs.getFloat("hourly_rate", 0f));
            settings.put("monthly_hours_goal", prefs.getInt("monthly_hours_goal", 100));
            settings.put("monthly_goal_pln", prefs.getFloat("monthly_goal_pln", 0f));
            settings.put("notify_before_minutes", prefs.getInt("notify_before_minutes", 30));
            settings.put("preferred_role", prefs.getString("preferred_role", ""));
            backup.setUserSettings(settings);
        }

        String jsonResult = gson.toJson(backup);
        Log.d(TAG, "Pomyślny koniec budowy kopii (.json)! Czas: " + (System.currentTimeMillis() - startTime) + " ms, Wyrobiony rozmiar znaków: " + jsonResult.length());
        return jsonResult;
    }

    /**
     * Wzbogaca obecny potencjał pamiątkowy bazy zaawansowaną porcją ze wskazanego napisu JSON.
     * Stosuje bezlitosne odsiewy chroniące Twój kalendarz przed dublami:
     * - Jeśli wpis o danej dacie i wyliczonym rozkładowie pracy tam już figuruje, pomijamy wtórny duplikat z dumą.
     * - Zapisy rozstrzygnięć raportowanych są konsolidowane na korzyść bez błędnych potknięć rzędowych.
     */
    public RestoreSummary restoreBackupFromJsonSync(String jsonString) {
        Log.d(TAG, "Rozpoczynam proces uzdrawiania z pliku w oparciu o bezpieczny parter redukowania duplikatów...");
        RestoreSummary summary = new RestoreSummary();
        if (jsonString == null || jsonString.trim().isEmpty()) {
            summary.setFailedReason("Plik archiwum wydaje się całkowicie pusty lub zniekształcony.");
            return summary;
        }

        BackupData backup;
        try {
            backup = gson.fromJson(jsonString, BackupData.class);
            if (backup == null) {
                summary.setFailedReason("Nie udało się sparsować schematu JSON. Nieznajoma struktura pliku.");
                return summary;
            }
        } catch (Exception e) {
            Log.e(TAG, "Błąd czytelniczy z pliku u klatki z GSONem: " + e.getMessage(), e);
            summary.setFailedReason("Błąd czytelnoci formatowania z podziemi pliku: " + e.getLocalizedMessage());
            return summary;
        }

        db.runInTransaction(() -> {
            // 1. Bezpieczna infiltracja i scalanie Twojego grafiku (Shifts)
            List<Shift> existingShifts = db.shiftDao().getAllShiftsSync();
            java.util.Map<String, Shift> existingByKey = new java.util.HashMap<>();
            for (Shift s : existingShifts) {
                existingByKey.put(generateShiftKey(s), s);
            }
            int addedShifts = 0;
            int skippedShifts = 0;
            for (Shift s : backup.getShifts()) {
                s.setSourceType(resolveLegacySourceType(
                        s.getSourceType(), s.isManual(), s.getCategory(), s.getDescription()));
                s.setSourceId(s.getSourceId());
                String key = generateShiftKey(s);
                Shift existing = existingByKey.get(key);
                if (existing == null) {
                    // Wyjąć sztucznie zaaretowany identyfikator starego auto-increment z SQL-a ze zdmuchniętego pliku
                    s.setId(0);
                    db.shiftDao().insert(s);
                    existingByKey.put(key, s);
                    addedShifts++;
                } else {
                    boolean changed = false;
                    if (s.isReplacement() && !existing.isReplacement()) {
                        existing.setReplacement(true);
                        changed = true;
                    }
                    if (s.isManual() && !existing.isManual()) {
                        existing.setManual(true);
                        changed = true;
                    }
                    if (s.isClosingShift() && !existing.isClosingShift()) {
                        existing.setClosingShift(true);
                        changed = true;
                    }
                    if ((existing.getClosingCrew() == null || existing.getClosingCrew().trim().isEmpty())
                            && s.getClosingCrew() != null && !s.getClosingCrew().trim().isEmpty()) {
                        existing.setClosingCrew(s.getClosingCrew());
                        changed = true;
                    }
                    if (changed) {
                        db.shiftDao().update(existing);
                        addedShifts++;
                    } else {
                        skippedShifts++;
                    }
                }
            }
            summary.setShiftsAdded(addedShifts);
            summary.setShiftsSkipped(skippedShifts);

            // 2. Ekipa wszech-zmian (GlobalShifts - INSERT OR IGNORE + merge flag przy istniejącym rekordzie)
            int addedGlobal = 0;
            for (GlobalShift gs : backup.getGlobalShifts()) {
                gs.setId(0);
                gs.setStartTime(gs.getStartTime());
                gs.setEndTime(gs.getEndTime());
                gs.setSourceType(resolveLegacySourceType(
                        gs.getSourceType(), gs.isManuallyEdited() || gs.isDeleted(), gs.getCategory(), gs.getName()));
                gs.setSourceId(gs.getSourceId());
                long res = db.globalShiftDao().insertGlobalShift(gs);
                if (res != -1) {
                    addedGlobal++;
                } else if (gs.getStartTime() != null && !gs.getStartTime().isEmpty()) {
                    GlobalShift existing = db.globalShiftDao().getByUniqueKeyAndSource(
                            gs.getName(), gs.getDate(), gs.getStartTime(), gs.getEndTime(), gs.getSourceType());
                    if (existing == null) {
                        existing = db.globalShiftDao().getByUniqueKey(
                                gs.getName(), gs.getDate(), gs.getStartTime(), gs.getEndTime());
                    }
                    if (existing != null) {
                        boolean changed = false;
                        if (gs.isHasAlarm() && (!existing.isHasAlarm()
                                || existing.getAlarmOffsetMinutes() != gs.getAlarmOffsetMinutes())) {
                            existing.setHasAlarm(true);
                            existing.setAlarmOffsetMinutes(gs.getAlarmOffsetMinutes());
                            changed = true;
                        }
                        if (gs.isManuallyEdited() && !existing.isManuallyEdited()) {
                            existing.setManuallyEdited(true);
                            changed = true;
                        }
                        if (gs.isDeleted() && !existing.isDeleted()) {
                            existing.setDeleted(true);
                            changed = true;
                        }
                        if ((existing.getCategory() == null || "UNKNOWN".equals(existing.getCategory()))
                                && gs.getCategory() != null && !"UNKNOWN".equals(gs.getCategory())) {
                            existing.setCategory(gs.getCategory());
                            changed = true;
                        }
                        if (changed) {
                            db.globalShiftDao().updateGlobalShift(existing);
                            addedGlobal++;
                        }
                    }
                }
            }
            summary.setGlobalShiftsAdded(addedGlobal);

            // 3. Spis budżetowych miesięcy i podsumowań
            int addedReports = 0;
            for (MonthlyReport mr : backup.getMonthlyReports()) {
                MonthlyReport current = db.monthlyReportDao().getReportForMonthSync(mr.getMonthYear());
                if (current == null) {
                    db.monthlyReportDao().insert(mr);
                    addedReports++;
                }
            }
            summary.setReportsAdded(addedReports);

            // 4. Ewentualne wpisy ubytkowo-napiwkowe
            int addedLosses = 0;
            List<Loss> existingLosses = db.lossDao().getAllLossesSync();
            Set<String> lossKeys = new HashSet<>();
            for (Loss l : existingLosses) {
                lossKeys.add(l.getDate() + "_" + l.getAmount() + "_" + (l.getDescription() != null ? l.getDescription().trim() : ""));
            }
            for (Loss l : backup.getLosses()) {
                String lKey = l.getDate() + "_" + l.getAmount() + "_" + (l.getDescription() != null ? l.getDescription().trim() : "");
                if (!lossKeys.contains(lKey)) {
                    l.setId(0);
                    db.lossDao().insert(l);
                    lossKeys.add(lKey);
                    addedLosses++;
                }
            }
            summary.setLossesAdded(addedLosses);

            int addedTips = 0;
            List<Tip> existingTips = db.tipDao().getAllTipsSync();
            Set<String> tipKeys = new HashSet<>();
            for (Tip t : existingTips) {
                tipKeys.add(t.getDate() + "_" + t.getAmount() + "_" + (t.getDescription() != null ? t.getDescription().trim() : ""));
            }
            for (Tip t : backup.getTips()) {
                String tKey = t.getDate() + "_" + t.getAmount() + "_" + (t.getDescription() != null ? t.getDescription().trim() : "");
                if (!tipKeys.contains(tKey)) {
                    t.setId(0);
                    db.tipDao().insert(t);
                    tipKeys.add(tKey);
                    addedTips++;
                }
            }
            summary.setTipsAdded(addedTips);

            // 5. Historia stawek godzinowych (rate_history)
            for (com.asystent.kinowy.models.RateHistory rh : backup.getRateHistories()) {
                if (rh != null && rh.getActiveFrom() != null) {
                    if (db.rateHistoryDao().getByDate(rh.getActiveFrom()) == null) {
                        rh.setId(0);
                        db.rateHistoryDao().insert(rh);
                    }
                }
            }

            // 6. Słownik aktywnych pracowników (active_employees)
            if (!backup.getActiveEmployees().isEmpty()) {
                db.employeeDao().upsertAll(backup.getActiveEmployees());
            }
        });

        // 7. Przywrócenie ustawień użytkownika (SharedPreferences)
        if (context != null && !backup.getUserSettings().isEmpty()) {
            android.content.SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            android.content.SharedPreferences.Editor editor = prefs.edit();
            java.util.Map<String, Object> settings = backup.getUserSettings();
            if (settings.get("user_name") instanceof String) {
                String un = ((String) settings.get("user_name")).trim();
                if (!un.isEmpty()) editor.putString("user_name", un);
            }
            if (settings.get("hourly_rate") instanceof Number) {
                float hr = ((Number) settings.get("hourly_rate")).floatValue();
                if (hr > 0f) editor.putFloat("hourly_rate", hr);
            }
            if (settings.get("monthly_hours_goal") instanceof Number) {
                int mg = ((Number) settings.get("monthly_hours_goal")).intValue();
                if (mg > 0) editor.putInt("monthly_hours_goal", mg);
            }
            if (settings.get("monthly_goal_pln") instanceof Number) {
                float gp = ((Number) settings.get("monthly_goal_pln")).floatValue();
                if (gp > 0f) editor.putFloat("monthly_goal_pln", gp);
            }
            if (settings.get("notify_before_minutes") instanceof Number) {
                int nb = ((Number) settings.get("notify_before_minutes")).intValue();
                if (nb >= 0) editor.putInt("notify_before_minutes", nb);
            }
            if (settings.get("preferred_role") instanceof String) {
                String pr = ((String) settings.get("preferred_role")).trim();
                if (!pr.isEmpty()) editor.putString("preferred_role", pr);
            }
            editor.apply();
        }

        // 8. Odtwórz zaplanowane budziki i powiadomienia po przywróceniu kopii
        if (context != null) {
            int alarmFailures = 0;
            boolean scheduleError = false;
            try {
                String userName = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .getString("user_name", "");
                List<GlobalShift> activeAlarms = db.globalShiftDao().getUserShiftsWithAlarms(
                        userName != null ? userName.trim() : "");
                if (activeAlarms != null) {
                    for (GlobalShift shift : activeAlarms) {
                        try {
                            com.asystent.kinowy.alarm.AlarmScheduler.scheduleOneOffAlarm(context, shift);
                        } catch (Exception e) {
                            alarmFailures++;
                            Log.w(TAG, "Nie udało się odtworzyć alarmu dla " + shift.getDate() + " " + shift.getStartTime(), e);
                        }
                    }
                }
                List<Shift> allRestoredShifts = db.shiftDao().getAllShiftsSync();
                if (allRestoredShifts != null && !allRestoredShifts.isEmpty()) {
                    com.asystent.kinowy.notifications.NotificationScheduler.scheduleAlarms(context, allRestoredShifts);
                }
            } catch (Exception e) {
                scheduleError = true;
                Log.w(TAG, "Błąd podczas odtwarzania alarmów i powiadomień po przywróceniu kopii", e);
            }
            if (alarmFailures > 0 || scheduleError) {
                summary.setAlarmWarning(alarmFailures > 0
                        ? "Nie udało się ponownie zaplanować " + alarmFailures + " budzików. Sprawdź uprawnienia dokładnych alarmów i zsynchronizuj budzik."
                        : "Dane przywrócono, ale odtworzenie alarmów lub powiadomień nie powiodło się. Sprawdź uprawnienia i ustawienia budzika.");
            }
        }

        summary.setSuccess(true);
        Log.d(TAG, "Reanimacja w całości wyliczona i osadzona pomyślnie z tarczą! Podsumowanie importowe: " + summary.toUserFriendlySummary());
        return summary;
    }

    private static String resolveLegacySourceType(String rawSource, boolean isManual, String category, String nameOrDesc) {
        if (rawSource != null && !rawSource.trim().isEmpty()
                && !GlobalShift.SOURCE_UNKNOWN.equals(rawSource.trim())) {
            return rawSource.trim();
        }
        if (isManual) {
            return GlobalShift.SOURCE_MANUAL;
        }
        String upperCat = category != null ? category.trim().toUpperCase(java.util.Locale.ROOT) : "";
        String info = nameOrDesc != null ? nameOrDesc : "";
        if ("OPEN".equals(upperCat) || "ZAMEK".equals(upperCat) || "MIĘDZYZMIANA".equals(upperCat)
                || info.contains("(TL)") || info.contains("(Manager)") || info.contains("(Deputy)")) {
            return GlobalShift.SOURCE_EXCEL_OFFICE;
        }
        return GlobalShift.SOURCE_EXCEL_STAFF;
    }

    private String generateShiftKey(Shift s) {
        if (s == null) return "|||";
        String date = s.getDate() != null ? s.getDate().trim() : "";
        String start = s.getStartTime() != null ? s.getStartTime().trim() : "";
        String end = s.getEndTime() != null ? s.getEndTime().trim() : "";
        String category = s.getCategory() != null ? s.getCategory().trim().toUpperCase(Locale.ROOT) : "";
        return date + "|" + start + "|" + end + "|" + category;
    }

    /**
     * Wzorcowa pigułka statystyk o efektach wariantu bezbłędnej infiltracji spoin w bazie.
     */
    public static class RestoreSummary {
        private boolean success = false;
        private String failedReason = null;
        private String alarmWarning = null;
        private int shiftsAdded;
        private int shiftsSkipped;
        private int globalShiftsAdded;
        private int reportsAdded;
        private int lossesAdded;
        private int tipsAdded;

        public boolean isSuccess() { return success; }
        public void setSuccess(boolean success) { this.success = success; }

        public String getFailedReason() { return failedReason; }
        public void setFailedReason(String failedReason) { this.failedReason = failedReason; }

        public String getAlarmWarning() { return alarmWarning; }
        public void setAlarmWarning(String alarmWarning) { this.alarmWarning = alarmWarning; }

        public int getShiftsAdded() { return shiftsAdded; }
        public void setShiftsAdded(int shiftsAdded) { this.shiftsAdded = shiftsAdded; }

        public int getShiftsSkipped() { return shiftsSkipped; }
        public void setShiftsSkipped(int shiftsSkipped) { this.shiftsSkipped = shiftsSkipped; }

        public int getGlobalShiftsAdded() { return globalShiftsAdded; }
        public void setGlobalShiftsAdded(int globalShiftsAdded) { this.globalShiftsAdded = globalShiftsAdded; }

        public int getReportsAdded() { return reportsAdded; }
        public void setReportsAdded(int reportsAdded) { this.reportsAdded = reportsAdded; }

        public int getLossesAdded() { return lossesAdded; }
        public void setLossesAdded(int lossesAdded) { this.lossesAdded = lossesAdded; }

        public int getTipsAdded() { return tipsAdded; }
        public void setTipsAdded(int tipsAdded) { this.tipsAdded = tipsAdded; }

        public String toUserFriendlySummary() {
            if (!success) {
                return "Błąd przywracania z kopii: " + (failedReason != null ? failedReason : "Nieznana awaria pliku");
            }
            String baseSummary = String.format(Locale.getDefault(),
                "🎉 Kopia bezpiecznie wczytana w mgnieniu oka!\n\n" +
                "➕ Przywrócone zmiany robocze: %d\n" +
                "⏭ Pominięte duplikaty z Twoich dat: %d\n" +
                "🍿 Zapisy współpracowników: +%d\n" +
                "📊 Odnowione zestawienia budżetu: +%d\n\n" +
                "Twoje dotychczasowe zmiany są nienaruszone!", 
                shiftsAdded, shiftsSkipped, globalShiftsAdded, reportsAdded);
            if (alarmWarning != null && !alarmWarning.isEmpty()) {
                return baseSummary + "\n\n⚠️ " + alarmWarning;
            }
            return baseSummary;
        }
    }
}
