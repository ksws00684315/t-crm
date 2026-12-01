package com.tcrm.admin.commission.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tcrm.admin.commission.model.CommissionItemStateDO;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * Commission item snapshot SQL (task 62). Company isolation is the tenant plugin's job; the
 * aggregate queries group by KOL after the plugin adds its filter.
 */
@Mapper
public interface CommissionItemStateMapper extends BaseMapper<CommissionItemStateDO> {
  /**
   * Explicit columns of {@link CommissionItemStateDO} instead of SELECT * (task 145, audit C-02).
   */
  String SELECT_FROM =
      "SELECT id, tenant_id, order_id, order_item_id, kol_id, source_key, source_version, source_updated_at, basis_cny, successful_refund_cny, basis_includes_refund, settlement_state, settlement_time, completed_time, after_sales, verified, config_version, rule_version_id, accrued_commission_cny, released_commission_cny, release_basis, release_at, create_by, create_time, update_by, update_time, is_deleted FROM crm_commission_item_state ";

  @Select(
      SELECT_FROM
          + """
      WHERE order_item_id = #{orderItemId} FOR UPDATE
      """)
  CommissionItemStateDO lockByOrderItemId(@Param("orderItemId") long orderItemId);

  @Select(
      SELECT_FROM
          + """
      WHERE order_item_id = #{orderItemId}
      """)
  CommissionItemStateDO findByOrderItemId(@Param("orderItemId") long orderItemId);

  @Select(
      "<script>"
          + SELECT_FROM
          + "WHERE order_item_id IN "
          + "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>"
          + " AND is_deleted = FALSE ORDER BY order_item_id</script>")
  List<CommissionItemStateDO> listByOrderItemIds(@Param("ids") Collection<Long> ids);

  @Select(
      "<script>"
          + SELECT_FROM
          + "WHERE order_id IN "
          + "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>"
          + " AND is_deleted = FALSE ORDER BY order_id, order_item_id</script>")
  List<CommissionItemStateDO> listByOrderIds(@Param("ids") Collection<Long> ids);

  @Select(
      SELECT_FROM
          + """
      WHERE verified AND is_deleted = FALSE AND after_sales = FALSE
        AND release_basis = 'CONFIRMED' AND release_at IS NOT NULL AND release_at <= #{now}
        AND accrued_commission_cny > released_commission_cny
      ORDER BY release_at, id
      LIMIT #{limit}
      """)
  List<CommissionItemStateDO> listDueForRelease(
      @Param("now") Instant now, @Param("limit") int limit);

  @Select(SELECT_FROM + "WHERE id = #{id} FOR UPDATE")
  CommissionItemStateDO lockById(@Param("id") long id);

  /**
   * Live rows of the KOL whose accrued commission is not fully released yet (task 163). Unverified
   * rows count too: their commission becomes payable once the source settlement confirms.
   */
  @Select(
      """
      SELECT count(*) FROM crm_commission_item_state
      WHERE kol_id = #{kolId} AND is_deleted = FALSE
        AND accrued_commission_cny > released_commission_cny
      """)
  long countUnreleasedByKol(@Param("kolId") long kolId);

  /**
   * Unverified lines of paid orders (owner decision 2026-10-30): an unpaid order is not a
   * verification issue, so its lines are written as settlement state UNPAID and do not count.
   */
  String UNVERIFIED_PAID = "NOT verified AND settlement_state != 'UNPAID'";

  /**
   * Accrual aggregates per KOL: estimated (accrued), frozen (accrued - released), unverified count.
   */
  @Select(
      "<script>SELECT kol_id,"
          + " COALESCE(SUM(CASE WHEN verified THEN accrued_commission_cny ELSE 0 END), 0) AS estimated_cny,"
          + " COALESCE(SUM(CASE WHEN verified THEN accrued_commission_cny - released_commission_cny ELSE 0 END), 0) AS frozen_cny,"
          + " COUNT(*) FILTER (WHERE "
          + UNVERIFIED_PAID
          + ") AS unverified_count"
          + " FROM crm_commission_item_state WHERE is_deleted = FALSE AND kol_id IN "
          + "<foreach collection='kolIds' item='id' open='(' separator=',' close=')'>#{id}</foreach>"
          + " GROUP BY kol_id</script>")
  List<KolAccrualRow> aggregateByKol(@Param("kolIds") Collection<Long> kolIds);

  /** Company-wide totals of the income summary row (11.02). */
  @Select(
      """
      SELECT COALESCE(SUM(CASE WHEN verified THEN accrued_commission_cny ELSE 0 END), 0) AS estimated_cny,
             COALESCE(SUM(CASE WHEN verified THEN accrued_commission_cny - released_commission_cny ELSE 0 END), 0) AS frozen_cny,
             COUNT(*) FILTER (WHERE """
          + UNVERIFIED_PAID
          + """
      ) AS unverified_count
      FROM crm_commission_item_state WHERE is_deleted = FALSE
      """)
  KolAccrualRow aggregateCompany();

  /** Per-order accrual roll-up for the settlement detail list (13.05). */
  @Select(
      "<script>SELECT order_id,"
          + " COALESCE(SUM(accrued_commission_cny), 0) AS estimated_cny,"
          + " COUNT(*) FILTER (WHERE NOT verified) AS unverified_count"
          + " FROM crm_commission_item_state WHERE is_deleted = FALSE AND order_id IN "
          + "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>"
          + " GROUP BY order_id</script>")
  List<OrderAccrualRow> aggregateByOrders(@Param("ids") Collection<Long> orderIds);

  @Select(
      "SELECT COUNT(*) FROM crm_commission_item_state"
          + " WHERE is_deleted = FALSE AND kol_id = #{kolId} AND "
          + UNVERIFIED_PAID)
  long countUnverifiedByKol(@Param("kolId") long kolId);

  /** All live snapshot rows of the KOL, newest business update first (income detail lines). */
  @Select(
      SELECT_FROM
          + """
      WHERE is_deleted = FALSE AND kol_id = #{kolId}
      ORDER BY update_time DESC, order_item_id DESC
      """)
  List<CommissionItemStateDO> listByKol(@Param("kolId") long kolId);

  /**
   * Rows whose commission has been released into the wallet, in FIFO withdrawal order (release
   * time, then order item id). Verified, live, not blocked by after-sales, release actually due.
   */
  @Select(
      SELECT_FROM
          + """
      WHERE is_deleted = FALSE AND kol_id = #{kolId} AND verified = TRUE
        AND after_sales = FALSE AND release_basis = 'CONFIRMED'
        AND release_at <= #{now} AND released_commission_cny > 0
      ORDER BY release_at, order_item_id
      """)
  List<CommissionItemStateDO> listReleasedForWithdrawal(
      @Param("kolId") long kolId, @Param("now") Instant now);

  /**
   * Row-level allocatable money per KOL (L-033): the same rows the FIFO allocation funds from, each
   * counted only up to its unoccupied leftover, so after-sales released money stays out. The
   * occupation side repeats {@code ItemStateWithdrawalFundingSource#listReleasedRows}'s filter
   * (this creator's applications, funding statuses).
   */
  @Select(
      """
      <script>
      SELECT s.kol_id AS kol_id,
             COALESCE(SUM(GREATEST(s.released_commission_cny - COALESCE(o.occupied_cny, 0), 0)), 0)
               AS amount_cny
      FROM crm_commission_item_state s
      LEFT JOIN (
        SELECT a.order_item_id, SUM(a.occupied_cny) AS occupied_cny
        FROM crm_commission_withdrawal_allocation a
        JOIN crm_commission_withdrawal w ON w.id = a.withdrawal_id
        WHERE w.status IN ('PENDING_REVIEW', 'PENDING_PAYMENT', 'PAID')
          AND w.kol_id IN
        <foreach collection='kolIds' item='id' open='(' separator=',' close=')'>#{id}</foreach>
        GROUP BY a.order_item_id
      ) o ON o.order_item_id = s.order_item_id
      WHERE s.is_deleted = FALSE AND s.kol_id IN
        <foreach collection='kolIds' item='id' open='(' separator=',' close=')'>#{id}</foreach>
        AND s.verified = TRUE AND s.after_sales = FALSE
        AND s.release_basis = 'CONFIRMED'
        AND s.release_at &lt;= #{now} AND s.released_commission_cny &gt; 0
      GROUP BY s.kol_id
      </script>
      """)
  List<KolAllocatableRow> aggregateAllocatableByKol(
      @Param("kolIds") Collection<Long> kolIds, @Param("now") Instant now);

  /** Live snapshot ids of one order, for the up-front application prelock of the pause linkage. */
  @Select(
      // L-054: include logically deleted rows so a revived line that still holds a withdrawal
      // occupation is in the prelock set before the revision writes the wallet.
      "SELECT id FROM crm_commission_item_state WHERE order_id = #{orderId}")
  List<Long> findIdsByOrder(@Param("orderId") long orderId);

  /** Snapshots of one order whose item lines a later full sync dropped, for the pause linkage. */
  @Select(
      "<script>SELECT id FROM crm_commission_item_state"
          + " WHERE order_id = #{orderId} AND is_deleted = FALSE AND order_item_id NOT IN "
          + "<foreach collection='itemIds' item='id' open='(' separator=',' close=')'>#{id}</foreach>"
          + "</script>")
  List<Long> findStaleIdsByOrder(
      @Param("orderId") long orderId, @Param("itemIds") Collection<Long> itemIds);

  /** Logically deletes snapshots whose order item lines disappeared from a later full sync. */
  @Update(
      "<script>UPDATE crm_commission_item_state SET is_deleted = TRUE, update_time = #{now}"
          + " WHERE order_id = #{orderId} AND is_deleted = FALSE AND order_item_id NOT IN "
          + "<foreach collection='itemIds' item='id' open='(' separator=',' close=')'>#{id}</foreach>"
          + "</script>")
  int deleteStaleByOrder(
      @Param("orderId") long orderId,
      @Param("itemIds") Collection<Long> itemIds,
      @Param("now") Instant now);

  /**
   * Moves the released amount into the row after a wallet credit. The accrual guard keeps a
   * concurrent revision from being overwritten; the release service re-locks and re-checks rows.
   */
  @Update(
      """
      UPDATE crm_commission_item_state
      SET released_commission_cny = #{released}, update_time = #{now}
      WHERE id = #{id} AND released_commission_cny = #{previous}
      """)
  int updateReleased(
      @Param("id") long id,
      @Param("previous") BigDecimal previous,
      @Param("released") BigDecimal released,
      @Param("now") Instant now);

  /** Aggregate row of one KOL: null kol_id rows are excluded by the WHERE in the callers. */
  record KolAccrualRow(
      Long kolId, BigDecimal estimatedCny, BigDecimal frozenCny, Long unverifiedCount) {}

  /** Accrual roll-up of one order. */
  record OrderAccrualRow(Long orderId, BigDecimal estimatedCny, Long unverifiedCount) {}

  /** Allocatable (unoccupied released, not after-sales blocked) money of one KOL. */
  record KolAllocatableRow(Long kolId, BigDecimal amountCny) {}
}
