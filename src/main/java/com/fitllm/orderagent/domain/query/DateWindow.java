package com.fitllm.orderagent.domain.query;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

/** 日期区间包含起始日，不包含截止日。 */
public record DateWindow(LocalDate from, LocalDate toExclusive) {

    public DateWindow {
        if (from == null || toExclusive == null || !from.isBefore(toExclusive)) {
            throw new IllegalArgumentException("日期区间必须满足 from < toExclusive");
        }
        if (ChronoUnit.DAYS.between(from, toExclusive) > 366) {
            throw new IllegalArgumentException("单个日期区间最多 366 天");
        }
    }
}
