package com.asystent.kinowy.ui;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.ActionBarDrawerToggle;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.ViewModelProvider;

import com.asystent.kinowy.R;
import com.asystent.kinowy.models.Shift;
import com.asystent.kinowy.notifications.NotificationScheduler;
import com.asystent.kinowy.viewmodel.MainViewModel;
import com.asystent.kinowy.widget.ShiftWidgetProvider;
import com.google.android.gms.auth.api.signin.GoogleSignIn;
import com.google.android.gms.auth.api.signin.GoogleSignInAccount;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.navigation.NavigationView;

import java.util.List;

/**
 * Główna aktywność aplikacji KinoBot.
 * <p>
 * Host nawigacji — zarządza fragmentami za pomocą {@link DrawerLayout} + {@link NavigationView}.
 * Fragmenty przełączane przez hide/show (bez re-create przy każdym tapie).
 * <p>
 * Fragmenty:
 * <ul>
 *   <li>{@link DashboardFragment}  — Pulpit (sync, carousel zmian)</li>
 *   <li>{@link ScheduleFragment}   — Grafik (lista zmian + dialogi)</li>
 *   <li>{@link FinanceFragment}    — Finanse (payroll, napiwki, straty)</li>
 *   <li>{@link ProfileFragment}    — Profil (imię, stawka, ustawienia)</li>
 * </ul>
 */
public class MainActivity extends AppCompatActivity
        implements NavigationView.OnNavigationItemSelectedListener {

    private MainViewModel viewModel;

    // ─── Fragmenty (zarządzane zgodnie z cyklem życia Androida) ───────────────
    private DashboardFragment dashboardFragment;
    private ScheduleFragment  scheduleFragment;
    private FinanceFragment   financeFragment;
    private ProfileFragment   profileFragment;
    private StatisticsFragment statisticsFragment;
    private Fragment activeFragment;
    private static final String KEY_SELECTED_NAV_ID = "selected_nav_id";
    private int selectedNavId = R.id.nav_dashboard;

    // ─── Drawer ─────────────────────────────────────────────────────────────────
    private DrawerLayout    drawerLayout;
    private NavigationView  navigationView;

    // ─── Easter Egg: 7 kliknięć w TYTUŁ toolbara ────────────────────────────────
    private long[]  mHits     = new long[7];
    private int     mHitCount = 0;
    private Toast   easterEggToast;

    // ────────────────────────────────────────────────────────────────────────────

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        if (savedInstanceState != null) {
            selectedNavId = savedInstanceState.getInt(KEY_SELECTED_NAV_ID, R.id.nav_dashboard);
        }
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        // ─── ViewModel ──────────────────────────────────────────────────────────
        viewModel = new ViewModelProvider(this).get(MainViewModel.class);

        // ─── Toolbar ────────────────────────────────────────────────────────────
        Toolbar toolbar = findViewById(R.id.toolbar_main);
        setSupportActionBar(toolbar);

        // ─── Drawer + Toggle (hamburger ☰) ──────────────────────────────────────
        drawerLayout   = findViewById(R.id.drawer_layout);
        navigationView = findViewById(R.id.navigation_view);

        // ─── Edge-to-Edge WindowInsets (Android 15/16, targetSdk 36) ────────────
        applySystemBarInsets();

        ActionBarDrawerToggle toggle = new ActionBarDrawerToggle(
                this, drawerLayout, toolbar,
                R.string.navigation_drawer_open,
                R.string.navigation_drawer_close);
        drawerLayout.addDrawerListener(toggle);
        toggle.syncState();

        navigationView.setNavigationItemSelectedListener(this);

        // ─── Easter Egg — klik w TYTUŁ toolbara (TextView w środku) ────────────
        setupEasterEgg(toolbar);

        // ─── Zarządzanie fragmentami (odporne na restart procesu / powrót po czasie) ───
        if (savedInstanceState == null) {
            dashboardFragment = new DashboardFragment();
            scheduleFragment = new ScheduleFragment();
            financeFragment = new FinanceFragment();
            profileFragment = new ProfileFragment();
            statisticsFragment = new StatisticsFragment();

            activeFragment = getFragmentForNavId(selectedNavId);
            androidx.fragment.app.FragmentTransaction tx = getSupportFragmentManager().beginTransaction();
            Fragment[] allFragments = {profileFragment, financeFragment, scheduleFragment, statisticsFragment, dashboardFragment};
            String[] allTags = {"profile", "finance", "schedule", "statistics", "dashboard"};
            for (int i = 0; i < allFragments.length; i++) {
                tx.add(R.id.fragment_container, allFragments[i], allTags[i]);
                if (allFragments[i] != activeFragment) {
                    tx.hide(allFragments[i]);
                }
            }
            tx.commit();
        } else {
            dashboardFragment = (DashboardFragment) getSupportFragmentManager().findFragmentByTag("dashboard");
            scheduleFragment = (ScheduleFragment) getSupportFragmentManager().findFragmentByTag("schedule");
            financeFragment = (FinanceFragment) getSupportFragmentManager().findFragmentByTag("finance");
            profileFragment = (ProfileFragment) getSupportFragmentManager().findFragmentByTag("profile");
            statisticsFragment = (StatisticsFragment) getSupportFragmentManager().findFragmentByTag("statistics");

            if (dashboardFragment == null) dashboardFragment = new DashboardFragment();
            if (scheduleFragment == null) scheduleFragment = new ScheduleFragment();
            if (financeFragment == null) financeFragment = new FinanceFragment();
            if (profileFragment == null) profileFragment = new ProfileFragment();
            if (statisticsFragment == null) statisticsFragment = new StatisticsFragment();

            activeFragment = getFragmentForNavId(selectedNavId);
        }
        navigationView.setCheckedItem(selectedNavId);

        // ─── Alarms — obserwuj zmiany i przelicz alarmy ─────────────────────────
        viewModel.getAllShifts().observe(this, shifts -> {
            if (shifts != null) {
                NotificationScheduler.scheduleAlarms(this, shifts);
            }
        });

        // ─── Uprawnienie do powiadomień (Android 13+) ────────────────────────────
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(
                        new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 101);
            }
        }

        // ─── Deep-link przy zimnym starcie (widget kliknięty gdy apka była zamknięta) ──
        final String coldStartDate = getIntent().getStringExtra(ShiftWidgetProvider.EXTRA_OPEN_SHIFT_DATE);
        final int coldStartId = getIntent().getIntExtra(ShiftWidgetProvider.EXTRA_OPEN_SHIFT_ID, -1);
        if (coldStartDate != null && !coldStartDate.isEmpty()) {
            getIntent().removeExtra(ShiftWidgetProvider.EXTRA_OPEN_SHIFT_DATE);
            getIntent().removeExtra(ShiftWidgetProvider.EXTRA_OPEN_SHIFT_ID);

            // Obserwator jednorazowy — po otwarciu zmiany natychmiast się wyrejestrowuje,
            // zapobiegając ponownemu wywoływaniu i crashom przy kolejnych edycjach zmian.
            final androidx.lifecycle.Observer<List<Shift>>[] oneTimeObserver = new androidx.lifecycle.Observer[1];
            oneTimeObserver[0] = shifts -> {
                if (shifts != null && !shifts.isEmpty()) {
                    viewModel.getAllShifts().removeObserver(oneTimeObserver[0]);
                    openShiftByIdOrDate(coldStartId, coldStartDate);
                }
            };
            viewModel.getAllShifts().observe(this, oneTimeObserver[0]);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (com.asystent.kinowy.alarm.AlarmScheduler.canScheduleExactAlarms(this)) {
            if (com.asystent.kinowy.alarm.AlarmScheduler.isAlarmDegraded(this)) {
                com.asystent.kinowy.alarm.AlarmScheduler.setAlarmDegraded(this, false);
            }
            return;
        }
        if (com.asystent.kinowy.alarm.AlarmScheduler.isAlarmDegraded(this)
                || !com.asystent.kinowy.alarm.AlarmScheduler.canScheduleExactAlarms(this)) {
            View root = findViewById(R.id.fragment_container);
            if (root != null) {
                com.google.android.material.snackbar.Snackbar snackbar =
                        com.google.android.material.snackbar.Snackbar.make(
                                root,
                                "Uwaga: Budzik działa w trybie przybliżonym (brak uprawnienia do dokładnych alarmów)",
                                com.google.android.material.snackbar.Snackbar.LENGTH_LONG);
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    snackbar.setAction("Włącz", v -> {
                        android.content.Intent intent = new android.content.Intent(
                                android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                android.net.Uri.parse("package:" + getPackageName()));
                        startActivity(intent);
                    });
                }
                snackbar.show();
            }
        }
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt(KEY_SELECTED_NAV_ID, selectedNavId);
    }

    private Fragment getFragmentForNavId(int id) {
        if (id == R.id.nav_schedule) return scheduleFragment;
        if (id == R.id.nav_finance) return financeFragment;
        if (id == R.id.nav_profile) return profileFragment;
        if (id == R.id.nav_statistics) return statisticsFragment;
        return dashboardFragment;
    }

    // ─── NavigationView.OnNavigationItemSelectedListener ────────────────────────

    @Override
    public boolean onNavigationItemSelected(@NonNull MenuItem item) {
        Fragment selected;
        int id = item.getItemId();

        if      (id == R.id.nav_dashboard) selected = dashboardFragment;
        else if (id == R.id.nav_schedule)  selected = scheduleFragment;
        else if (id == R.id.nav_finance)   selected = financeFragment;
        else if (id == R.id.nav_profile)   selected = profileFragment;
        else if (id == R.id.nav_statistics) selected = statisticsFragment;
        else return false;

        selectedNavId = id;
        showFragment(selected);
        drawerLayout.closeDrawers();
        return true;
    }

    /** Podmienia widoczny fragment bez re-tworzenia ukrytych. */
    private void showFragment(Fragment fragment) {
        if (fragment == null) return;
        Fragment preview = getSupportFragmentManager().findFragmentByTag("import_preview");
        if (preview != null) {
            if (viewModel != null) {
                viewModel.clearPendingImport();
            }
            getSupportFragmentManager().popBackStackImmediate();
        }
        if (fragment == activeFragment && !fragment.isHidden()) return;
        androidx.fragment.app.FragmentTransaction tx = getSupportFragmentManager().beginTransaction();
        if (activeFragment != null && activeFragment != fragment) {
            tx.hide(activeFragment);
        }
        if (!fragment.isAdded()) {
            tx.add(R.id.fragment_container, fragment);
        } else {
            tx.show(fragment);
        }
        tx.commitAllowingStateLoss();
        activeFragment = fragment;
    }

    // ─── Back — zamknij szufladę zanim wyjdziesz z apki ────────────────────────

    @Override
    public void onBackPressed() {
        if (drawerLayout.isDrawerOpen(androidx.core.view.GravityCompat.START)) {
            drawerLayout.closeDrawer(androidx.core.view.GravityCompat.START);
        } else {
            Fragment preview = getSupportFragmentManager().findFragmentByTag("import_preview");
            if (preview != null && preview.isVisible()) {
                MainViewModel viewModel = new androidx.lifecycle.ViewModelProvider(this).get(MainViewModel.class);
                viewModel.clearPendingImport();
            }
            super.onBackPressed();
        }
    }

    // ─── Easter Egg ─────────────────────────────────────────────────────────────

    /**
     * Podpina Easter Egg pod pierwszy TextView w toolbarze (= tytuł "KinoBot").
     * Wymaga 7 kliknięć w ciągu 3 sekund.
     */
    private void setupEasterEgg(Toolbar toolbar) {
        // Szukamy TextView z tytułem wewnątrz toolbara
        for (int i = 0; i < toolbar.getChildCount(); i++) {
            View child = toolbar.getChildAt(i);
            if (child instanceof TextView) {
                child.setOnClickListener(v -> handleEasterEggTap());
                break;
            }
        }
    }

    private void handleEasterEggTap() {
        System.arraycopy(mHits, 1, mHits, 0, mHits.length - 1);
        mHits[mHits.length - 1] = SystemClock.uptimeMillis();
        mHitCount++;

        buzzEasterEgg(mHitCount);

        final int REQUIRED = 7;
        if (mHitCount > 0 && mHitCount < REQUIRED) {
            if (easterEggToast != null) easterEggToast.cancel();
            easterEggToast = Toast.makeText(
                    this,
                    "Jeszcze " + (REQUIRED - mHitCount) + " kliknięć...",
                    Toast.LENGTH_SHORT);
            easterEggToast.show();
        }

        if (mHits[0] >= (SystemClock.uptimeMillis() - 3000)) {
            mHits = new long[7];
            mHitCount = 0;
            if (easterEggToast != null) easterEggToast.cancel();
            new Handler(Looper.getMainLooper()).postDelayed(this::checkEasterEgg, 600);
        }
    }

    /** Wibracja feedbacku — buzz rośnie z każdym kliknięciem po 4. */
    private void buzzEasterEgg(int count) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) return;
        Vibrator vib = (Vibrator) getSystemService(VIBRATOR_SERVICE);
        if (vib == null || !vib.hasVibrator()) return;
        long duration = count >= 4 ? 60 : 20;
        vib.vibrate(VibrationEffect.createOneShot(duration, VibrationEffect.DEFAULT_AMPLITUDE));
    }

    private void checkEasterEgg() {
        GoogleSignInAccount account = GoogleSignIn.getLastSignedInAccount(this);
        if (account != null && account.getEmail() != null
                && "kacperwerner05@gmail.com".equals(account.getEmail())) {
            showHallOfFame();
        }
    }

    private void showHallOfFame() {
        View dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_hall_of_fame, null);
        new MaterialAlertDialogBuilder(this)
                .setView(dialogView)
                .setCancelable(false)
                .setPositiveButton("Dzięki!", null)
                .show();
    }

    // ─── Deep-link z widgetu stack ───────────────────────────────────────────────

    /**
     * Wywoływane gdy widget stack kliknie kartę, a apka jest już otwarta (singleTop).
     * Przełącza na Grafik i otwiera dialog konkretnej zmiany.
     */
    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String shiftDate = intent.getStringExtra(ShiftWidgetProvider.EXTRA_OPEN_SHIFT_DATE);
        int shiftId = intent.getIntExtra(ShiftWidgetProvider.EXTRA_OPEN_SHIFT_ID, -1);
        if (shiftDate != null && !shiftDate.isEmpty()) {
            intent.removeExtra(ShiftWidgetProvider.EXTRA_OPEN_SHIFT_DATE);
            intent.removeExtra(ShiftWidgetProvider.EXTRA_OPEN_SHIFT_ID);
            openShiftByIdOrDate(shiftId, shiftDate);
        }
    }

    /**
     * P1 fix: Otwiera dialog zmiany, preferując lookup po ID (precyzyjny),
     * z fallbackiem na pierwsze dopasowanie po dacie.
     */
    private void openShiftByIdOrDate(int shiftId, String date) {
        if (isFinishing() || isDestroyed()) return;

        // Przełącz na Grafik przez drawer
        selectedNavId = R.id.nav_schedule;
        showFragment(scheduleFragment);
        navigationView.setCheckedItem(R.id.nav_schedule);

        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (isFinishing() || isDestroyed()) return;
            if (scheduleFragment == null || !scheduleFragment.isAdded() || scheduleFragment.getContext() == null) return;
            List<Shift> shifts = viewModel.getAllShifts().getValue();
            if (shifts == null) return;

            // Próba 1: szukaj po unikalnym ID bazy danych
            if (shiftId != -1) {
                for (Shift shift : shifts) {
                    if (shift.getId() == shiftId) {
                        scheduleFragment.openShiftDialog(shift);
                        return;
                    }
                }
            }
            // Próba 2 (fallback): pierwsze dopasowanie po dacie
            for (Shift shift : shifts) {
                if (date.equals(shift.getDate()) && !shift.isReplacement()) {
                    scheduleFragment.openShiftDialog(shift);
                    return;
                }
            }
        }, 300);
    }

    /**
     * Obsługa Edge-to-Edge dla Android 15/16 (targetSdk 36):
     * - AppBarLayout dostaje górny padding pod status bar i cutout (przycisk hamburgera ☰ jest w pełni pod paskiem stanu),
     * - fragment_container dostaje dolny i boczny padding pod pasek nawigacji / gestów,
     * - NavigationView i jego nagłówek dostają bezpieczne odstępy pod paski systemowe.
     */
    private void applySystemBarInsets() {
        WindowInsetsControllerCompat controller =
                new WindowInsetsControllerCompat(getWindow(), getWindow().getDecorView());
        controller.setAppearanceLightStatusBars(false);
        controller.setAppearanceLightNavigationBars(false);

        View appBarLayout = findViewById(R.id.app_bar_layout);
        if (appBarLayout != null) {
            final int abLeft = appBarLayout.getPaddingLeft();
            final int abTop = appBarLayout.getPaddingTop();
            final int abRight = appBarLayout.getPaddingRight();
            final int abBottom = appBarLayout.getPaddingBottom();
            ViewCompat.setOnApplyWindowInsetsListener(appBarLayout, (v, windowInsets) -> {
                Insets bars = windowInsets.getInsets(
                        WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
                v.setPadding(abLeft + bars.left, abTop + bars.top, abRight + bars.right, abBottom);
                return windowInsets;
            });
        }

        View fragmentContainer = findViewById(R.id.fragment_container);
        if (fragmentContainer != null) {
            final int fcLeft = fragmentContainer.getPaddingLeft();
            final int fcTop = fragmentContainer.getPaddingTop();
            final int fcRight = fragmentContainer.getPaddingRight();
            final int fcBottom = fragmentContainer.getPaddingBottom();
            ViewCompat.setOnApplyWindowInsetsListener(fragmentContainer, (v, windowInsets) -> {
                Insets bars = windowInsets.getInsets(
                        WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
                v.setPadding(fcLeft + bars.left, fcTop, fcRight + bars.right, fcBottom + bars.bottom);
                return windowInsets;
            });
        }

        if (navigationView != null) {
            final View navHeader = navigationView.getHeaderCount() > 0 ? navigationView.getHeaderView(0) : null;
            final int hLeft = navHeader != null ? navHeader.getPaddingLeft() : 0;
            final int hTop = navHeader != null ? navHeader.getPaddingTop() : 0;
            final int hRight = navHeader != null ? navHeader.getPaddingRight() : 0;
            final int hBottom = navHeader != null ? navHeader.getPaddingBottom() : 0;
            final int navLeft = navigationView.getPaddingLeft();
            final int navTop = navigationView.getPaddingTop();
            final int navRight = navigationView.getPaddingRight();
            final int navBottom = navigationView.getPaddingBottom();
            ViewCompat.setOnApplyWindowInsetsListener(navigationView, (v, windowInsets) -> {
                Insets bars = windowInsets.getInsets(
                        WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
                if (navHeader != null) {
                    navHeader.setPadding(hLeft + bars.left, hTop + bars.top, hRight, hBottom);
                }
                v.setPadding(navLeft + bars.left, navTop, navRight, navBottom + bars.bottom);
                return windowInsets;
            });
        }

        if (drawerLayout != null) {
            ViewCompat.requestApplyInsets(drawerLayout);
        }
    }
}
