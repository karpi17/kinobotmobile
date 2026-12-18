package com.asystent.kinowy.viewmodel;

import android.app.Application;
import android.util.Base64;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.lifecycle.AndroidViewModel;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MediatorLiveData;
import androidx.lifecycle.MutableLiveData;

import com.asystent.kinowy.models.Loss;
import com.asystent.kinowy.models.ActiveEmployee;
import com.asystent.kinowy.models.GlobalShift;
import com.asystent.kinowy.models.ScheduleImportLog;
import com.asystent.kinowy.models.Shift;
import com.asystent.kinowy.models.Tip;
import com.asystent.kinowy.network.ExcelParsingService;
import com.asystent.kinowy.repository.GmailRepository;
import com.asystent.kinowy.repository.LossRepository;
import com.asystent.kinowy.repository.ShiftRepository;
import com.asystent.kinowy.repository.TipRepository;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;

/**
 * Główny ViewModel aplikacji Asystent Kinowy.
 * <p>
 * Łączy trzy repozytoria i wystawia dane z bazy danych
 * jako {@link LiveData} do warstwy UI. Zarządza:
 * <ul>
 *   <li>Przekazywaniem tokena OAuth do {@link GmailRepository}</li>
 *   <li>Synchronizacją grafiku: Gmail → Excel parser → Room DB</li>
 *   <li>Obliczaniem wypłaty za bieżący miesiąc</li>
 * </ul>
 */
public class MainViewModel extends AndroidViewModel {

    private static final String TAG = "MainViewModel";
    /** Limit maili do przeskanowania podczas synchronizacji grafiku. */
    private static final int MAX_EMAILS_TO_SCAN = 15;

    // ─── Repozytoria ─────────────────────────────────────────────────────

    private final ShiftRepository shiftRepository;
    private final LossRepository lossRepository;
    private final TipRepository tipRepository;
    private final GmailRepository gmailRepository;

    // ─── Serwisy ─────────────────────────────────────────────────────────

    private final ExcelParsingService excelParsingService;
    private final com.asystent.kinowy.db.EmployeeDao employeeDao;
    private final com.asystent.kinowy.db.GlobalShiftDao globalShiftDao;
    private final com.asystent.kinowy.db.ImportLogDao importLogDao;
    private final com.asystent.kinowy.db.RateHistoryDao rateHistoryDao;
    private final ExecutorService executor;

    // ─── LiveData ────────────────────────────────────────────────────────

    private final MutableLiveData<com.asystent.kinowy.parsers.ScheduleParseResult> pendingImport;
    private final LiveData<List<Shift>> allShifts;
    private final MediatorLiveData<List<Shift>> monthlyShifts;
    private final MediatorLiveData<Shift> nextShift;
    private final LiveData<List<Loss>> allLosses;
    private final LiveData<List<Tip>> allTips;
    private final MutableLiveData<String> syncStatus;

    // --- Kategoryzacja ---
    private final MediatorLiveData<List<Shift>> unknownShifts;

    // --- Raporty ---
    private final MutableLiveData<String> missingReportAlert;

    // --- AutoComplete ekipa zamykająca (V3: z global_shifts) ---
    private final LiveData<List<String>> closingCrewSuggestions;

    // --- Współpracownicy najbliższej zmiany (overlap z global_shifts) ---
    private final MediatorLiveData<String> nextShiftCoworkers;

    // --- Strażnik BHP ---
    private final MediatorLiveData<List<com.asystent.kinowy.models.BhpAlert>> bhpAlerts;

    // --- KinoBot Wrapped ---
    private final MutableLiveData<com.asystent.kinowy.models.YearlyStats> yearlyStats;

    // ─── Finanse ─────────────────────────────────────────────────────────

    private final MutableLiveData<Float> hourlyRateLive;
    private final MutableLiveData<Integer> monthlyHoursGoal;
    /** Cel finansowy miesiąca w PLN — ustawiany z ProfileFragment. */
    private final MutableLiveData<Float> monthlyGoalPLN;
    private final MediatorLiveData<PayrollInfo> monthlyPayroll;
    private final MediatorLiveData<List<Loss>> monthlyLosses;
    private final MediatorLiveData<List<Tip>> monthlyTips;
    /** LiveData z historią stawek (do wyświetlenia na liście w ProfileFragment). */
    private final LiveData<List<com.asystent.kinowy.models.RateHistory>> allRates;
    private final MutableLiveData<YearMonth> currentSelectedMonth;


    /** Nazwisko użytkownika w grafiku (ustawiane z ustawień / po rejestracji) */
    private String targetUserName;

    // ─── Konstruktor ─────────────────────────────────────────────────────
    public LiveData<Float> getHourlyRateLive() {
        return hourlyRateLive;
    }
    public MainViewModel(@NonNull Application application) {
        super(application);
        currentSelectedMonth = new MutableLiveData<>(java.time.YearMonth.now());
        shiftRepository = new ShiftRepository(application);
        lossRepository = new LossRepository(application);
        tipRepository = new TipRepository(application);
        gmailRepository = new GmailRepository();
        excelParsingService = new ExcelParsingService();
        com.asystent.kinowy.db.AppDatabase db = com.asystent.kinowy.db.AppDatabase.getInstance(getApplication());
        employeeDao = db.employeeDao();
        globalShiftDao = db.globalShiftDao();
        importLogDao = db.importLogDao();
        rateHistoryDao = db.rateHistoryDao();
        executor = Executors.newSingleThreadExecutor();

        pendingImport = new MutableLiveData<>();
        allShifts = shiftRepository.getAllShifts();
        monthlyShifts = new MediatorLiveData<>();
        nextShift = new MediatorLiveData<>();
        allLosses = lossRepository.getAllLosses();
        allTips = tipRepository.getAllTips();
        syncStatus = new MutableLiveData<>();
        unknownShifts = new MediatorLiveData<>();
        missingReportAlert = new MutableLiveData<>();
        closingCrewSuggestions = employeeDao.getAllActiveEmployeeNames();
        nextShiftCoworkers = new MediatorLiveData<>();
        bhpAlerts = new MediatorLiveData<>();
        yearlyStats = new MutableLiveData<>();

        // ─── Finanse ────────────────────────────────────────────────────────
        hourlyRateLive = new MutableLiveData<>(0f);
        monthlyHoursGoal = new MutableLiveData<>(100);
        monthlyGoalPLN = new MutableLiveData<>(0f);
        monthlyPayroll = new MediatorLiveData<>();
        monthlyLosses = new MediatorLiveData<>();
        monthlyTips = new MediatorLiveData<>();
        allRates = rateHistoryDao.getAllRates();

        // Seed: jeśli tabela rate_history jest pusta, wstaw bieżącą stawkę z SharedPreferences
        // jako pierwszy historyczny punkt, żeby stare obliczenia działały poprawnie.
        executor.execute(() -> {
            if (rateHistoryDao.countAll() == 0) {
                android.content.SharedPreferences prefs = application
                        .getSharedPreferences("asystent_kinowy_prefs", android.content.Context.MODE_PRIVATE);
                float savedRate = prefs.getFloat("hourly_rate", 0f);
                if (savedRate > 0) {
                    // Wstaw stawkę z datą początkową (obejmuje całą historię danych w bazie)
                    com.asystent.kinowy.models.RateHistory seed = new com.asystent.kinowy.models.RateHistory(
                            "2020-01-01", savedRate, "Stawka początkowa (migrated)"
                    );
                    rateHistoryDao.insert(seed);
                    Log.d(TAG, "✅ Seed stawki: " + savedRate + " PLN/h od 2020-01-01");
                }
            }
        });

        // Synchronizacja słownika active_employees z global_shifts (odświeżenie dat, ról i aktywności)
        executor.execute(() -> {
            try {
                List<GlobalShift> allGlobal = globalShiftDao.getAllGlobalShiftsSync();
                if (allGlobal != null && !allGlobal.isEmpty()) {
                    java.util.Map<String, String> latestDatePerEmp = new java.util.HashMap<>();
                    java.util.Map<String, String> originalNameMap = new java.util.HashMap<>();
                    java.util.Set<String> tlEmployees = new java.util.HashSet<>();
                    String maxGlobalDate = "2000-01-01";

                    for (GlobalShift gs : allGlobal) {
                        if (gs.getName() == null || gs.getName().trim().isEmpty() || gs.isDeleted()) continue;
                        String name = gs.getName().trim();
                        String key = name.toLowerCase(java.util.Locale.ROOT);
                        originalNameMap.put(key, name);

                        String date = gs.getDate();
                        if (date != null) {
                            if (date.compareTo(maxGlobalDate) > 0) maxGlobalDate = date;
                            String prev = latestDatePerEmp.get(key);
                            if (prev == null || date.compareTo(prev) > 0) {
                                latestDatePerEmp.put(key, date);
                            }
                        }
                        if (com.asystent.kinowy.utils.ReplacementFinder.isLeadershipCategory(gs.getCategory())
                                || com.asystent.kinowy.utils.ReplacementFinder.isLeadershipCategory(name)) {
                            tlEmployees.add(key);
                        }
                    }

                    // Normalizacja zapisanych zmian użytkownika: nazewnictwo OPEN / ZAMEK / MIĘDZYZMIANA
                    // oraz przeliczenie closingCrew wyłącznie na podstawie faktycznego nakładania godzin
                    android.content.SharedPreferences userPrefs = application
                            .getSharedPreferences("asystent_kinowy_prefs", android.content.Context.MODE_PRIVATE);
                    String myUserName = userPrefs.getString("user_name", "Kacper").trim();
                    List<Shift> existingShifts = com.asystent.kinowy.db.AppDatabase.getInstance(application)
                            .shiftDao().getAllShiftsSync();
                    if (existingShifts != null) {
                        for (Shift s : existingShifts) {
                            if (s == null || s.getDate() == null) continue;
                            boolean isWork = s.isWorkDay()
                                    && s.getStartTime() != null && !s.getStartTime().trim().isEmpty()
                                    && s.getEndTime() != null && !s.getEndTime().trim().isEmpty()
                                    && !"WOLNE".equalsIgnoreCase(s.getCategory())
                                    && !"WOLNE".equalsIgnoreCase(s.getDescription());
                            if (isWork) {
                                String newType = com.asystent.kinowy.utils.ShiftUtils.resolveShiftType(
                                        s.getStartTime(), s.getEndTime(), s.getCategory());
                                List<GlobalShift> dayGs = globalShiftDao.getShiftsByDate(s.getDate());
                                String newCrew = com.asystent.kinowy.utils.ShiftUtils.buildOverlappingCrewString(
                                        s.getStartTime(), s.getEndTime(), newType, myUserName, dayGs);
                                boolean needsUpdate = false;
                                if (!newType.equals(s.getCategory())) {
                                    s.setCategory(newType);
                                    needsUpdate = true;
                                }
                                if (s.getDescription() == null || s.getDescription().isEmpty()
                                        || "OBSŁUGA".equalsIgnoreCase(s.getDescription())
                                        || "TL".equalsIgnoreCase(s.getDescription())
                                        || s.getDescription().matches("^[0-9\\s]+$")) {
                                    s.setDescription(newType);
                                    needsUpdate = true;
                                }
                                if (s.getClosingCrew() == null || !newCrew.equals(s.getClosingCrew())) {
                                    s.setClosingCrew(newCrew);
                                    needsUpdate = true;
                                }
                                if (needsUpdate) {
                                    com.asystent.kinowy.db.AppDatabase.getInstance(application)
                                            .shiftDao().update(s);
                                }
                            } else if (s.getClosingCrew() != null && !s.getClosingCrew().isEmpty()) {
                                s.setClosingCrew("");
                                com.asystent.kinowy.db.AppDatabase.getInstance(application)
                                        .shiftDao().update(s);
                            }
                        }
                    }

                    String activeCutoff = "2000-01-01";
                    try {
                        java.time.LocalDate maxDate = java.time.LocalDate.parse(maxGlobalDate);
                        activeCutoff = maxDate.minusDays(45).toString();
                    } catch (Exception ignored) {}

                    List<ActiveEmployee> currentDbEmployees = employeeDao.getAllEmployeesSync();
                    java.util.Map<String, ActiveEmployee> existingMap = new java.util.HashMap<>();
                    if (currentDbEmployees != null) {
                        for (ActiveEmployee ae : currentDbEmployees) {
                            existingMap.put(ae.getName().toLowerCase(java.util.Locale.ROOT), ae);
                        }
                    }

                    for (java.util.Map.Entry<String, String> entry : latestDatePerEmp.entrySet()) {
                        String key = entry.getKey();
                        String properName = originalNameMap.get(key);
                        String lastDate = entry.getValue();
                        boolean isRecent = lastDate.compareTo(activeCutoff) >= 0;
                        boolean isTL = tlEmployees.contains(key);

                        ActiveEmployee ae = existingMap.get(key);
                        if (ae == null) {
                            ae = new ActiveEmployee(properName, isRecent,
                                    isTL ? ActiveEmployee.ROLE_TL : ActiveEmployee.ROLE_EMPLOYEE, lastDate);
                            employeeDao.upsert(ae);
                        } else {
                            boolean changed = false;
                            if (ae.getLastSeenDate() == null || ae.getLastSeenDate().compareTo(lastDate) < 0) {
                                ae.setLastSeenDate(lastDate);
                                changed = true;
                            }
                            if (isTL && !ae.isLeadership()) {
                                ae.setRole(ActiveEmployee.ROLE_TL);
                                changed = true;
                            }
                            if (changed) {
                                employeeDao.update(ae);
                            }
                        }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Błąd podczas synchronizacji pracowników: " + e.getMessage());
            }
        });

        setupNextShiftComputation();
        setupPayrollCalculation();
        setupMonthlyLosses();
        setupMonthlyTips();
        setupMonthlyShifts();
        setupUnknownShifts();
        checkMissingMonthlyReport();
        setupBhpAlerts();
    }

    public LiveData<List<com.asystent.kinowy.models.BhpAlert>> getBhpAlerts() {
        return bhpAlerts;
    }

    public LiveData<com.asystent.kinowy.models.YearlyStats> getYearlyStats() {
        return yearlyStats;
    }

    public void calculateStatistics(String year) {
        executor.execute(() -> {
            com.asystent.kinowy.db.AppDatabase db = com.asystent.kinowy.db.AppDatabase.getInstance(getApplication());
            List<Shift> shiftsSnapshot = db.shiftDao().getAllShiftsSync();
            List<GlobalShift> gsSnapshot = globalShiftDao.getAllGlobalShiftsSync();
            List<Loss> lossesSnapshot = db.lossDao().getAllLossesSync();
            List<Tip> tipsSnapshot = db.tipDao().getAllTipsSync();
            List<com.asystent.kinowy.models.RateHistory> ratesSnapshot = rateHistoryDao.getAllRatesSync();
            android.content.SharedPreferences prefs = getApplication()
                    .getSharedPreferences("asystent_kinowy_prefs", android.content.Context.MODE_PRIVATE);
            String currentUserName = prefs.getString("user_name", targetUserName != null ? targetUserName : "");
            com.asystent.kinowy.models.YearlyStats stats = com.asystent.kinowy.utils.StatisticsCalculator.calculate(
                    year, shiftsSnapshot, gsSnapshot, lossesSnapshot, tipsSnapshot, ratesSnapshot, currentUserName
            );
            yearlyStats.postValue(stats);
        });
    }

    private void setupBhpAlerts() {
        bhpAlerts.addSource(allShifts, shifts -> recalculateBhpAlerts());
        bhpAlerts.addSource(currentSelectedMonth, month -> recalculateBhpAlerts());
    }

    private void recalculateBhpAlerts() {
        List<Shift> shifts = allShifts.getValue();
        if (shifts == null) {
            bhpAlerts.setValue(new ArrayList<>());
            return;
        }
        YearMonth selected = currentSelectedMonth.getValue();
        if (selected == null) selected = YearMonth.now();

        String monthStart = selected.atDay(1).toString();
        String monthEnd = selected.atEndOfMonth().toString();
        // Pobieramy zmiany z zapasem 7 dni wstecz przed analizowanym miesiącem (przełom miesiąca dla Clopen/Maraton/Overtime)
        String lookbackDate = selected.atDay(1).minusDays(7).toString();

        List<Shift> filtered = new ArrayList<>();
        for (Shift s : shifts) {
            if (s.getDate() != null
                    && s.getDate().compareTo(lookbackDate) >= 0
                    && s.getDate().compareTo(monthEnd) <= 0) {
                filtered.add(s);
            }
        }

        List<com.asystent.kinowy.models.BhpAlert> rawAlerts = com.asystent.kinowy.utils.BhpGuard.checkSchedule(filtered);
        List<com.asystent.kinowy.models.BhpAlert> relevantAlerts = new ArrayList<>();
        for (com.asystent.kinowy.models.BhpAlert alert : rawAlerts) {
            String alertDate = alert.getDate();
            if (alertDate != null && !alertDate.isEmpty()
                    && alertDate.compareTo(monthStart) >= 0
                    && alertDate.compareTo(monthEnd) <= 0) {
                relevantAlerts.add(alert);
            }
        }
        bhpAlerts.setValue(relevantAlerts);
    }

    // ═══════════════════════════════════════════════════════════════════════
    // PAYROLL — logika obliczania wypłaty
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * Obiekt podsumowania wypłaty za bieżący miesiąc.
     * Faza 4: Rozszerzony o informacje o celu finansowym oraz godzinach nocnych (22:00–06:00).
     */
    public static class RateBreakdown {
        public final float rate;
        public final double hours;
        public final double earned;
        public RateBreakdown(float rate, double hours, double earned) {
            this.rate = rate; this.hours = hours; this.earned = earned;
        }
    }

    public static class PayrollInfo {
        private final double totalHours;
        private final double nightHours;   // łączna liczba godzin nocnych (22:00–06:00)
        private final float hourlyRate;    // ostatnia obowiązująca stawka (do symulacji)
        private final double totalLosses;
        private final double totalTips;
        private final double netPay;
        private final float goalPLN;       // cel miesiączny w PLN
        private final int goalProgress;    // procent realizacji celu (0–100)
        private final double missingPLN;   // ile PLN brakuje do celu
        private final double missingHours; // ile godzin brakuje do celu
        private final List<RateBreakdown> breakdown; // rozbicie godzin na stawki

        public PayrollInfo(double totalHours, float hourlyRate, double totalLosses,
                           double totalTips, float goalPLN) {
            this(totalHours, 0.0, hourlyRate, (totalHours * hourlyRate), totalLosses, totalTips, goalPLN, new java.util.ArrayList<>());
        }

        /** Konstruktor z wyliczoną sumą (Per-Shift, różne stawki). */
        public PayrollInfo(double totalHours, float latestRate, double earnedGross,
                           double totalLosses, double totalTips, float goalPLN, List<RateBreakdown> breakdown) {
            this(totalHours, 0.0, latestRate, earnedGross, totalLosses, totalTips, goalPLN, breakdown);
        }

        /** Konstruktor z wyliczoną sumą (Per-Shift) oraz godzinami nocnymi (22:00–06:00). */
        public PayrollInfo(double totalHours, double nightHours, float latestRate, double earnedGross,
                           double totalLosses, double totalTips, float goalPLN, List<RateBreakdown> breakdown) {
            this.totalHours = totalHours;
            this.nightHours = nightHours;
            this.hourlyRate = latestRate;
            this.totalLosses = totalLosses;
            this.totalTips = totalTips;
            this.netPay = com.asystent.kinowy.utils.PayrollCalculator.calculateNetWithDeductions(earnedGross, totalLosses, totalTips);
            this.goalPLN = goalPLN;
            this.goalProgress = com.asystent.kinowy.utils.PayrollCalculator.calculateGoalProgress(netPay, goalPLN);
            this.missingPLN = com.asystent.kinowy.utils.PayrollCalculator.calculateMissingPLN(netPay, goalPLN);
            this.missingHours = com.asystent.kinowy.utils.PayrollCalculator.calculateMissingHours(missingPLN, latestRate);
            this.breakdown = breakdown;
        }

        public double getTotalHours() { return totalHours; }
        public double getNightHours() { return nightHours; }
        public float getHourlyRate() { return hourlyRate; }
        public double getTotalLosses() { return totalLosses; }
        public double getTotalTips() { return totalTips; }
        public double getNetPay() { return netPay; }
        public float getGoalPLN() { return goalPLN; }
        public int getGoalProgress() { return goalProgress; }
        public double getMissingPLN() { return missingPLN; }
        public double getMissingHours() { return missingHours; }
        public List<RateBreakdown> getBreakdown() { return breakdown; }
    }

    /**
     * Konfiguruje MediatorLiveData, który reaguje na zmiany w:
     * allShifts, allLosses, allTips, allRates, hourlyRateLive, monthlyGoalPLN oraz currentSelectedMonth
     * — i przelicza wypłatę za bieżący miesiąc.
     */
    private void setupPayrollCalculation() {
        monthlyPayroll.addSource(allShifts, shifts -> recalculatePayroll());
        monthlyPayroll.addSource(allLosses, losses -> recalculatePayroll());
        monthlyPayroll.addSource(allTips, tips -> recalculatePayroll());
        monthlyPayroll.addSource(allRates, rates -> recalculatePayroll());
        monthlyPayroll.addSource(hourlyRateLive, rate -> recalculatePayroll());
        monthlyPayroll.addSource(currentSelectedMonth, month -> recalculatePayroll());
        monthlyPayroll.addSource(monthlyGoalPLN, goal -> recalculatePayroll());
    }

    /**
     * Konfiguruje MediatorLiveData filtrujący straty z wybranego miesiąca.
     */
    private void setupMonthlyLosses() {
        monthlyLosses.addSource(allLosses, losses -> updateMonthlyLosses(losses));
        monthlyLosses.addSource(currentSelectedMonth, month -> updateMonthlyLosses(allLosses.getValue()));
    }

    private void updateMonthlyLosses(List<Loss> losses) {
        if (losses == null) {
            monthlyLosses.setValue(new ArrayList<>());
            return;
        }
        String currentMonthPrefix = getCurrentMonthPrefix();
        List<Loss> filtered = new ArrayList<>();
        for (Loss loss : losses) {
            if (loss.getDate() != null && loss.getDate().startsWith(currentMonthPrefix)) {
                filtered.add(loss);
            }
        }
        monthlyLosses.setValue(filtered);
    }

    /**
     * Konfiguruje MediatorLiveData filtrujący zmiany z wybranego miesiąca.
     */
    private void setupMonthlyShifts() {
        monthlyShifts.addSource(allShifts, shifts -> updateMonthlyShifts(shifts));
        monthlyShifts.addSource(currentSelectedMonth, month -> updateMonthlyShifts(allShifts.getValue()));
    }

    private void updateMonthlyShifts(List<Shift> shifts) {
        if (shifts == null) {
            monthlyShifts.setValue(new ArrayList<>());
            return;
        }
        String currentMonthPrefix = getCurrentMonthPrefix();
        List<Shift> filtered = new ArrayList<>();
        for (Shift shift : shifts) {
            if (shift.getDate() != null && shift.getDate().startsWith(currentMonthPrefix)) {
                filtered.add(shift);
            }
        }
        monthlyShifts.setValue(filtered);
    }

    private void setupMonthlyTips() {
        monthlyTips.addSource(allTips, tips -> updateMonthlyTips(tips));
        monthlyTips.addSource(currentSelectedMonth, month -> updateMonthlyTips(allTips.getValue()));
    }

    private void updateMonthlyTips(List<Tip> tips) {
        if (tips == null) {
            monthlyTips.setValue(new ArrayList<>());
            return;
        }
        String currentMonthPrefix = getCurrentMonthPrefix();
        List<Tip> filtered = new ArrayList<>();
        for (Tip tip : tips) {
            if (tip.getDate() != null && tip.getDate().startsWith(currentMonthPrefix)) {
                filtered.add(tip);
            }
        }
        monthlyTips.setValue(filtered);
    }

    private void setupNextShiftComputation() {
        nextShift.addSource(allShifts, shifts -> {
            if (shifts == null || shifts.isEmpty()) {
                nextShift.setValue(null);
                return;
            }
            java.time.LocalDateTime now = java.time.LocalDateTime.now();
            Shift upcoming = null;
            java.time.LocalDateTime upcomingTime = null;

            for (Shift shift : shifts) {
                if (shift.isReplacement()) continue;
                if ("WOLNE".equalsIgnoreCase(shift.getCategory()) || "WOLNE".equalsIgnoreCase(shift.getDescription())) continue;
                if (shift.getDate() == null || shift.getStartTime() == null
                        || shift.getEndTime() == null) continue;
                if (shift.getStartTime().trim().isEmpty() || shift.getEndTime().trim().isEmpty()) continue;
                try {
                    java.time.LocalDate date = java.time.LocalDate.parse(shift.getDate());
                    LocalTime startLt = LocalTime.parse(shift.getStartTime());
                    LocalTime endLt   = LocalTime.parse(shift.getEndTime());

                    java.time.LocalDateTime shiftStart = java.time.LocalDateTime.of(date, startLt);
                    java.time.LocalDateTime shiftEnd   = java.time.LocalDateTime.of(date, endLt);

                    // Obsługa nocki: jeśli koniec jest przed startem, zmiana kończy się następnego dnia
                    if (endLt.isBefore(startLt)) {
                        shiftEnd = shiftEnd.plusDays(1);
                    }

                    // Uwzględniamy zmiany które jeszcze się nie skończyły (trwające lub przyszłe)
                    if (shiftEnd.isAfter(now)) {
                        if (upcomingTime == null || shiftStart.isBefore(upcomingTime)) {
                            upcomingTime = shiftStart;
                            upcoming = shift;
                        }
                    }
                } catch (Exception ignored) { }
            }
            nextShift.setValue(upcoming);
        });

        // ─── Overlap: przelicz współpracowników gdy zmienia się nextShift ───
        nextShiftCoworkers.addSource(nextShift, shift -> {
            if (shift == null || shift.getDate() == null
                    || shift.getStartTime() == null || shift.getEndTime() == null) {
                nextShiftCoworkers.setValue(null);
                return;
            }
            executor.execute(() -> {
                List<GlobalShift> dailyShifts = globalShiftDao.getShiftsByDate(shift.getDate());
                List<GlobalShift> overlapping = com.asystent.kinowy.utils.ShiftUtils
                        .getOverlappingShifts(shift.getStartTime(), shift.getEndTime(), dailyShifts);

                // Odfiltruj własne imię z listy współpracowników
                android.content.SharedPreferences prefs = getApplication()
                        .getSharedPreferences("asystent_kinowy_prefs", android.content.Context.MODE_PRIVATE);
                String myName = prefs.getString("user_name", "Kacper").trim();
                if (overlapping != null && !overlapping.isEmpty()) {
                    List<GlobalShift> filtered = new java.util.ArrayList<>();
                    for (GlobalShift gs : overlapping) {
                        if (!com.asystent.kinowy.utils.ShiftUtils.isSelfShift(
                                gs, myName, shift.getStartTime(), shift.getEndTime())) {
                            filtered.add(gs);
                        }
                    }
                    overlapping = filtered;
                }

                String formatted = com.asystent.kinowy.utils.ShiftUtils
                        .formatOverlappingShifts(overlapping);
                nextShiftCoworkers.postValue(formatted);
            });
        });
    }

    /**
     * Przelicza wypłatę wg logiki Per-Shift.
     * Każda zmiana jest mnożona przez stawkę obowiązującą w JEJ DNIU.
     * Dzięki temu podwyżka w trakcie miesiąca jest poprawnie uwzględniana,
     * a latestRate wskazuje aktualną stawkę obowiązującą na koniec wybranego miesiąca (po podwyżce).
     */
    private void recalculatePayroll() {
        final List<Shift> shifts  = allShifts.getValue();
        final List<Loss>  losses  = allLosses.getValue();
        final List<Tip>   tips    = allTips.getValue();
        final float goalPLN       = monthlyGoalPLN.getValue() != null ? monthlyGoalPLN.getValue() : 0f;
        final float fallbackRate  = hourlyRateLive.getValue() != null ? hourlyRateLive.getValue() : 0f;
        final YearMonth selectedYm = currentSelectedMonth.getValue() != null ? currentSelectedMonth.getValue() : YearMonth.now();
        final String monthPrefix  = String.format(Locale.US, "%04d-%02d", selectedYm.getYear(), selectedYm.getMonthValue());
        final String endOfMonthDate = selectedYm.atEndOfMonth().toString();

        executor.execute(() -> {
            // ─── Per-Shift: każda zmiana × jej stawka ───────────────────────────
            double totalHours = 0;
            double totalNightHours = 0;
            double earnedGross = 0;
            List<RateBreakdown> breakdown = new java.util.ArrayList<>();

            float monthRate = rateHistoryDao.getRateForDate(endOfMonthDate);
            if (monthRate <= 0) {
                monthRate = rateHistoryDao.getLatestRate();
            }
            float latestRate = monthRate > 0 ? monthRate : fallbackRate;

            if (shifts != null) {
                java.util.Map<Float, Double> hoursByRate = new java.util.HashMap<>();
                for (Shift shift : shifts) {
                    if (shift.getDate() == null || !shift.getDate().startsWith(monthPrefix)) continue;
                    double shiftHours = calculateShiftHours(shift);
                    if (shiftHours <= 0) continue;
                    totalHours += shiftHours;
                    totalNightHours += com.asystent.kinowy.utils.PayrollCalculator.calculateNightHours(
                            shift.getStartTime(), shift.getEndTime());
                    float rateForShift = rateHistoryDao.getRateForDate(shift.getDate());
                    if (rateForShift <= 0) rateForShift = latestRate;
                    earnedGross += shiftHours * rateForShift;

                    hoursByRate.put(rateForShift, hoursByRate.getOrDefault(rateForShift, 0.0) + shiftHours);
                }

                for (java.util.Map.Entry<Float, Double> entry : hoursByRate.entrySet()) {
                    breakdown.add(new RateBreakdown(entry.getKey(), entry.getValue(), entry.getKey() * entry.getValue()));
                }
                breakdown.sort((a, b) -> Float.compare(b.rate, a.rate));
            }

            // ─── Suma strat z bieżącego miesiąca ────────────────────────────────
            double totalLosses = 0;
            if (losses != null) {
                for (Loss loss : losses) {
                    if (loss.getDate() != null && loss.getDate().startsWith(monthPrefix)) {
                        totalLosses += loss.getAmount();
                    }
                }
            }

            // ─── Suma napiwków z bieżącego miesiąca ─────────────────────────────
            double totalTips = 0;
            if (tips != null) {
                for (Tip tip : tips) {
                    if (tip.getDate() != null && tip.getDate().startsWith(monthPrefix)) {
                        totalTips += tip.getAmount();
                    }
                }
            }

            // postValue() — thread-safe, można wołać z tła
            monthlyPayroll.postValue(new PayrollInfo(
                    totalHours, totalNightHours, latestRate, earnedGross, totalLosses, totalTips, goalPLN, breakdown));
        });
    }


    /**
     * Oblicza liczbę przepracowanych godzin z pojedynczej zmiany.
     * Obsługuje zmiany przechodzące przez północ (np. 22:00→06:00).
     */
    private double calculateShiftHours(Shift shift) {
        if (shift.isReplacement()) {
            return 0; // Nie liczymy godzin za zmianę oddaną
        }

        String startStr = shift.getStartTime();
        String endStr = shift.getEndTime();

        if (startStr == null || startStr.isEmpty() || endStr == null || endStr.isEmpty()) {
            return 0;
        }

        try {
            LocalTime start = LocalTime.parse(startStr, DateTimeFormatter.ofPattern("HH:mm"));
            LocalTime end = LocalTime.parse(endStr, DateTimeFormatter.ofPattern("HH:mm"));
            return ExcelParsingService.calculateHours(start, end);
        } catch (Exception e) {
            Log.w(TAG, "Nie można obliczyć godzin dla zmiany: " + startStr + "-" + endStr, e);
            return 0;
        }
    }

    /**
     * Zwraca prefiks wybranego miesiąca w formacie "yyyy-MM" do filtrowania dat ISO.
     */
    public String getCurrentMonthPrefix() {
        YearMonth selected = currentSelectedMonth.getValue();
        if (selected == null) selected = YearMonth.now();
        return String.format("%04d-%02d", selected.getYear(), selected.getMonthValue());
    }

    // ─── Finanse — publiczne API ─────────────────────────────────────────

    /**
     * Ustawia stawkę godzinową. Powoduje automatyczne przeliczenie wypłaty.
     */
    public void setHourlyRate(float rate) {
        hourlyRateLive.setValue(rate);
    }

    /**
     * Ustawia cel miesiączny w PLN. Wywołuje przeliczenie progresu.
     */
    public void setMonthlyGoalPLN(float goal) {
        monthlyGoalPLN.setValue(goal);
    }

    public LiveData<Float> getMonthlyGoalPLN() {
        return monthlyGoalPLN;
    }

    /**
     * Dodaje nowy wpis do historii stawek.
     * Wywołuje przeliczenie payroll po zapisaniu.
     */
    public void addRateHistory(com.asystent.kinowy.models.RateHistory rateHistory) {
        executor.execute(() -> {
            rateHistoryDao.insert(rateHistory);
            // Wyzwól przeliczenie — zrób to na main thread przez postValue na hourlyRateLive
            Float current = hourlyRateLive.getValue();
            hourlyRateLive.postValue(current != null ? current : 0f);
            Log.d(TAG, "✅ Dodano historię stawki: " + rateHistory.getRate() + " od " + rateHistory.getActiveFrom());
        });
    }

    /**
     * Sprawdza w tle, czy istnieje już stawka z podaną datą (inny rekord niż edytowany).
     * Zwraca ewentualny konflikt przez callback na wątku głównym.
     *
     * @param toSave     obiekt który chcemy zapisać
     * @param editing    null lub rekord aktualnie edytowany (jego data nie liczy się jako konflikt)
     * @param callback   (conflictOrNull) → null = brak konfliktu, non-null = znaleziono duplikat
     */
    public void checkAndSaveRateHistory(
            com.asystent.kinowy.models.RateHistory toSave,
            @androidx.annotation.Nullable com.asystent.kinowy.models.RateHistory editing,
            java.util.function.Consumer<com.asystent.kinowy.models.RateHistory> callback) {
        executor.execute(() -> {
            com.asystent.kinowy.models.RateHistory existing = rateHistoryDao.getByDate(toSave.getActiveFrom());
            // Jeśli znaleziony rekord to ten sam, który edytujemy — nie ma konfliktu
            com.asystent.kinowy.models.RateHistory conflict = null;
            if (existing != null && (editing == null || existing.getId() != editing.getId())) {
                conflict = existing;
            }
            final com.asystent.kinowy.models.RateHistory finalConflict = conflict;
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> callback.accept(finalConflict));
        });
    }

    /**
     * Usuwa wpis z historii stawek.
     */
    public void deleteRateHistory(com.asystent.kinowy.models.RateHistory rateHistory) {
        executor.execute(() -> {
            rateHistoryDao.delete(rateHistory);
            Float current = hourlyRateLive.getValue();
            hourlyRateLive.postValue(current != null ? current : 0f);
        });
    }

    /**
     * LiveData z listą historii stawek (do RecyclerView w ProfileFragment).
     */
    public LiveData<List<com.asystent.kinowy.models.RateHistory>> getAllRates() {
        return allRates;
    }

    /**
     * LiveData z podsumowaniem wypłaty za bieżący miesiąc.
     * Reaguje automatycznie na zmiany w shifts, losses, stawkach i celu.
     */
    public LiveData<PayrollInfo> getMonthlyPayroll() {
        return monthlyPayroll;
    }
    public LiveData<List<Shift>> getMonthlyShifts() {
        return monthlyShifts;
    }
    /**
     * LiveData ze stratami z bieżącego miesiąca (do wyświetlenia w UI).
     */
    public LiveData<List<Loss>> getMonthlyLosses() {
        return monthlyLosses;
    }

    // ─── Cykl rozliczeniowy (Wybór miesiąca) ─────────────────────────────

    public LiveData<YearMonth> getCurrentSelectedMonth() {
        return currentSelectedMonth;
    }

    public void setCurrentSelectedMonth(YearMonth month) {
        currentSelectedMonth.setValue(month);
    }

    public void nextMonth() {
        YearMonth current = currentSelectedMonth.getValue();
        if (current != null) {
            currentSelectedMonth.setValue(current.plusMonths(1));
        }
    }

    public void previousMonth() {
        YearMonth current = currentSelectedMonth.getValue();
        if (current != null) {
            currentSelectedMonth.setValue(current.minusMonths(1));
        }
    }

    // ═══════════════════════════════════════════════════════════════════════
    // LiveData — odczyty (istniejące)
    // ═══════════════════════════════════════════════════════════════════════

    public LiveData<List<Shift>> getAllShifts() {
        return allShifts;
    }

    public LiveData<List<Loss>> getAllLosses() {
        return allLosses;
    }

    /**
     * Status synchronizacji grafiku. Obserwuj w UI, by wyświetlać komunikaty.
     * Możliwe wartości: "syncing", "success:N" (N = liczba zmian), "error:msg".
     */
    public LiveData<List<Shift>> getUnknownShifts() {
        return unknownShifts;
    }

    private void setupUnknownShifts() {
        unknownShifts.addSource(allShifts, shifts -> updateUnknownShifts(shifts, currentSelectedMonth.getValue()));
        unknownShifts.addSource(currentSelectedMonth, month -> updateUnknownShifts(allShifts.getValue(), month));
    }

    private void updateUnknownShifts(List<Shift> shifts, java.time.YearMonth month) {
        if (shifts == null || month == null) {
            unknownShifts.setValue(new java.util.ArrayList<>());
            return;
        }

        String prefix = String.format("%04d-%02d", month.getYear(), month.getMonthValue());
        List<Shift> filtered = new java.util.ArrayList<>();
        for (Shift s : shifts) {
            if (s.getDate() != null && s.getDate().startsWith(prefix) && "UNKNOWN".equals(s.getCategory())) {
                filtered.add(s);
            }
        }
        unknownShifts.setValue(filtered);
    }

    public LiveData<String> getMissingReportAlert() {
        return missingReportAlert;
    }

    private void checkMissingMonthlyReport() {
        java.time.LocalDate today = java.time.LocalDate.now();
        java.time.YearMonth lastMonth = java.time.YearMonth.from(today).minusMonths(1);
        String monthYear = String.format(java.util.Locale.US, "%04d-%02d", lastMonth.getYear(), lastMonth.getMonthValue());

        executor.execute(() -> {
            com.asystent.kinowy.db.AppDatabase db = com.asystent.kinowy.db.AppDatabase.getInstance(getApplication());
            com.asystent.kinowy.models.MonthlyReport report = db.monthlyReportDao().getReportForMonthSync(monthYear);
            if (report == null) {
                String displayMonth = lastMonth.getMonth().getDisplayName(java.time.format.TextStyle.FULL, new java.util.Locale("pl", "PL"));
                displayMonth = displayMonth.substring(0, 1).toUpperCase() + displayMonth.substring(1);
                missingReportAlert.postValue("Wykryto brak raportu za " + displayMonth + " " + lastMonth.getYear() + "!");
            } else {
                missingReportAlert.postValue(null);
            }
        });
    }

    public void refreshMissingReportCheck() {
        checkMissingMonthlyReport();
    }

    // ─── Globalny Grafik (V3 — Single Source of Truth) ────────────────

    /**
     * Zapisuje pełny grafik ekipy do tabeli {@code global_shifts}.
     * <p>
     * Wywoływane po każdym udanym parsowaniu pliku .xlsx.
     * {@code INSERT OR IGNORE} chroni przed duplikatami.
     * Jednocześnie zasila stary słownik {@code active_employees}
     * (zachowujemy kompatybilność wsteczną).
     *
     * @param result pełny wynik parsowania z ExcelParsingService
     */
    private void populateGlobalShifts(ExcelParsingService.ParseResult result) {
        if (result == null) return;
        executor.execute(() -> {
            // 1. Globalny grafik (nowy)
            List<GlobalShift> globalShifts = ExcelParsingService.generateGlobalShifts(result);
            if (!globalShifts.isEmpty()) {
                for (GlobalShift gs : globalShifts) {
                    if (gs != null && (gs.getSourceType() == null
                            || GlobalShift.SOURCE_UNKNOWN.equals(gs.getSourceType()))) {
                        gs.setSourceType(GlobalShift.SOURCE_EXCEL_STAFF);
                    }
                }
                globalShiftDao.insertAllSafe(globalShifts);
                Log.d(TAG, "Global shifts zapisano (safe): " + globalShifts.size() + " rekordów");
            }

            // 2. Stary słownik (kompatybilność wsteczna)
            List<String> names = ExcelParsingService.getFormattedEmployeeNames(result);
            for (String name : names) {
                employeeDao.insertOrIgnore(new ActiveEmployee(name));
            }
        });
    }

    /**
     * Pobiera zmiany globalnego grafiku dla danej daty.
     * <b>Synchroniczne</b> — wywoływać na wątku w tle.
     *
     * @param date data w formacie yyyy-MM-dd
     * @return lista GlobalShift dla tego dnia
     */
    public List<GlobalShift> getGlobalShiftsByDate(String date) {
        return globalShiftDao.getShiftsByDate(date);
    }

    public List<GlobalShift> getAllGlobalShiftsSync() {
        return globalShiftDao.getAllGlobalShiftsSync();
    }

    /**
     * Aktualizuje zmianę globalną (ręczna edycja godzin współpracownika).
     * Ustawia flagę isManuallyEdited = true automatycznie.
     * Wywoływane na wątku w tle.
     */
    public void updateGlobalShift(GlobalShift gs) {
        executor.execute(() -> {
            gs.setManuallyEdited(true);
            globalShiftDao.updateGlobalShift(gs);
            // Odśwież widżety
            com.asystent.kinowy.widget.ShiftWidgetProvider.triggerUpdate(getApplication());
            com.asystent.kinowy.widget.ShiftStackWidgetProvider.triggerUpdate(getApplication());
        });
    }

    /**
     * Usuwa zmianę globalną (ręczne usunięcie współpracownika ze zmiany).
     * Wywoływane na wątku w tle.
     */
    public void deleteGlobalShift(GlobalShift gs) {
        executor.execute(() -> {
            // Soft delete — rekord zostaje w bazie, blokując parser przed ponownym wstawieniem
            gs.setDeleted(true);
            gs.setManuallyEdited(true);
            globalShiftDao.updateGlobalShift(gs);
            com.asystent.kinowy.widget.ShiftWidgetProvider.triggerUpdate(getApplication());
            com.asystent.kinowy.widget.ShiftStackWidgetProvider.triggerUpdate(getApplication());
        });
    }

    /**
     * Wstawia nową zmianę globalną (ręczne dodanie współpracownika).
     * Automatycznie ustawia isManuallyEdited = true.
     * Wywoływane na wątku w tle.
     *
     * @param gs nowy obiekt GlobalShift
     * @param onComplete callback po operacji (wywoływany na main thread), dostaje rowId lub -1 jeśli duplikat
     */
    public void insertGlobalShift(GlobalShift gs, java.util.function.Consumer<Long> onComplete) {
        executor.execute(() -> {
            gs.setManuallyEdited(true);
            long rowId = globalShiftDao.insertGlobalShift(gs);
            // Widget refresh tylko gdy faktycznie dodano (nie duplikat)
            if (rowId != -1L) {
                com.asystent.kinowy.widget.ShiftWidgetProvider.triggerUpdate(getApplication());
                com.asystent.kinowy.widget.ShiftStackWidgetProvider.triggerUpdate(getApplication());
            }

            if (onComplete != null) {
                new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> onComplete.accept(rowId));
            }
        });
    }

    /**
     * LiveData z unikalnymi imionami do podpowiedzi w MultiAutoCompleteTextView.
     * Źródło: tabela global_shifts (Single Source of Truth, V3).
     */
    public LiveData<List<String>> getClosingCrewSuggestions() {
        return closingCrewSuggestions;
    }

    public LiveData<String> getSyncStatus() {
        return syncStatus;
    }

    // ─── Ustawienia użytkownika ──────────────────────────────────────────

    public void setTargetUserName(String name) {
        this.targetUserName = name;
    }

    public String getTargetUserName() {
        return targetUserName;
    }

    private String resolveCurrentUserName() {
        if (targetUserName != null && !targetUserName.trim().isEmpty()) {
            return targetUserName.trim();
        }
        android.content.SharedPreferences prefs = getApplication().getSharedPreferences(
                "asystent_kinowy_prefs", android.content.Context.MODE_PRIVATE);
        return prefs.getString("user_name", "");
    }

    // ─── Alarm — toggle i odczyt stanu ─────────────────────────────────

    public void toggleAlarmForShift(String date, String startTime,
                                    String endTime, String category,
                                    boolean hasAlarm, int offsetMinutes) {
        toggleAlarmForShift(date, startTime, endTime, category, hasAlarm, offsetMinutes, startTime);
    }

    /**
     * Przełącza alarm dla zmiany identyfikowanej przez datę i godzinę startu,
     * z obsługą anulowania starego alarmu przy zmianie godziny rozpoczęcia.
     */
    private GlobalShift findUserGlobalShift(String date, String startTime, String userName) {
        return globalShiftDao.findUserShiftForDateAndStart(date, startTime, userName);
    }

    public void toggleAlarmForShift(String date, String startTime,
                                    String endTime, String category,
                                    boolean hasAlarm, int offsetMinutes,
                                    String oldStartTime) {
        toggleAlarmForShift(date, startTime, endTime, category, hasAlarm, offsetMinutes, date, oldStartTime);
    }

    public void toggleAlarmForShift(String date, String startTime,
                                    String endTime, String category,
                                    boolean hasAlarm, int offsetMinutes,
                                    String oldDate, String oldStartTime) {
        executor.execute(() -> {
            String userName = resolveCurrentUserName();
            String effectiveDateForOld = (oldDate != null && !oldDate.trim().isEmpty()) ? oldDate : date;

            // Jeśli data lub godzina startu uległa zmianie — anuluj i wyczyść alarm ze starej zmiany
            if (oldStartTime != null && !oldStartTime.trim().isEmpty()
                    && (!effectiveDateForOld.equals(date) || !oldStartTime.equals(startTime))) {
                GlobalShift prevTimeGs = findUserGlobalShift(effectiveDateForOld, oldStartTime, userName);
                if (prevTimeGs != null) {
                    com.asystent.kinowy.alarm.AlarmScheduler.cancelAlarm(getApplication(), prevTimeGs);
                    prevTimeGs.setHasAlarm(false);
                    globalShiftDao.updateGlobalShift(prevTimeGs);
                    Log.i(TAG, "🔕 Anulowano alarm po zmianie z " + effectiveDateForOld + " " + oldStartTime + " na " + date + " " + startTime);
                }
            }

            if (startTime == null || startTime.trim().isEmpty()) {
                com.asystent.kinowy.widget.ShiftWidgetProvider.triggerUpdate(getApplication());
                com.asystent.kinowy.widget.ShiftStackWidgetProvider.triggerUpdate(getApplication());
                return;
            }

            // 0. Pobierz STARY stan dla bieżącej godziny (tylko zmiana użytkownika!)
            GlobalShift oldGs = findUserGlobalShift(date, startTime, userName);
            boolean oldHasAlarm = oldGs != null && oldGs.isHasAlarm();

            // 1. Aktualizuj konkretny rekord użytkownika po jego id (bez masowej modyfikacji współpracowników)
            String effectiveUser = !userName.isEmpty() ? userName : "Użytkownik";
            GlobalShift gs = oldGs;

            // 3. UPSERT: jeśli brak rekordu dla użytkownika (ręcznie dodana zmiana / niestandardowa),
            //    utwórz nowy GlobalShift żeby alarm miał rekord w bazie (nie podpinaj się pod współpracownika!)
            if (gs == null) {
                if (!hasAlarm) {
                    com.asystent.kinowy.widget.ShiftWidgetProvider.triggerUpdate(getApplication());
                    com.asystent.kinowy.widget.ShiftStackWidgetProvider.triggerUpdate(getApplication());
                    return;
                }
                Log.w(TAG, "toggleAlarmForShift: brak GlobalShift dla użytkownika " + effectiveUser
                        + " (" + date + " " + startTime + ") — tworzę nowy rekord (upsert).");

                String safeEndTime = (endTime != null && !endTime.trim().isEmpty())
                        ? endTime.trim() : startTime;

                GlobalShift newGs = new GlobalShift(effectiveUser, date, startTime, safeEndTime,
                        category != null ? category : "UNKNOWN");
                newGs.setHasAlarm(hasAlarm);
                newGs.setAlarmOffsetMinutes(offsetMinutes);
                newGs.setManuallyEdited(true);

                globalShiftDao.insertGlobalShift(newGs);

                gs = findUserGlobalShift(date, startTime, userName);

                if (gs == null) {
                    Log.e(TAG, "toggleAlarmForShift: nie udało się wstawić GlobalShift — alarm nie zostanie ustawiony.");
                    return;
                }
                Log.i(TAG, "✅ Utworzono GlobalShift #" + gs.getId() + " dla alarmu: " + date + " " + startTime);
            } else {
                // Upewnij się, że konkretny pobrany rekord ma zaktualizowane flagi
                gs.setHasAlarm(hasAlarm);
                gs.setAlarmOffsetMinutes(offsetMinutes);
                globalShiftDao.updateGlobalShift(gs);
            }

            // 4. Anuluj stary alarm
            if (oldGs != null && oldHasAlarm) {
                com.asystent.kinowy.alarm.AlarmScheduler.cancelAlarm(getApplication(), oldGs);
                Log.i(TAG, "🔕 Stary alarm anulowany przed re-schedule: " + date + " " + startTime);
            }

            // 5. Zaplanuj lub anuluj alarm
            if (hasAlarm) {
                com.asystent.kinowy.alarm.AlarmScheduler.scheduleOneOffAlarm(getApplication(), gs);
                Log.i(TAG, "🔔 Alarm WŁĄCZONY: " + date + " " + startTime + " (-" + offsetMinutes + "min)");
            } else {
                com.asystent.kinowy.alarm.AlarmScheduler.cancelAlarm(getApplication(), gs);
                Log.i(TAG, "🔕 Alarm WYŁĄCZONY: " + date + " " + startTime);
            }

            // 6. Odśwież oba widżety
            com.asystent.kinowy.widget.ShiftWidgetProvider.triggerUpdate(getApplication());
            com.asystent.kinowy.widget.ShiftStackWidgetProvider.triggerUpdate(getApplication());
        });
    }

    /**
     * Odpytuje bazę o stan alarmu dla zmiany (synchronicznie).
     * <b>Wywoływać na wątku w tle.</b>
     *
     * @param date      data zmiany (yyyy-MM-dd)
     * @param startTime godzina startu (HH:mm)
     * @return GlobalShift z flagami alarmu, lub null jeśli nie znaleziono
     */
    public GlobalShift getAlarmStateForShift(String date, String startTime) {
        String userName = resolveCurrentUserName();
        return findUserGlobalShift(date, startTime, userName);
    }

    public void runInBackground(Runnable task) {
        if (task != null) {
            executor.execute(task);
        }
    }

    // ─── Shift — operacje zapisu ─────────────────────────────────────────

    public void insertShift(Shift shift) { shiftRepository.insert(shift); }
    public void updateShift(Shift shift) { shiftRepository.update(shift); }
    public void deleteShift(Shift shift) { shiftRepository.delete(shift); }
    public void deleteAllShifts() { shiftRepository.deleteAll(); }

    public LiveData<List<Tip>> getMonthlyTips() {
        return monthlyTips;
    }

    public LiveData<List<Tip>> getAllTips() {
        return tipRepository.getAllTips();
    }

    public LiveData<Shift> getNextShift() {
        return nextShift;
    }

    /**
     * LiveData z sformatowaną listą współpracowników najbliższej zmiany.
     * Null jeśli brak danych lub brak overlapping.
     */
    public LiveData<String> getNextShiftCoworkers() {
        return nextShiftCoworkers;
    }

    // ─── Import & Abstrakt Parserów ──────────────────────────────────────

    public LiveData<com.asystent.kinowy.parsers.ScheduleParseResult> getPendingImport() {
        return pendingImport;
    }

    public void setPendingImport(com.asystent.kinowy.parsers.ScheduleParseResult result) {
        pendingImport.setValue(result);
    }

    public void clearPendingImport() {
        pendingImport.setValue(null);
    }

    /**
     * Zatwierdza i zapisuje wynik parsowania ze skanera/parsera w bazie danych.
     *
     * @param parseResult wynik parsowania (Excel, PDF, OCR)
     * @param safeMode    true = dodaje/aktualizuje zmiany chroniąc ręczne wpisy
     */
    private String resolveImportSourceType(com.asystent.kinowy.parsers.ScheduleParseResult parseResult) {
        if (parseResult == null) return GlobalShift.SOURCE_UNKNOWN;
        String src = parseResult.getSourceType();
        if (src != null && !src.trim().isEmpty() && !GlobalShift.SOURCE_UNKNOWN.equals(src)) {
            return src;
        }
        String srcDesc = parseResult.getSourceDescription();
        if (srcDesc != null && srcDesc.toUpperCase(Locale.ROOT).contains("OCR")) {
            return GlobalShift.SOURCE_OCR;
        }
        if (parseResult.getAllGlobalShifts() != null) {
            for (GlobalShift gs : parseResult.getAllGlobalShifts()) {
                if (gs != null && gs.getSourceType() != null
                        && !GlobalShift.SOURCE_UNKNOWN.equals(gs.getSourceType())) {
                    return gs.getSourceType();
                }
            }
        }
        if (parseResult.getTargetUserShifts() != null) {
            for (Shift s : parseResult.getTargetUserShifts()) {
                if (s != null && s.getSourceType() != null
                        && !GlobalShift.SOURCE_UNKNOWN.equals(s.getSourceType())) {
                    return s.getSourceType();
                }
            }
        }
        if (srcDesc != null && srcDesc.toUpperCase(Locale.ROOT).contains("EXCEL")) {
            return GlobalShift.SOURCE_EXCEL_STAFF;
        }
        return GlobalShift.SOURCE_UNKNOWN;
    }

    private void clearNonManualGlobalShiftsForImport(
            com.asystent.kinowy.parsers.ScheduleParseResult parseResult,
            String sourceType) {
        if (parseResult == null) return;
        List<GlobalShift> globalShifts = parseResult.getAllGlobalShifts();
        List<String> importedDates = parseResult.getAllDates();
        if (importedDates == null || importedDates.isEmpty()) return;

        String effectiveSourceType = (sourceType != null && !sourceType.trim().isEmpty())
                ? sourceType : GlobalShift.SOURCE_UNKNOWN;

        java.util.Set<String> namesInImport = new java.util.HashSet<>();
        if (parseResult.getFoundNames() != null) {
            for (String n : parseResult.getFoundNames()) {
                if (n != null && !n.trim().isEmpty()) {
                    namesInImport.add(n.trim());
                }
            }
        }
        if (globalShifts != null) {
            for (GlobalShift gs : globalShifts) {
                if (gs != null && gs.getName() != null && !gs.getName().trim().isEmpty()) {
                    namesInImport.add(gs.getName().trim());
                }
            }
        }
        if (namesInImport.isEmpty()) return;

        for (String d : importedDates) {
            if (d == null || d.trim().isEmpty()) continue;
            for (String empName : namesInImport) {
                globalShiftDao.deleteNonManualGlobalShiftsForDateNameAndSource(d, empName, effectiveSourceType);
                // Jeśli importujemy osobę z sufiksem roli (np. "Kasia (Manager)", "Zosia (Deputy)"),
                // usuń też ewentualny stary wpis bez sufiksu roli (z wyjątkiem "Kacper", bo jest dwóch Kacprów w biurze)
                int parenIdx = empName.indexOf(" (");
                if (parenIdx > 0) {
                    String baseName = empName.substring(0, parenIdx).trim();
                    if (!baseName.equalsIgnoreCase("Kacper")) {
                        globalShiftDao.deleteNonManualGlobalShiftsForDateNameAndSource(d, baseName, effectiveSourceType);
                    }
                }
            }
        }
    }

    private void syncGlobalShiftsInTransaction(
            com.asystent.kinowy.parsers.ScheduleParseResult parseResult,
            String sourceType,
            String userName,
            boolean clearExisting,
            List<GlobalShift> alarmsToCancel,
            List<GlobalShift> alarmsToSchedule) {
        if (parseResult == null) return;

        String effectiveSourceType = (sourceType != null && !sourceType.trim().isEmpty())
                ? sourceType : GlobalShift.SOURCE_UNKNOWN;

        // Zapamiętaj aktywne alarmy użytkownika przed czyszczeniem/nadpisaniem
        List<GlobalShift> existingAlarms = globalShiftDao.getUserShiftsWithAlarms(userName);
        java.util.Map<String, GlobalShift> savedAlarmsByKey = new java.util.HashMap<>();
        if (existingAlarms != null) {
            for (GlobalShift ags : existingAlarms) {
                savedAlarmsByKey.put(ags.getDate() + "|" + ags.getStartTime(), ags);
            }
        }

        List<GlobalShift> globalShifts = parseResult.getAllGlobalShifts();
        List<String> importedDates = parseResult.getAllDates();

        if (clearExisting) {
            clearNonManualGlobalShiftsForImport(parseResult, effectiveSourceType);
        }

        if (globalShifts != null && !globalShifts.isEmpty()) {
            if (!GlobalShift.SOURCE_UNKNOWN.equals(effectiveSourceType)) {
                for (GlobalShift gs : globalShifts) {
                    if (gs != null && GlobalShift.SOURCE_UNKNOWN.equals(gs.getSourceType())) {
                        gs.setSourceType(effectiveSourceType);
                    }
                }
            }
            globalShiftDao.insertAllSafe(globalShifts);
            Log.d(TAG, "Zapisano globalne zmiany (safe): " + globalShifts.size());
        }

        // Przywróć stan alarmów dla zmian z importu lub wyczyść jeśli zmiana z tego źródła zniknęła
        if (!savedAlarmsByKey.isEmpty()) {
            java.util.Set<String> importedDateSet = importedDates != null
                    ? new java.util.HashSet<>(importedDates) : java.util.Collections.emptySet();
            for (GlobalShift oldAlarmGs : savedAlarmsByKey.values()) {
                if (importedDateSet.contains(oldAlarmGs.getDate())) {
                    GlobalShift currentGs = findUserGlobalShift(
                            oldAlarmGs.getDate(), oldAlarmGs.getStartTime(), userName);
                    if (currentGs != null) {
                        currentGs.setHasAlarm(true);
                        currentGs.setAlarmOffsetMinutes(oldAlarmGs.getAlarmOffsetMinutes());
                        globalShiftDao.updateGlobalShift(currentGs);
                        alarmsToCancel.add(oldAlarmGs);
                        alarmsToSchedule.add(currentGs);
                    } else if (!GlobalShift.SOURCE_UNKNOWN.equals(effectiveSourceType)
                            && !GlobalShift.SOURCE_UNKNOWN.equals(oldAlarmGs.getSourceType())
                            && !effectiveSourceType.equals(oldAlarmGs.getSourceType())) {
                        continue;
                    } else {
                        alarmsToCancel.add(oldAlarmGs);
                        oldAlarmGs.setHasAlarm(false);
                        globalShiftDao.updateGlobalShift(oldAlarmGs);
                    }
                }
            }
        }
    }

    public void commitImport(com.asystent.kinowy.parsers.ScheduleParseResult parseResult, boolean safeMode, boolean clearExisting) {
        if (parseResult == null) return;
        executor.execute(() -> {
            try {
                String userName = resolveCurrentUserName();
                String sourceType = resolveImportSourceType(parseResult);
                int[] counts = new int[2]; // [0] = addedCount, [1] = skippedCount
                java.util.List<GlobalShift> alarmsToCancel = new java.util.ArrayList<>();
                java.util.List<GlobalShift> alarmsToSchedule = new java.util.ArrayList<>();
                java.util.List<Shift> notificationsToCancel = new java.util.ArrayList<>();

                com.asystent.kinowy.db.AppDatabase.getInstance(getApplication()).runInTransaction(() -> {
                    // 1. Zapis zmian ekipy z izolacją źródeł (OCR / Excel Biurowy / Excel Pracowniczy)
                    syncGlobalShiftsInTransaction(
                            parseResult, sourceType, userName, clearExisting,
                            alarmsToCancel, alarmsToSchedule);

                    // 2. Słownik pracowników
                    if (parseResult.getDetectedEmployees() != null && !parseResult.getDetectedEmployees().isEmpty()) {
                        for (ActiveEmployee emp : parseResult.getDetectedEmployees()) {
                            ActiveEmployee existing = employeeDao.getEmployeeByName(emp.getName());
                            if (existing != null) {
                                existing.setActive(true);
                                if (emp.getLastSeenDate() != null) {
                                    existing.setLastSeenDate(emp.getLastSeenDate());
                                }
                                if (emp.isLeadership()) {
                                    existing.setRole(emp.getRole());
                                }
                                employeeDao.update(existing);
                            } else {
                                employeeDao.upsert(emp);
                            }
                        }
                    } else {
                        List<String> names = parseResult.getFoundNames();
                        if (names != null) {
                            for (String name : names) {
                                employeeDao.insertOrIgnore(new ActiveEmployee(name));
                            }
                        }
                    }

                    // 3. Zmiany użytkownika — UPSERT per-date z zachowaniem wielokrotnych zmian w jednym dniu
                    List<Shift> userShifts = parseResult.getTargetUserShifts();
                    int workShiftCount = 0;
                    if (userShifts != null) {
                        for (Shift s : userShifts) {
                            if (s != null && s.getStartTime() != null && !s.getStartTime().trim().isEmpty()
                                    && s.getEndTime() != null && !s.getEndTime().trim().isEmpty()) {
                                workShiftCount++;
                            }
                        }
                    }

                    if (userShifts != null && !userShifts.isEmpty() && workShiftCount > 0) {
                        java.util.Map<String, List<Shift>> workShiftsByDate = new java.util.LinkedHashMap<>();
                        java.util.Set<String> allIncomingDates = new java.util.LinkedHashSet<>();
                        java.util.Set<String> seenShiftKeys = new java.util.HashSet<>();

                        for (Shift incoming : userShifts) {
                            if (incoming == null) continue;
                            String date = incoming.getDate();
                            if (date == null || date.trim().isEmpty()) continue;
                            date = date.trim();
                            allIncomingDates.add(date);

                            boolean incomingIsShift = incoming.getStartTime() != null && !incoming.getStartTime().trim().isEmpty()
                                    && incoming.getEndTime() != null && !incoming.getEndTime().trim().isEmpty();
                            if (incomingIsShift) {
                                if (GlobalShift.SOURCE_UNKNOWN.equals(incoming.getSourceType())
                                        && !GlobalShift.SOURCE_UNKNOWN.equals(sourceType)) {
                                    incoming.setSourceType(sourceType);
                                }
                                if ((incoming.getSourceId() == null || incoming.getSourceId().isEmpty())
                                        && parseResult.getSourceId() != null) {
                                    incoming.setSourceId(parseResult.getSourceId());
                                }
                                String key = date + "|" + incoming.getStartTime().trim() + "|"
                                        + incoming.getEndTime().trim() + "|"
                                        + (incoming.getCategory() != null ? incoming.getCategory().trim() : "");
                                if (seenShiftKeys.add(key)) {
                                    workShiftsByDate.computeIfAbsent(date, k -> new ArrayList<>()).add(incoming);
                                }
                            }
                        }

                        for (String date : allIncomingDates) {
                            List<Shift> incomingForDay = workShiftsByDate.get(date);
                            List<Shift> existing = shiftRepository.getShiftsByDateSync(date);

                            boolean hasManualWolne = false;
                            int manualWorkCount = 0;
                            java.util.Set<String> manualStartTimes = new java.util.HashSet<>();
                            if (existing != null) {
                                for (Shift e : existing) {
                                    if (e != null && e.isManual()) {
                                        boolean isWolne = "WOLNE".equalsIgnoreCase(e.getCategory())
                                                || e.getStartTime() == null || e.getStartTime().trim().isEmpty();
                                        if (isWolne) {
                                            hasManualWolne = true;
                                        } else {
                                            manualWorkCount++;
                                            manualStartTimes.add(e.getStartTime().trim());
                                        }
                                    }
                                }
                            }

                            if (hasManualWolne) {
                                Log.d(TAG, "[import upsert] " + date + " - pomijam (ręczne WOLNE chronione)");
                                counts[1] += (incomingForDay != null && !incomingForDay.isEmpty()) ? incomingForDay.size() : 1;
                                continue;
                            }

                            if (incomingForDay == null || incomingForDay.isEmpty()) {
                                if (manualWorkCount > 0) {
                                    Log.d(TAG, "[import upsert] " + date + " - pomijam WOLNE (ręczna zmiana chroniona)");
                                    counts[1]++;
                                    continue;
                                }
                                // W trybie łączonym (!clearExisting) pusty dzień z drugiego pliku nie kasuje istniejącej zmiany
                                if (!clearExisting && existing != null && !existing.isEmpty()) {
                                    continue;
                                }
                                if (existing != null && !existing.isEmpty()) {
                                    List<Shift> cancelled = shiftRepository.deleteNonManualShiftsForDateAndSourceInTransaction(date, sourceType);
                                    if (cancelled != null) notificationsToCancel.addAll(cancelled);
                                    Log.d(TAG, "[import upsert] " + date + " - WOLNE (skasowano stare ze źródła " + sourceType + ")");
                                }
                                continue;
                            }

                            if (incomingForDay.size() == 1 && manualWorkCount > 0) {
                                Log.d(TAG, "[import upsert] " + date + " - pomijam (ręczna zmiana chroniona)");
                                counts[1]++;
                                continue;
                            }

                            if (existing != null && !existing.isEmpty()) {
                                List<Shift> cancelled = shiftRepository.deleteNonManualShiftsForDateAndSourceInTransaction(date, sourceType);
                                if (cancelled != null) notificationsToCancel.addAll(cancelled);
                                Log.d(TAG, "[import upsert] " + date + " - usunięto " + (cancelled != null ? cancelled.size() : 0) + " starych wpisów źródła " + sourceType);
                            }

                            for (Shift incoming : incomingForDay) {
                                String cleanStart = incoming.getStartTime() != null ? incoming.getStartTime().trim() : "";
                                if (manualStartTimes.contains(cleanStart)) {
                                    Log.d(TAG, "[import upsert] " + date + " " + cleanStart + " - pomijam (ręczna zmiana chroniona)");
                                    counts[1]++;
                                    continue;
                                }
                                shiftRepository.insertSync(incoming);
                                counts[0]++;
                                Log.d(TAG, "[import upsert] " + date + " - wstawiono " + incoming.getStartTime() + "-" + incoming.getEndTime());
                            }
                        }
                    }

                    // 3b. Przelicz obsadę (closingCrew) na kafelkach wszystkich zmian użytkownika
                    // na podstawie pełnej, połączonej tabeli global_shifts (Grafik Biurowy + Grafik Pracowniczy)
                    recalculateAllShiftsClosingCrewSync(userName);

                    // 4. Logowanie w tabeli import_log
                    String timestamp = java.time.LocalDateTime.now()
                            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                    ScheduleImportLog logEntry = new ScheduleImportLog(
                            parseResult.getSourceDescription(),
                            parseResult.getSourceDescription(),
                            timestamp,
                            counts[0],
                            counts[1],
                            parseResult.getConfidence()
                    );
                    importLogDao.insert(logEntry);
                });

                for (Shift cancelled : notificationsToCancel) {
                    com.asystent.kinowy.notifications.NotificationScheduler.cancelAlarmsForShift(getApplication(), cancelled);
                }
                for (GlobalShift oldAlarmGs : alarmsToCancel) {
                    com.asystent.kinowy.alarm.AlarmScheduler.cancelAlarm(getApplication(), oldAlarmGs);
                }
                for (GlobalShift currentGs : alarmsToSchedule) {
                    com.asystent.kinowy.alarm.AlarmScheduler.scheduleOneOffAlarm(getApplication(), currentGs);
                }

                // Zaplanuj powiadomienia dla zaktualizowanego grafiku
                com.asystent.kinowy.notifications.NotificationScheduler.scheduleAlarms(
                        getApplication(), shiftRepository.getAllShiftsSync());

                // 5. Odświeżenie widgetów
                com.asystent.kinowy.widget.ShiftWidgetProvider.triggerUpdate(getApplication());
                com.asystent.kinowy.widget.ShiftStackWidgetProvider.triggerUpdate(getApplication());

                syncStatus.postValue("Import zakończony pomyślnie (" + counts[0] + " zmian)");
                pendingImport.postValue(null);

            } catch (Exception e) {
                Log.e(TAG, "Błąd zapisywania Wyniku Importu", e);
                syncStatus.postValue("error:Błąd zapisu importu: " + e.getMessage());
            }
        });
    }

    /**
     * Przelicza pole closingCrew na kafelkach wszystkich zmian użytkownika
     * na podstawie aktualnej, połączonej zawartości tabeli global_shifts
     * (dzięki czemu po dograniu Grafiku Pracowniczego lub Biurowego kafelki
     * i Dashboard mają kompletny stan obsady kierowniczej i pracowniczej).
     */
    private void recalculateAllShiftsClosingCrewSync(String userName) {
        try {
            String myName = (userName != null && !userName.trim().isEmpty())
                    ? userName.trim() : resolveCurrentUserName();
            com.asystent.kinowy.db.ShiftDao shiftDao =
                    com.asystent.kinowy.db.AppDatabase.getInstance(getApplication()).shiftDao();
            List<Shift> allUserShifts = shiftDao.getAllShiftsSync();
            if (allUserShifts != null) {
                for (Shift s : allUserShifts) {
                    if (s == null || s.getDate() == null) continue;
                    boolean isWork = s.isWorkDay()
                            && s.getStartTime() != null && !s.getStartTime().trim().isEmpty()
                            && s.getEndTime() != null && !s.getEndTime().trim().isEmpty()
                            && !"WOLNE".equalsIgnoreCase(s.getCategory())
                            && !"WOLNE".equalsIgnoreCase(s.getDescription());
                    if (isWork) {
                        List<GlobalShift> dayGs = globalShiftDao.getShiftsByDate(s.getDate());
                        String newCrew = com.asystent.kinowy.utils.ShiftUtils.buildOverlappingCrewString(
                                s.getStartTime(), s.getEndTime(), s.getCategory(), myName, dayGs);
                        if (s.getClosingCrew() == null || !newCrew.equals(s.getClosingCrew())) {
                            s.setClosingCrew(newCrew);
                            shiftDao.update(s);
                        }
                    }
                }
            }

            // Odśwież współpracowników najbliższej zmiany na Dashboardzie
            Shift currentNext = nextShift.getValue();
            if (currentNext != null && currentNext.getDate() != null
                    && currentNext.getStartTime() != null && currentNext.getEndTime() != null) {
                List<GlobalShift> dailyShifts = globalShiftDao.getShiftsByDate(currentNext.getDate());
                List<GlobalShift> overlapping = com.asystent.kinowy.utils.ShiftUtils
                        .getOverlappingShifts(currentNext.getStartTime(), currentNext.getEndTime(), dailyShifts);
                if (overlapping != null && !overlapping.isEmpty()) {
                    List<GlobalShift> filtered = new ArrayList<>();
                    for (GlobalShift gs : overlapping) {
                        if (!com.asystent.kinowy.utils.ShiftUtils.isSelfShift(
                                gs, myName, currentNext.getStartTime(), currentNext.getEndTime())) {
                            filtered.add(gs);
                        }
                    }
                    overlapping = filtered;
                }
                nextShiftCoworkers.postValue(com.asystent.kinowy.utils.ShiftUtils.formatOverlappingShifts(overlapping));
            }
        } catch (Exception e) {
            Log.w(TAG, "Błąd przeliczania closingCrew po imporcie: " + e.getMessage());
        }
    }

    public MutableLiveData<Integer> getMonthlyHoursGoal() {
        return monthlyHoursGoal;
    }

    // ─── Logika biznesowa — Dodawanie i Usuwanie ─────────────────────

    public void insertTip(Tip tip) {
        tipRepository.insert(tip);
    }

    public void updateTip(Tip tip) {
        tipRepository.update(tip);
    }

    public void deleteTip(Tip tip) {
        tipRepository.delete(tip);
    }

    public void insertLoss(Loss loss) { lossRepository.insert(loss); }
    public void updateLoss(Loss loss) { lossRepository.update(loss); }
    public void deleteLoss(Loss loss) { lossRepository.delete(loss); }
    public void deleteAllLosses() { lossRepository.deleteAll(); }

    // ═══════════════════════════════════════════════════════════════════════
    // Gmail / OAuth / Synchronizacja (istniejący kod)
    // ═══════════════════════════════════════════════════════════════════════

    public void setGmailAccessToken(String accessToken) {
        gmailRepository.setAccessToken(accessToken);
    }

    public boolean isGmailAuthenticated() {
        return gmailRepository.isAuthenticated();
    }

    public GmailRepository getGmailRepository() {
        return gmailRepository;
    }

    // ─── Synchronizacja grafiku (MULTI-FETCH) ─────────────────────────────

    public void syncSchedule() {
        if (targetUserName == null || targetUserName.isEmpty()) {
            syncStatus.setValue("error:Nie ustawiono nazwiska użytkownika");
            return;
        }
        if (!gmailRepository.isAuthenticated()) {
            syncStatus.setValue("error:Brak tokena OAuth — zaloguj się");
            return;
        }

        syncStatus.setValue("syncing");

        gmailRepository.fetchMessageList(new Callback<JsonObject>() {
            @Override
            public void onResponse(@NonNull Call<JsonObject> call, @NonNull Response<JsonObject> response) {
                if (!response.isSuccessful() || response.body() == null) {
                    syncStatus.postValue("error:Błąd API (" + response.code() + ")");
                    return;
                }

                JsonArray messages = response.body().getAsJsonArray("messages");
                if (messages == null || messages.size() == 0) {
                    syncStatus.postValue("error:Brak wiadomości z plikiem .xlsx");
                    return;
                }

                // Zaczynamy asynchroniczne pobieranie do 5 ostatnich załączników
                List<Shift> allParsedShifts = new ArrayList<>();
                fetchMultipleAttachments(messages, 0, MAX_EMAILS_TO_SCAN, allParsedShifts);
            }

            @Override
            public void onFailure(@NonNull Call<JsonObject> call, @NonNull Throwable t) {
                Log.e(TAG, "fetchMessageList failed", t);
                syncStatus.postValue("error:" + t.getMessage());
            }
        });
    }

    /**
     * Rekurencyjna metoda pobierająca kolejne załączniki.
     * Wywołuje samą siebie dla następnego indeksu, aż osiągnie limit.
     */
    private void fetchMultipleAttachments(JsonArray messages, int index, int maxLimit, List<Shift> accumulatedShifts) {
        // Warunek końcowy: pobraliśmy limit plików lub skończyły się maile
        if (index >= maxLimit || index >= messages.size()) {
            processAndMergeAllShifts(accumulatedShifts);
            return;
        }

        String messageId = messages.get(index).getAsJsonObject().get("id").getAsString();

        gmailRepository.fetchMessageDetail(messageId, new Callback<JsonObject>() {
            @Override
            public void onResponse(@NonNull Call<JsonObject> call, @NonNull Response<JsonObject> response) {
                if (response.isSuccessful() && response.body() != null) {
                    String attachmentId = findXlsxAttachmentId(response.body());
                    if (attachmentId != null) {
                        // Pobierz sam plik
                        gmailRepository.fetchAttachment(messageId, attachmentId, new Callback<JsonObject>() {
                            @Override
                            public void onResponse(@NonNull Call<JsonObject> attachCall, @NonNull Response<JsonObject> attachResponse) {
                                if (attachResponse.isSuccessful() && attachResponse.body() != null) {
                                    String base64Data = attachResponse.body().get("data").getAsString();
                                    executor.execute(() -> {
                                        try {
                                            byte[] fileBytes = Base64.decode(base64Data, Base64.URL_SAFE);

                                            // Użyj AutoDetectExcelParser (obsługuje nowy i stary format Excela)
                                            com.asystent.kinowy.parsers.AutoDetectExcelParser autoParser =
                                                    new com.asystent.kinowy.parsers.AutoDetectExcelParser();
                                            String prefRole = getApplication().getSharedPreferences(
                                                    "asystent_kinowy_prefs", android.content.Context.MODE_PRIVATE)
                                                    .getString("preferred_role", null);
                                            com.asystent.kinowy.parsers.ScheduleParseOptions opts =
                                                    new com.asystent.kinowy.parsers.ScheduleParseOptions(
                                                            targetUserName, prefRole, -1, true);
                                            com.asystent.kinowy.parsers.ScheduleParseResult autoResult =
                                                    autoParser.parse(new ByteArrayInputStream(fileBytes), opts);
                                            String gmailSourceId = "GMAIL_" + index;

                                            if (autoResult != null && autoResult.getAllGlobalShifts() != null
                                                    && !autoResult.getAllGlobalShifts().isEmpty()) {
                                                String resolvedSourceType = resolveImportSourceType(autoResult);
                                                autoResult.setSourceId(gmailSourceId);
                                                for (GlobalShift gs : autoResult.getAllGlobalShifts()) {
                                                    if (gs != null) {
                                                        if (GlobalShift.SOURCE_UNKNOWN.equals(gs.getSourceType())
                                                                && !GlobalShift.SOURCE_UNKNOWN.equals(resolvedSourceType)) {
                                                            gs.setSourceType(resolvedSourceType);
                                                        }
                                                        gs.setSourceId(gmailSourceId);
                                                    }
                                                }
                                                if (autoResult.getTargetUserShifts() != null) {
                                                    for (Shift s : autoResult.getTargetUserShifts()) {
                                                        if (s != null) {
                                                            if (GlobalShift.SOURCE_UNKNOWN.equals(s.getSourceType())
                                                                    && !GlobalShift.SOURCE_UNKNOWN.equals(resolvedSourceType)) {
                                                                s.setSourceType(resolvedSourceType);
                                                            }
                                                            s.setSourceId(gmailSourceId);
                                                        }
                                                    }
                                                }

                                                java.util.List<GlobalShift> alarmsToCancel = new java.util.ArrayList<>();
                                                java.util.List<GlobalShift> alarmsToSchedule = new java.util.ArrayList<>();
                                                String currentUserName = resolveCurrentUserName();
                                                com.asystent.kinowy.db.AppDatabase.getInstance(getApplication()).runInTransaction(() ->
                                                        syncGlobalShiftsInTransaction(
                                                                autoResult, resolvedSourceType, currentUserName, true,
                                                                alarmsToCancel, alarmsToSchedule)
                                                );
                                                for (GlobalShift oldAlarmGs : alarmsToCancel) {
                                                    com.asystent.kinowy.alarm.AlarmScheduler.cancelAlarm(getApplication(), oldAlarmGs);
                                                }
                                                for (GlobalShift currentGs : alarmsToSchedule) {
                                                    com.asystent.kinowy.alarm.AlarmScheduler.scheduleOneOffAlarm(getApplication(), currentGs);
                                                }
                                                if (autoResult.getDetectedEmployees() != null && !autoResult.getDetectedEmployees().isEmpty()) {
                                                    for (ActiveEmployee emp : autoResult.getDetectedEmployees()) {
                                                        ActiveEmployee existing = employeeDao.getEmployeeByName(emp.getName());
                                                        if (existing != null) {
                                                            existing.setActive(true);
                                                            if (emp.getLastSeenDate() != null) existing.setLastSeenDate(emp.getLastSeenDate());
                                                            if (emp.isLeadership()) existing.setRole(emp.getRole());
                                                            employeeDao.update(existing);
                                                        } else {
                                                            employeeDao.upsert(emp);
                                                        }
                                                    }
                                                } else if (autoResult.getFoundNames() != null) {
                                                    for (String name : autoResult.getFoundNames()) {
                                                        employeeDao.insertOrIgnore(new ActiveEmployee(name));
                                                    }
                                                }
                                                if (autoResult.getTargetUserShifts() != null) {
                                                    accumulatedShifts.addAll(autoResult.getTargetUserShifts());
                                                }
                                            } else {
                                                // Fallback do klasycznego ExcelParsingService
                                                InputStream fullParseStream = new ByteArrayInputStream(fileBytes);
                                                ExcelParsingService.ParseResult fullResult =
                                                        excelParsingService.parseFullSchedule(fullParseStream);
                                                if (fullResult != null) {
                                                    List<GlobalShift> fallbackGlobalShifts =
                                                            ExcelParsingService.generateGlobalShifts(fullResult);
                                                    for (GlobalShift gs : fallbackGlobalShifts) {
                                                        if (gs != null) {
                                                            gs.setSourceType(GlobalShift.SOURCE_EXCEL_STAFF);
                                                            gs.setSourceId(gmailSourceId);
                                                        }
                                                    }
                                                    com.asystent.kinowy.parsers.ScheduleParseResult fallbackParseResult =
                                                            new com.asystent.kinowy.parsers.ScheduleParseResult(
                                                                    fullResult.getScheduleByName(),
                                                                    fullResult.getAllDates(),
                                                                    fullResult.getFoundNames(),
                                                                    fallbackGlobalShifts,
                                                                    new ArrayList<>(),
                                                                    0.9f,
                                                                    "Grafik Excel (.xlsx)"
                                                            );
                                                    fallbackParseResult.setSourceType(GlobalShift.SOURCE_EXCEL_STAFF);
                                                    fallbackParseResult.setSourceId(gmailSourceId);

                                                    java.util.List<GlobalShift> alarmsToCancel = new java.util.ArrayList<>();
                                                    java.util.List<GlobalShift> alarmsToSchedule = new java.util.ArrayList<>();
                                                    String currentUserName = resolveCurrentUserName();
                                                    com.asystent.kinowy.db.AppDatabase.getInstance(getApplication()).runInTransaction(() ->
                                                            syncGlobalShiftsInTransaction(
                                                                    fallbackParseResult, GlobalShift.SOURCE_EXCEL_STAFF,
                                                                    currentUserName, true, alarmsToCancel, alarmsToSchedule)
                                                    );
                                                    for (GlobalShift oldAlarmGs : alarmsToCancel) {
                                                        com.asystent.kinowy.alarm.AlarmScheduler.cancelAlarm(getApplication(), oldAlarmGs);
                                                    }
                                                    for (GlobalShift currentGs : alarmsToSchedule) {
                                                        com.asystent.kinowy.alarm.AlarmScheduler.scheduleOneOffAlarm(getApplication(), currentGs);
                                                    }

                                                    List<String> formattedNames =
                                                            ExcelParsingService.getFormattedEmployeeNames(fullResult);
                                                    for (String empName : formattedNames) {
                                                        employeeDao.insertOrIgnore(new ActiveEmployee(empName));
                                                    }
                                                }

                                                InputStream inputStream = new ByteArrayInputStream(fileBytes);
                                                List<Shift> parsed = excelParsingService.parseSchedule(inputStream, targetUserName);
                                                if (parsed != null) {
                                                    for (Shift s : parsed) {
                                                        if (s != null) {
                                                            s.setSourceType(GlobalShift.SOURCE_EXCEL_STAFF);
                                                            s.setSourceId(gmailSourceId);
                                                        }
                                                    }
                                                    accumulatedShifts.addAll(parsed);
                                                }
                                            }
                                        } catch (Exception e) {
                                            Log.e(TAG, "Błąd parsowania pliku " + index, e);
                                        } finally {
                                            // Niezależnie czy się udało, idziemy do następnego pliku
                                            fetchMultipleAttachments(messages, index + 1, maxLimit, accumulatedShifts);
                                        }
                                    });
                                } else {
                                    // Błąd pobierania pliku, idziemy dalej
                                    fetchMultipleAttachments(messages, index + 1, maxLimit, accumulatedShifts);
                                }
                            }

                            @Override
                            public void onFailure(@NonNull Call<JsonObject> attachCall, @NonNull Throwable t) {
                                fetchMultipleAttachments(messages, index + 1, maxLimit, accumulatedShifts);
                            }
                        });
                        return; // Wychodzimy, bo fetchAttachment zawoła kolejny krok
                    }
                }
                // Jeśli nie ma załącznika lub błąd, idziemy do następnego maila
                fetchMultipleAttachments(messages, index + 1, maxLimit, accumulatedShifts);
            }

            @Override
            public void onFailure(@NonNull Call<JsonObject> call, @NonNull Throwable t) {
                fetchMultipleAttachments(messages, index + 1, maxLimit, accumulatedShifts);
            }
        });
    }

    /**
     * Łączy wszystkie pobrane grafiki i nakłada na nie ręczne zmiany użytkownika.
     */
    private void processAndMergeAllShifts(List<Shift> allParsedShifts) {
        executor.execute(() -> {
            try {
                final List<Shift> currentDbShifts = shiftRepository.getAllShiftsSync();
                List<Shift> keptManualShifts = new ArrayList<>();

                // 1. ZATRZYMUJEMY RĘCZNE ZMIANY (zastępstwa, edycje)
                if (currentDbShifts != null) {
                    for (Shift s : currentDbShifts) {
                        if (s.isReplacement() || s.isManual()) {
                            keptManualShifts.add(s);
                        }
                    }
                }

                // 2. FILTRUJEMY DUPLIKATY Z EXCELA (Nowszy mail wygrywa per-date, ale zachowuje wszystkie zmiany z tego pliku w danym dniu)
                java.util.Map<String, String> winningSourceIdByDate = new java.util.HashMap<>();
                if (allParsedShifts != null) {
                    for (Shift parsed : allParsedShifts) {
                        if (parsed == null || parsed.getDate() == null || parsed.getDate().trim().isEmpty()) continue;
                        String date = parsed.getDate().trim();
                        String srcId = (parsed.getSourceId() != null && !parsed.getSourceId().isEmpty())
                                ? parsed.getSourceId() : "LEGACY";
                        if (!winningSourceIdByDate.containsKey(date)) {
                            winningSourceIdByDate.put(date, srcId);
                        }
                    }
                }

                java.util.Map<String, List<Shift>> winningWorkShiftsByDate = new java.util.LinkedHashMap<>();
                java.util.Map<String, String> sourceTypeByDate = new java.util.HashMap<>();
                java.util.Set<String> allWinningDates = new java.util.LinkedHashSet<>();
                java.util.Set<String> seenShiftKeys = new java.util.HashSet<>();

                if (allParsedShifts != null) {
                    for (Shift parsed : allParsedShifts) {
                        if (parsed == null || parsed.getDate() == null || parsed.getDate().trim().isEmpty()) continue;
                        String date = parsed.getDate().trim();
                        String srcId = (parsed.getSourceId() != null && !parsed.getSourceId().isEmpty())
                                ? parsed.getSourceId() : "LEGACY";
                        if (!srcId.equals(winningSourceIdByDate.get(date))) continue;

                        allWinningDates.add(date);
                        String srcType = (parsed.getSourceType() != null && !parsed.getSourceType().trim().isEmpty())
                                ? parsed.getSourceType() : GlobalShift.SOURCE_UNKNOWN;
                        sourceTypeByDate.putIfAbsent(date, srcType);
                        if (GlobalShift.SOURCE_UNKNOWN.equals(sourceTypeByDate.get(date))
                                && !GlobalShift.SOURCE_UNKNOWN.equals(srcType)) {
                            sourceTypeByDate.put(date, srcType);
                        }

                        boolean isWorkShift = parsed.getStartTime() != null && !parsed.getStartTime().trim().isEmpty()
                                && parsed.getEndTime() != null && !parsed.getEndTime().trim().isEmpty();
                        if (isWorkShift) {
                            String key = date + "|" + parsed.getStartTime().trim() + "|"
                                    + parsed.getEndTime().trim() + "|"
                                    + (parsed.getCategory() != null ? parsed.getCategory().trim() : "");
                            if (seenShiftKeys.add(key)) {
                                winningWorkShiftsByDate.computeIfAbsent(date, k -> new ArrayList<>()).add(parsed);
                            }
                        }
                    }
                }

                // 3. ŁĄCZYMY EXCELA Z ISTNIEJĄCYMI ZMIANAMI w transakcji Room (bez kasowania zmian z innych źródeł, np. OCR)
                java.util.List<Shift> notificationsToCancel = new java.util.ArrayList<>();
                String userName = resolveCurrentUserName();

                com.asystent.kinowy.db.AppDatabase.getInstance(getApplication()).runInTransaction(() -> {
                    for (String date : allWinningDates) {
                        List<Shift> dayWorkShifts = winningWorkShiftsByDate.get(date);

                        boolean hasManualWolne = false;
                        int manualWorkCount = 0;
                        java.util.Set<String> manualStartTimes = new java.util.HashSet<>();
                        for (Shift manualShift : keptManualShifts) {
                            if (manualShift.getDate() != null && manualShift.getDate().equals(date)) {
                                boolean isWolne = "WOLNE".equalsIgnoreCase(manualShift.getCategory())
                                        || manualShift.getStartTime() == null || manualShift.getStartTime().trim().isEmpty();
                                if (isWolne) {
                                    hasManualWolne = true;
                                } else {
                                    manualWorkCount++;
                                    manualStartTimes.add(manualShift.getStartTime().trim());
                                }
                            }
                        }

                        if (hasManualWolne) continue;

                        String effectiveSourceType = sourceTypeByDate.getOrDefault(date, GlobalShift.SOURCE_EXCEL_STAFF);
                        if (effectiveSourceType == null || GlobalShift.SOURCE_UNKNOWN.equals(effectiveSourceType)) {
                            effectiveSourceType = GlobalShift.SOURCE_EXCEL_STAFF;
                        }

                        if (dayWorkShifts == null || dayWorkShifts.isEmpty()) {
                            if (manualWorkCount == 0) {
                                List<Shift> cancelled = shiftRepository.deleteNonManualShiftsForDateAndSourceInTransaction(
                                        date, effectiveSourceType);
                                if (cancelled != null) notificationsToCancel.addAll(cancelled);
                            }
                            continue;
                        }

                        if (dayWorkShifts.size() == 1 && manualWorkCount > 0) continue;

                        List<Shift> cancelled = shiftRepository.deleteNonManualShiftsForDateAndSourceInTransaction(
                                date, effectiveSourceType);
                        if (cancelled != null) notificationsToCancel.addAll(cancelled);

                        for (Shift excelShift : dayWorkShifts) {
                            String cleanStart = excelShift.getStartTime() != null ? excelShift.getStartTime().trim() : "";
                            if (manualStartTimes.contains(cleanStart)) continue;
                            if (excelShift.getSourceType() == null
                                    || GlobalShift.SOURCE_UNKNOWN.equals(excelShift.getSourceType())) {
                                excelShift.setSourceType(effectiveSourceType);
                            }
                            shiftRepository.insertSync(excelShift);
                        }
                    }

                    // 4. Przelicz obsadę na kafelkach na podstawie połączonej tabeli global_shifts
                    recalculateAllShiftsClosingCrewSync(userName);
                });

                for (Shift cancelled : notificationsToCancel) {
                    com.asystent.kinowy.notifications.NotificationScheduler.cancelAlarmsForShift(getApplication(), cancelled);
                }

                List<Shift> finalShifts = shiftRepository.getAllShiftsSync();

                com.asystent.kinowy.notifications.NotificationScheduler.scheduleAlarms(
                        getApplication(), finalShifts);

                syncStatus.postValue("success:" + finalShifts.size());
                Log.d(TAG, "Multi-Sync complete. Merged " + finalShifts.size() + " total shifts.");

                // Odśwież widżety na pulpicie
                com.asystent.kinowy.widget.ShiftWidgetProvider.triggerUpdate(getApplication());
                com.asystent.kinowy.widget.ShiftStackWidgetProvider.triggerUpdate(getApplication());

            } catch (Exception e) {
                Log.e(TAG, "Error saving merged schedule", e);
                syncStatus.postValue("error:" + e.getMessage());
            }
        });
    }

    private String findXlsxAttachmentId(JsonObject messageDetail) {
        try {
            JsonObject payload = messageDetail.getAsJsonObject("payload");
            if (payload == null) return null;

            JsonArray parts = payload.getAsJsonArray("parts");
            if (parts == null) return null;

            for (JsonElement partEl : parts) {
                JsonObject part = partEl.getAsJsonObject();
                String filename = part.has("filename") ? part.get("filename").getAsString() : "";
                if (filename.toLowerCase().endsWith(".xlsx")) {
                    JsonObject body = part.getAsJsonObject("body");
                    if (body != null && body.has("attachmentId")) {
                        return body.get("attachmentId").getAsString();
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Error finding xlsx attachment", e);
        }
        return null;
    }

    public void exportToCalendar(android.content.Context context, List<Shift> shifts) {
        if (shifts == null || shifts.isEmpty()) return;

        android.content.ContentResolver cr = context.getContentResolver();
        java.util.TimeZone timeZone = java.util.TimeZone.getDefault();

        // Znajdź ID głównego kalendarza dynamicznie — nie zakładaj że to zawsze 1
        long primaryCalendarId = getPrimaryCalendarId(cr);

        for (Shift shift : shifts) {
            if (shift.getDate() == null || shift.getStartTime() == null || shift.getEndTime() == null) continue;
            if (shift.isReplacement()) continue;

            try {
                LocalDate date = LocalDate.parse(shift.getDate());
                LocalTime startTime = LocalTime.parse(shift.getStartTime());
                LocalTime endTime = LocalTime.parse(shift.getEndTime());

                java.time.LocalDateTime startDateTime = java.time.LocalDateTime.of(date, startTime);
                java.time.LocalDateTime endDateTime = java.time.LocalDateTime.of(date, endTime);

                if (endTime.isBefore(startTime)) {
                    endDateTime = endDateTime.plusDays(1);
                }

                long startMillis = startDateTime.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
                long endMillis = endDateTime.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();

                String eventTitle = "[Kino] " + (shift.getDescription() != null ? shift.getDescription() : "Zmiana");

                android.content.ContentValues values = new android.content.ContentValues();
                values.put(android.provider.CalendarContract.Events.DTSTART, startMillis);
                values.put(android.provider.CalendarContract.Events.DTEND, endMillis);
                values.put(android.provider.CalendarContract.Events.TITLE, eventTitle);
                values.put(android.provider.CalendarContract.Events.CALENDAR_ID, primaryCalendarId);
                values.put(android.provider.CalendarContract.Events.EVENT_TIMEZONE, timeZone.getID());

                if (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.WRITE_CALENDAR) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    // Sprawdź czy wydarzenie już istnieje — zapobiega duplikatom przy wielokrotnym eksporcie
                    if (!calendarEventExists(cr, primaryCalendarId, startMillis, eventTitle)) {
                        cr.insert(android.provider.CalendarContract.Events.CONTENT_URI, values);
                    } else {
                        Log.d(TAG, "Pomijam duplikat w kalendarzu: " + eventTitle + " @ " + shift.getDate());
                    }
                }
            } catch (Exception e) {
                Log.e(TAG, "Błąd eksportu zmiany do kalendarza", e);
            }
        }
    }

    /**
     * Zwraca ID głównego kalendarza Google (lub pierwszego dostępnego).
     * Fallback: 1 (domyślne ID na wi\u0119kszości urządzeń).
     */
    private long getPrimaryCalendarId(android.content.ContentResolver cr) {
        String[] projection = {
                android.provider.CalendarContract.Calendars._ID,
                android.provider.CalendarContract.Calendars.IS_PRIMARY,
                android.provider.CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL
        };
        String selection = android.provider.CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL
                + " = " + android.provider.CalendarContract.Calendars.CAL_ACCESS_OWNER;
        try (android.database.Cursor cursor = cr.query(
                android.provider.CalendarContract.Calendars.CONTENT_URI,
                projection, selection, null,
                android.provider.CalendarContract.Calendars.IS_PRIMARY + " DESC")) {
            if (cursor != null && cursor.moveToFirst()) {
                return cursor.getLong(cursor.getColumnIndexOrThrow(android.provider.CalendarContract.Calendars._ID));
            }
        } catch (Exception e) {
            Log.w(TAG, "Nie mo\u017cna znale\u017a\u0107 g\u0142\u00f3wnego kalendarza, u\u017cywam ID=1", e);
        }
        return 1L; // fallback
    }

    /**
     * Sprawdza czy w kalendarzu istnieje już wydarzenie o tej samej dacie startu i tytule.
     * Używane do zapobiegania duplikatom przy wielokrotnym eksporcie tego samego grafiku.
     *
     * @param cr            ContentResolver
     * @param calendarId    ID kalendarza
     * @param dtStartMillis czas startu w ms (epoch)
     * @param title         tytuł wydarzenia
     * @return true jeśli wydarzenie już istnieje
     */
    private boolean calendarEventExists(android.content.ContentResolver cr,
                                        long calendarId, long dtStartMillis, String title) {
        String[] projection = {android.provider.CalendarContract.Events._ID};
        String selection = android.provider.CalendarContract.Events.CALENDAR_ID + " = ? AND "
                + android.provider.CalendarContract.Events.DTSTART + " = ? AND "
                + android.provider.CalendarContract.Events.TITLE + " = ? AND "
                + android.provider.CalendarContract.Events.DELETED + " = 0";
        String[] selectionArgs = {
                String.valueOf(calendarId),
                String.valueOf(dtStartMillis),
                title
        };
        try (android.database.Cursor cursor = cr.query(
                android.provider.CalendarContract.Events.CONTENT_URI,
                projection, selection, selectionArgs, null)) {
            return cursor != null && cursor.getCount() > 0;
        } catch (Exception e) {
            Log.w(TAG, "Błąd sprawdzania duplikatu kalendarza — wstawiam na wszelki wypadek", e);
            return false; // bezpieczniejsze niż pominięcie
        }
    }

    // ─── Zarządzanie Kadrą (Role i Aktywność) ────────────────────────────

    public LiveData<List<ActiveEmployee>> getAllEmployeesLive() {
        return employeeDao.getAllEmployeesLive();
    }

    public List<ActiveEmployee> getAllEmployeesSync() {
        return employeeDao.getAllEmployeesSync();
    }

    public List<ActiveEmployee> getAllActiveEmployeesSync() {
        return employeeDao.getAllActiveEmployeesSync();
    }

    public void updateEmployeeActiveStatus(String name, boolean isActive) {
        executor.execute(() -> employeeDao.setActiveStatus(name, isActive));
    }

    public void updateEmployeeRole(String name, String role) {
        executor.execute(() -> employeeDao.setRole(name, role));
    }

    public void deleteEmployee(String name) {
        executor.execute(() -> employeeDao.deleteByName(name));
    }

    public void upsertEmployee(ActiveEmployee employee) {
        executor.execute(() -> employeeDao.upsert(employee));
    }

    public void cleanupInactiveEmployees(int daysThreshold) {
        executor.execute(() -> {
            try {
                List<GlobalShift> allGlobal = globalShiftDao.getAllGlobalShiftsSync();
                if (allGlobal == null || allGlobal.isEmpty()) return;

                String maxDateStr = "2000-01-01";
                java.util.Map<String, String> latestDatePerEmp = new java.util.HashMap<>();
                for (GlobalShift gs : allGlobal) {
                    if (gs.getName() == null || gs.getName().trim().isEmpty() || gs.isDeleted()) continue;
                    String name = gs.getName().trim();
                    String key = name.toLowerCase(java.util.Locale.ROOT);
                    String d = gs.getDate();
                    if (d != null) {
                        if (d.compareTo(maxDateStr) > 0) maxDateStr = d;
                        String prev = latestDatePerEmp.get(key);
                        if (prev == null || d.compareTo(prev) > 0) {
                            latestDatePerEmp.put(key, d);
                        }
                    }
                }

                java.time.LocalDate maxDate = java.time.LocalDate.parse(maxDateStr);
                String cutoffDate = maxDate.minusDays(daysThreshold).toString();

                List<ActiveEmployee> allEmployees = employeeDao.getAllEmployeesSync();
                if (allEmployees != null) {
                    for (ActiveEmployee ae : allEmployees) {
                        String key = ae.getName().toLowerCase(java.util.Locale.ROOT);
                        String lastDate = latestDatePerEmp.get(key);
                        if (lastDate == null || lastDate.compareTo(cutoffDate) < 0) {
                            employeeDao.setActiveStatus(ae.getName(), false);
                        }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Błąd podczas cleanupInactiveEmployees: " + e.getMessage());
            }
        });
    }

    // ─── Cykl życia ViewModel ─────────────────────────────────────────────

    @Override
    protected void onCleared() {
        super.onCleared();
        executor.shutdown(); // Zwolnij wątki gdy ViewModel jest niszczony
    }

}
