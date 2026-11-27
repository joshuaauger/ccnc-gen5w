package dev.ccnc.climate;

import android.os.SystemClock;

/**
 * Optimistic updates. The car takes a moment to apply a change and keeps reporting the old values meanwhile, so
 * showing every report made the screen flick back and forth after each press. What the owner asked for stays on
 * screen until {@link #HOLD_MS} after the last press; then the car's own report is shown again (so a refused
 * change still shows the truth). Each further press is sent from what was already asked for, not from the car's
 * not-yet-updated report, so two quick taps don't send the first step twice.
 */
final class Optimistic {
    static final long HOLD_MS = 3000;

    private Climate.State asked;
    private long until;

    /** What a new change is sent from: the last request while it's held, else the car's report. */
    Climate.State base(Climate.State car) { return asked != null && holding() ? asked : car; }

    /** A change was sent: hold it on screen. */
    void sent(Climate.State s) {
        asked = s.copy();
        until = SystemClock.uptimeMillis() + HOLD_MS;
    }

    boolean holding() { return SystemClock.uptimeMillis() < until; }

    void release() { asked = null; }
}
