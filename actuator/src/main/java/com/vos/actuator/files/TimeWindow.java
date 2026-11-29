package com.vos.actuator.files;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Half-open modified-time window {@code [fromMs, toMs)} in epoch milliseconds, resolved against the
 * device clock and time zone (M3-FILE-01 #171).
 */
public record TimeWindow(long fromMs, long toMs) {
    private static final Pattern LAST_N_DAYS = Pattern.compile("(?:last|past) (\\d{1,3}) days?");

    public boolean contains(long ms) {
        return ms >= fromMs && ms < toMs;
    }

    /** Calendar day before today in {@code zone}. */
    public static TimeWindow yesterday(long nowMs, ZoneId zone) {
        LocalDate today = localDate(nowMs, zone);
        return new TimeWindow(startOf(today.minusDays(1), zone), startOf(today, zone));
    }

    /** Today so far, from local midnight through now (inclusive). */
    public static TimeWindow today(long nowMs, ZoneId zone) {
        return new TimeWindow(startOf(localDate(nowMs, zone), zone), nowMs + 1);
    }

    /** The last {@code n} calendar days before today plus today so far. */
    public static TimeWindow lastDays(long nowMs, ZoneId zone, int n) {
        if (n < 1 || n > 366) {
            throw new IllegalArgumentException("days out of range");
        }
        return new TimeWindow(startOf(localDate(nowMs, zone).minusDays(n), zone), nowMs + 1);
    }

    /** "last week": the 7 calendar days before today plus today so far. */
    public static TimeWindow lastWeek(long nowMs, ZoneId zone) {
        return lastDays(nowMs, zone, 7);
    }

    /** "last month": the 30 calendar days before today plus today so far. */
    public static TimeWindow lastMonth(long nowMs, ZoneId zone) {
        return lastDays(nowMs, zone, 30);
    }

    /**
     * Parses an owner phrase ({@code today}, {@code yesterday}, {@code last week},
     * {@code this week}, {@code last month}, {@code last N days}). Returns {@code null} if unknown,
     * so the caller can refuse honestly instead of guessing.
     */
    public static TimeWindow parse(String phrase, long nowMs, ZoneId zone) {
        if (phrase == null) {
            return null;
        }
        String p = phrase.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        switch (p) {
            case "today":
                return today(nowMs, zone);
            case "yesterday":
                return yesterday(nowMs, zone);
            case "last week":
            case "past week":
            case "this week":
                return lastWeek(nowMs, zone);
            case "last month":
            case "past month":
                return lastMonth(nowMs, zone);
            default:
                break;
        }
        Matcher m = LAST_N_DAYS.matcher(p);
        if (m.matches()) {
            int n = Integer.parseInt(m.group(1));
            if (n >= 1 && n <= 366) {
                return lastDays(nowMs, zone, n);
            }
        }
        return null;
    }

    private static LocalDate localDate(long nowMs, ZoneId zone) {
        return Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate();
    }

    private static long startOf(LocalDate day, ZoneId zone) {
        return day.atStartOfDay(zone).toInstant().toEpochMilli();
    }
}
