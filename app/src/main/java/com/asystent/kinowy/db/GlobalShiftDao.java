package com.asystent.kinowy.db;

import androidx.lifecycle.LiveData;
import androidx.room.Dao;
import androidx.room.Delete;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;
import androidx.room.Update;

import com.asystent.kinowy.models.GlobalShift;

import java.util.List;

/**
 * DAO dla tabeli globalnych zmian ({@link GlobalShift}).
 * <p>
 * Tabela jest w trybie <b>Append Only</b> z obsługą ręcznych edycji.
 * {@code IGNORE} przy insercie zapobiega duplikatom dzięki unikalnemu indeksowi
 * na {@code (name, date, start_time, end_time)}.
 * <p>
 * Rekordy z {@code is_manually_edited = 1} są chronione przed nadpisaniem
 * przez parser Excela — patrz {@link #insertAllSafe(List)}.
 */
@Dao
public interface GlobalShiftDao {

    /**
     * Wstawia listę zmian globalnych. Duplikaty (po unikalnym indeksie) są ignorowane.
     * <p>
     * <b>UWAGA:</b> Używać wyłącznie do surowego wstawiania.
     * Do importu z Excela użyj {@link #insertAllSafe(List)}.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    void insertAll(List<GlobalShift> shifts);

    /**
     * Wstawia pojedynczą zmianę globalną (ręczne dodanie współpracownika).
     * Duplikaty (po unikalnym indeksie) są ignorowane.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    long insertGlobalShift(GlobalShift shift);

    /**
     * Aktualizuje istniejącą zmianę globalną (po ID).
     * Używane przy ręcznej edycji godzin współpracownika.
     */
    @Update
    void updateGlobalShift(GlobalShift shift);

    /**
     * Usuwa zmianę globalną (po ID).
     * Używane przy ręcznym usuwaniu współpracownika ze zmiany.
     */
    @Delete
    void deleteGlobalShift(GlobalShift shift);

    /**
     * Pobiera wszystkie zmiany z aktywnym alarmem (do reschedulingu po rebocie).
     */
    @Query("SELECT * FROM global_shifts WHERE has_alarm = 1 AND is_deleted = 0 ORDER BY date ASC, start_time ASC")
    List<GlobalShift> getShiftsWithAlarms();

    /**
     * Pobiera rekord po dokładnym kluczu biznesowym (bez ignorowania przy duplikatach).
     */
    @Query("SELECT * FROM global_shifts WHERE LOWER(name) = LOWER(:name) AND date = :date AND start_time = :startTime AND end_time = :endTime LIMIT 1")
    GlobalShift getByUniqueKey(String name, String date, String startTime, String endTime);

    @Query("SELECT * FROM global_shifts WHERE LOWER(name) = LOWER(:name) AND date = :date AND start_time = :startTime AND end_time = :endTime AND source_type = :sourceType LIMIT 1")
    GlobalShift getByUniqueKeyAndSource(String name, String date, String startTime, String endTime, String sourceType);

    /**
     * Jednoznacznie dopasowuje zmianę użytkownika w danym dniu i o danej godzinie startu
     * (za pomocą {@link com.asystent.kinowy.utils.ShiftUtils#isSelfShift}, bez SQL LIKE).
     */
    default GlobalShift findUserShiftForDateAndStart(String date, String startTime, String userName) {
        if (date == null || startTime == null || startTime.trim().isEmpty()) return null;
        String cleanStart = startTime.trim();
        List<GlobalShift> dayShifts = getShiftsByDate(date);
        if (dayShifts == null || dayShifts.isEmpty()) return null;

        GlobalShift exactMatch = null;
        GlobalShift fallbackMatch = null;
        boolean hasUserName = userName != null && !userName.trim().isEmpty();

        for (GlobalShift gs : dayShifts) {
            if (gs == null || !cleanStart.equals(gs.getStartTime())) continue;
            if (!hasUserName) {
                if (fallbackMatch == null || (!fallbackMatch.isHasAlarm() && gs.isHasAlarm())) {
                    fallbackMatch = gs;
                }
                continue;
            }
            boolean matchesUser = com.asystent.kinowy.utils.ShiftUtils.isSelfShift(gs, userName, null, null);
            boolean matchesGeneric = "Użytkownik".equalsIgnoreCase(gs.getName());
            if (matchesUser) {
                if (exactMatch == null
                        || (!exactMatch.isHasAlarm() && gs.isHasAlarm())
                        || (!exactMatch.isManuallyEdited() && gs.isManuallyEdited())) {
                    exactMatch = gs;
                }
            } else if (matchesGeneric) {
                if (fallbackMatch == null || (!fallbackMatch.isHasAlarm() && gs.isHasAlarm())) {
                    fallbackMatch = gs;
                }
            }
        }
        return exactMatch != null ? exactMatch : fallbackMatch;
    }

    /**
     * Pobiera zmiany z aktywnym alarmem należące jednoznacznie do użytkownika
     * (przez {@link com.asystent.kinowy.utils.ShiftUtils#isSelfShift}, bez SQL LIKE).
     */
    default List<GlobalShift> getUserShiftsWithAlarms(String userName) {
        List<GlobalShift> allAlarmed = getShiftsWithAlarms();
        if (allAlarmed == null || allAlarmed.isEmpty()) return java.util.Collections.emptyList();
        if (userName == null || userName.trim().isEmpty()) return allAlarmed;
        List<GlobalShift> result = new java.util.ArrayList<>();
        for (GlobalShift gs : allAlarmed) {
            if (gs == null) continue;
            if (com.asystent.kinowy.utils.ShiftUtils.isSelfShift(gs, userName, null, null)
                    || "Użytkownik".equalsIgnoreCase(gs.getName())) {
                result.add(gs);
            }
        }
        return result;
    }
    @Query("SELECT * FROM global_shifts WHERE date = :date AND is_deleted = 0 ORDER BY start_time ASC")
    List<GlobalShift> getShiftsByDateRaw(String date);

    /**
     * Pobiera wszystkie zmiany dla danej daty (z deduplikacją rekordów współdzielonych przez wiele źródeł).
     * Synchroniczne — wywoływać na wątku w tle.
     *
     * @param date data w formacie yyyy-MM-dd
     * @return lista zmian wszystkich pracowników w tym dniu
     */
    default List<GlobalShift> getShiftsByDate(String date) {
        return deduplicateByBusinessKey(getShiftsByDateRaw(date));
    }

    @Query("SELECT * FROM global_shifts WHERE date = :date AND is_deleted = 0 AND name != :excludeName ORDER BY start_time ASC")
    List<GlobalShift> getCrewByDateExcludingRaw(String date, String excludeName);

    /**
     * Jak getShiftsByDate, ale pomija rekord użytkownika (po imieniu) — używane
     * przez widget żeby nie pokazywał siebie w liście ekipy.
     *
     * @param date       data yyyy-MM-dd
     * @param excludeName imię i nazwisko użytkownika do pominięcia
     */
    default List<GlobalShift> getCrewByDateExcluding(String date, String excludeName) {
        return deduplicateByBusinessKey(getCrewByDateExcludingRaw(date, excludeName));
    }


    /**
     * Zwraca unikalne imiona pracowników posortowane alfabetycznie.
     * <p>
     * Zastępuje stary słownik {@code active_employees} — źródłem prawdy
     * jest teraz tabela {@code global_shifts} (Single Source of Truth).
     */
    @Query("SELECT DISTINCT name FROM global_shifts WHERE is_deleted = 0 ORDER BY name ASC")
    LiveData<List<String>> getActiveEmployeeNames();

    @Query("SELECT DISTINCT name FROM global_shifts WHERE is_deleted = 0 AND date >= :sinceDate ORDER BY name ASC")
    LiveData<List<String>> getActiveEmployeeNamesSince(String sinceDate);

    @Query("SELECT MAX(date) FROM global_shifts WHERE name = :name AND is_deleted = 0")
    String getLatestShiftDateForEmployee(String name);

    @Query("SELECT DISTINCT category FROM global_shifts WHERE name = :name AND is_deleted = 0")
    List<String> getCategoriesForEmployee(String name);

    /**
     * Sprawdza, czy istnieje ręcznie edytowany lub usunięty rekord o tych samych danych
     * (dla konkretnego pracownika, daty i godziny startu — bez blokowania niezależnych zmian tego samego dnia).
     * Używane w {@link #insertAllSafe(List)} do ochrony manualnych zmian.
     */
    @Query("SELECT COUNT(*) FROM global_shifts " +
           "WHERE LOWER(name) = LOWER(:name) AND date = :date " +
           "AND (is_manually_edited = 1 OR is_deleted = 1) " +
           "AND (start_time = :startTime OR start_time = '' OR :startTime = '')")
    int countManuallyEditedConflict(String name, String date, String startTime);

    @Query("SELECT COUNT(*) FROM global_shifts " +
           "WHERE name = :name AND date = :date " +
           "AND (is_manually_edited = 1 OR is_deleted = 1)")
    int countManuallyEditedByNameAndDate(String name, String date);

    /**
     * Wstawia listę zmian z Excela, chroniąc ręcznie edytowane rekordy.
     * <p>
     * Dla każdej zmiany sprawdza, czy istnieje ręczny override
     * dla konkretnej zmiany (imię, data i godzina startu) — jeśli tak, pomija wstawianie.
     * Normalizuje też puste wartości startTime/endTime (brak SQL NULL w indeksie UNIQUE).
     * <p>
     * <b>Wywoływać na wątku w tle.</b>
     */
    default void insertAllSafe(List<GlobalShift> shifts) {
        if (shifts == null || shifts.isEmpty()) return;

        // Zbieramy bezpieczne rekordy do wstawienia — jedna transakcja zamiast N
        List<GlobalShift> safeToInsert = new java.util.ArrayList<>();
        for (GlobalShift gs : shifts) {
            if (gs == null) continue;
            gs.setStartTime(gs.getStartTime());
            gs.setEndTime(gs.getEndTime());
            gs.setSourceType(gs.getSourceType());
            gs.setSourceId(gs.getSourceId());
            if (gs.getStartTime() == null || gs.getStartTime().isEmpty()) {
                continue;
            }
            int manualCount = countManuallyEditedByNameAndDate(gs.getName(), gs.getDate());
            if (manualCount == 0 || countManuallyEditedConflict(gs.getName(), gs.getDate(), gs.getStartTime()) == 0) {
                safeToInsert.add(gs);
            }
        }

        // Wstaw wszystkie bezpieczne rekordy jednym wywołaniem (batch insert)
        if (!safeToInsert.isEmpty()) {
            insertAll(safeToInsert);
        }
    }

    @Query("DELETE FROM global_shifts WHERE date = :date AND is_manually_edited = 0")
    void deleteNonManualGlobalShiftsForDate(String date);

    @Query("DELETE FROM global_shifts WHERE date = :date AND LOWER(name) = LOWER(:name) AND is_manually_edited = 0")
    void deleteNonManualGlobalShiftsForDateAndName(String date, String name);

    @Query("DELETE FROM global_shifts WHERE date = :date AND LOWER(name) = LOWER(:name) AND is_manually_edited = 0 AND source_type = :sourceType")
    void deleteNonManualGlobalShiftsForDateNameAndSource(String date, String name, String sourceType);

    @Query("SELECT * FROM global_shifts WHERE is_deleted = 0 ORDER BY date ASC, start_time ASC")
    List<GlobalShift> getAllGlobalShiftsRawSync();

    default List<GlobalShift> getAllGlobalShiftsSync() {
        return deduplicateByBusinessKey(getAllGlobalShiftsRawSync());
    }

    default List<GlobalShift> deduplicateByBusinessKey(List<GlobalShift> raw) {
        if (raw == null || raw.isEmpty()) return raw != null ? raw : java.util.Collections.emptyList();
        java.util.Map<String, GlobalShift> merged = new java.util.LinkedHashMap<>();
        for (GlobalShift gs : raw) {
            if (gs == null) continue;
            String n = gs.getName() != null ? gs.getName().trim().toLowerCase(java.util.Locale.ROOT) : "";
            String d = gs.getDate() != null ? gs.getDate().trim() : "";
            String s = gs.getStartTime() != null ? gs.getStartTime().trim() : "";
            String e = gs.getEndTime() != null ? gs.getEndTime().trim() : "";
            String key = n + "|" + d + "|" + s + "|" + e;

            GlobalShift existing = merged.get(key);
            if (existing == null) {
                merged.put(key, gs);
            } else {
                boolean pickCandidate = (!existing.isHasAlarm() && gs.isHasAlarm())
                        || (existing.isHasAlarm() == gs.isHasAlarm() && !existing.isManuallyEdited() && gs.isManuallyEdited());
                if (pickCandidate) {
                    if (existing.isHasAlarm() && !gs.isHasAlarm()) {
                        gs.setHasAlarm(true);
                        gs.setAlarmOffsetMinutes(existing.getAlarmOffsetMinutes());
                    }
                    merged.put(key, gs);
                } else if (gs.isHasAlarm() && !existing.isHasAlarm()) {
                    existing.setHasAlarm(true);
                    existing.setAlarmOffsetMinutes(gs.getAlarmOffsetMinutes());
                }
            }
        }
        return new java.util.ArrayList<>(merged.values());
    }
}
