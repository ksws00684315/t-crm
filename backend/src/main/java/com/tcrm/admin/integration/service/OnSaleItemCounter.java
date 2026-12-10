package com.tcrm.admin.integration.service;

import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * Counts on-sale Weidian items when {@code vdian.item.list.get} saturates {@code total_num}.
 *
 * <p>Production on 2026-12-10: an unwindowed list for SHOP-100000 returned {@code total_num} 20000
 * while disjoint update windows summed to about 32900. A wide window hit the same 20000 ceiling.
 * Both {@code update_start} and {@code update_end} are required, and both ends are inclusive, so
 * the next window starts one second later.
 */
final class OnSaleItemCounter {
  static final int TOTAL_CAP = 20_000;

  /**
   * Uncontended list calls from production were about one second each. Sixty calls stay inside the
   * 120s client timeout of the capacity refresh. The shared Weidian QPS limiter can still make one
   * refresh wait longer; that case fails the request instead of storing a partial count.
   */
  static final int MAX_REQUESTS = 60;
  static final LocalDateTime EARLIEST = LocalDateTime.of(2000, 1, 1, 0, 0);
  static final ZoneId WEIDIAN_ZONE = ZoneId.of("Asia/Shanghai");

  private static final DateTimeFormatter TIME =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  @FunctionalInterface
  interface TotalQuery {
    /**
     * {@code null} bounds mean the unfiltered list. A null result means {@code total_num} was
     * omitted.
     */
    Integer total(String updateStart, String updateEnd);
  }

  private final int maxRequests;
  private int requests;

  OnSaleItemCounter() {
    this(MAX_REQUESTS);
  }

  OnSaleItemCounter(int maxRequests) {
    this.maxRequests = maxRequests;
  }

  int requests() {
    return requests;
  }

  /**
   * @return the on-sale count, or {@code null} when the open list omits {@code total_num} and the
   *     caller should page
   */
  Integer count(TotalQuery query, LocalDateTime rangeEnd) {
    Integer open = query.total(null, null);
    requests = 1;
    if (open == null) {
      return null;
    }
    if (open < TOTAL_CAP) {
      return Math.max(0, open);
    }
    int counted = countWindow(query, EARLIEST, rangeEnd);
    if (counted < TOTAL_CAP) {
      throw new BusinessException(ErrorCode.WEIDIAN_API_FAILED);
    }
    return counted;
  }

  private int countWindow(TotalQuery query, LocalDateTime start, LocalDateTime end) {
    if (++requests > maxRequests) {
      throw new BusinessException(ErrorCode.WEIDIAN_API_FAILED);
    }
    Integer total = query.total(TIME.format(start), TIME.format(end));
    if (total == null) {
      throw new BusinessException(ErrorCode.WEIDIAN_API_FAILED);
    }
    if (total < TOTAL_CAP) {
      return Math.max(0, total);
    }
    if (!start.isBefore(end)) {
      throw new BusinessException(ErrorCode.WEIDIAN_API_FAILED);
    }
    long seconds = Duration.between(start, end).getSeconds();
    LocalDateTime mid = start.plusSeconds(seconds / 2);
    int left = countWindow(query, start, mid);
    LocalDateTime rightStart = mid.plusSeconds(1);
    if (rightStart.isAfter(end)) {
      return left;
    }
    return Math.addExact(left, countWindow(query, rightStart, end));
  }
}
