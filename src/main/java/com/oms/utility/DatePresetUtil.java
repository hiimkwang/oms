package com.oms.utility;

import java.time.DayOfWeek;
import java.time.LocalDateTime;
import java.time.temporal.TemporalAdjusters;

/**
 * Xử lý bộ lọc thời gian chuẩn toàn hệ thống (đồng bộ với OMS_DATE_PRESETS trong fragments/layout.html):
 * today / yesterday / thisWeek / lastWeek / thisMonth / lastMonth / thisYear / lastYear / custom.
 * Tuần tính từ Thứ 2 đến Chủ nhật.
 */
public final class DatePresetUtil {

    private DatePresetUtil() {
    }

    public record DateRange(LocalDateTime start, LocalDateTime end) {
    }

    /**
     * Trả về khoảng thời gian [start, end] theo preset.
     * Với preset = custom: giữ nguyên start/end truyền vào, thiếu thì mặc định là hôm nay.
     */
    public static DateRange resolve(String preset, LocalDateTime start, LocalDateTime end) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime startOfToday = now.toLocalDate().atStartOfDay();

        if ("custom".equals(preset)) {
            if (start == null) start = startOfToday;
            if (end == null) end = endOfDay(now);
            return new DateRange(start, end);
        }

        return switch (preset == null ? "" : preset) {
            case "yesterday" -> new DateRange(startOfToday.minusDays(1), endOfDay(now.minusDays(1)));
            case "thisWeek" -> new DateRange(
                    startOfToday.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)),
                    endOfDay(now.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY))));
            case "lastWeek" -> new DateRange(
                    startOfToday.minusWeeks(1).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)),
                    endOfDay(now.minusWeeks(1).with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY))));
            case "thisMonth" -> new DateRange(
                    startOfToday.withDayOfMonth(1),
                    endOfDay(now.with(TemporalAdjusters.lastDayOfMonth())));
            case "lastMonth" -> new DateRange(
                    startOfToday.minusMonths(1).withDayOfMonth(1),
                    endOfDay(now.minusMonths(1).with(TemporalAdjusters.lastDayOfMonth())));
            case "thisQuarter" -> {
                int quarterStartMonth = ((now.getMonthValue() - 1) / 3) * 3 + 1;
                LocalDateTime qStart = startOfToday.withMonth(quarterStartMonth).withDayOfMonth(1);
                yield new DateRange(qStart, endOfDay(qStart.plusMonths(2).with(TemporalAdjusters.lastDayOfMonth())));
            }
            case "thisYear" -> new DateRange(
                    startOfToday.withDayOfYear(1),
                    endOfDay(now.with(TemporalAdjusters.lastDayOfYear())));
            case "lastYear" -> new DateRange(
                    startOfToday.minusYears(1).withDayOfYear(1),
                    endOfDay(now.minusYears(1).with(TemporalAdjusters.lastDayOfYear())));
            default -> new DateRange(startOfToday, endOfDay(now)); // today
        };
    }

    private static LocalDateTime endOfDay(LocalDateTime d) {
        return d.toLocalDate().atTime(23, 59, 59);
    }
}
