package com.tcrm.admin.integration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class OnSaleItemCounterTest {
  private static final DateTimeFormatter TIME =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final LocalDateTime RANGE_END = LocalDateTime.of(2026, 12, 12, 0, 0);

  @Test
  void returnsAnUnfilteredTotalBelowTheCap() {
    AtomicInteger calls = new AtomicInteger();
    OnSaleItemCounter.TotalQuery query =
        (start, end) -> {
          calls.incrementAndGet();
          assertThat(start).isNull();
          assertThat(end).isNull();
          return 37;
        };

    Integer count = new OnSaleItemCounter().count(query, RANGE_END);

    assertThat(count).isEqualTo(37);
    assertThat(calls).hasValue(1);
  }

  @Test
  void asksTheCallerToPageWhenTotalIsMissing() {
    AtomicInteger calls = new AtomicInteger();
    Integer count =
        new OnSaleItemCounter()
            .count(
                (start, end) -> {
                  calls.incrementAndGet();
                  return null;
                },
                RANGE_END);

    assertThat(count).isNull();
    assertThat(calls).hasValue(1);
  }

  @Test
  void sumsSaturatedWindowsWithoutCountingTheSharedSecondTwice() {
    TreeMap<LocalDateTime, Integer> items = new TreeMap<>();
    items.put(LocalDateTime.of(2026, 11, 15, 8, 0), 19_948);
    items.put(LocalDateTime.of(2026, 12, 5, 8, 0), 10_239);
    items.put(LocalDateTime.of(2026, 12, 10, 14, 3, 9), 2_713);
    long seconds = Duration.between(OnSaleItemCounter.EARLIEST, RANGE_END).getSeconds();
    items.put(OnSaleItemCounter.EARLIEST.plusSeconds(seconds / 2), 1);
    int expected = 19_948 + 10_239 + 2_713 + 1;

    AtomicInteger calls = new AtomicInteger();
    Integer count =
        new OnSaleItemCounter().count(capped(items, calls), RANGE_END);

    assertThat(count).isEqualTo(expected);
    assertThat(calls.get()).isGreaterThan(1).isLessThan(40);
  }

  @Test
  void countsAnExactCapBySplittingInsteadOfTrustingIt() {
    TreeMap<LocalDateTime, Integer> items = new TreeMap<>();
    items.put(LocalDateTime.of(2026, 12, 1, 0, 0), 10_000);
    items.put(LocalDateTime.of(2026, 12, 2, 0, 0), 10_000);

    Integer count = new OnSaleItemCounter().count(capped(items, new AtomicInteger()), RANGE_END);

    assertThat(count).isEqualTo(20_000);
  }

  @Test
  void failsWhenOneSecondStaysSaturated() {
    TreeMap<LocalDateTime, Integer> items = new TreeMap<>();
    items.put(LocalDateTime.of(2026, 12, 10, 14, 3, 9), 20_000);

    assertThatThrownBy(
            () -> new OnSaleItemCounter().count(capped(items, new AtomicInteger()), RANGE_END))
        .isInstanceOf(BusinessException.class)
        .extracting(error -> ((BusinessException) error).getErrorCode())
        .isEqualTo(ErrorCode.WEIDIAN_API_FAILED);
  }

  @Test
  void failsWhenTheCoveredRangeCannotExplainTheCap() {
    TreeMap<LocalDateTime, Integer> items = new TreeMap<>();
    items.put(LocalDateTime.of(1999, 6, 1, 0, 0), 20_000);

    assertThatThrownBy(
            () -> new OnSaleItemCounter().count(capped(items, new AtomicInteger()), RANGE_END))
        .isInstanceOf(BusinessException.class)
        .extracting(error -> ((BusinessException) error).getErrorCode())
        .isEqualTo(ErrorCode.WEIDIAN_API_FAILED);
  }

  @Test
  void failsWhenAWindowOmitsTotalOrTheRequestBudgetIsSpent() {
    assertThatThrownBy(
            () ->
                new OnSaleItemCounter()
                    .count(
                        (start, end) -> start == null ? OnSaleItemCounter.TOTAL_CAP : null,
                        RANGE_END))
        .isInstanceOf(BusinessException.class);

    assertThatThrownBy(
            () ->
                new OnSaleItemCounter(3)
                    .count((start, end) -> OnSaleItemCounter.TOTAL_CAP, RANGE_END))
        .isInstanceOf(BusinessException.class)
        .extracting(error -> ((BusinessException) error).getErrorCode())
        .isEqualTo(ErrorCode.WEIDIAN_API_FAILED);
  }

  private static OnSaleItemCounter.TotalQuery capped(
      TreeMap<LocalDateTime, Integer> items, AtomicInteger calls) {
    int all = items.values().stream().mapToInt(Integer::intValue).sum();
    return (start, end) -> {
      calls.incrementAndGet();
      int matched = start == null ? all : matched(items, start, end);
      return Math.min(matched, OnSaleItemCounter.TOTAL_CAP);
    };
  }

  private static int matched(TreeMap<LocalDateTime, Integer> items, String start, String end) {
    LocalDateTime from = LocalDateTime.parse(start, TIME);
    LocalDateTime to = LocalDateTime.parse(end, TIME);
    int matched = 0;
    for (var entry : items.subMap(from, true, to, true).entrySet()) {
      matched += entry.getValue();
    }
    return matched;
  }
}
