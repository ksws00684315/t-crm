package com.tcrm.admin.order.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tcrm.admin.order.model.OrderDO;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface OrderMapper extends BaseMapper<OrderDO> {
  @Select(
      """
      SELECT COALESCE(SUM(amount_cny), 0)
        FROM crm_order_receivable_event
       WHERE order_id = #{orderId}
      """)
  BigDecimal recordedPreIncome(@Param("orderId") long orderId);

  /** Highest split sequence ever used under a parent, including logically deleted children. */
  @Select(
      """
      SELECT COALESCE(MAX(split_seq), 0)
        FROM crm_order
       WHERE parent_order_id = #{parentOrderId}
      """)
  int maxSplitSeq(@Param("parentOrderId") long parentOrderId);

  @Insert(
      """
      INSERT INTO crm_order_receivable_event
        (tenant_id, order_id, event_type, amount_cny, business_at)
      SELECT tenant_id, id, #{eventType}, #{amount}, #{businessAt}
        FROM crm_order
       WHERE id = #{orderId} AND is_deleted = FALSE
      """)
  int appendReceivableEvent(
      @Param("orderId") long orderId,
      @Param("eventType") String eventType,
      @Param("amount") BigDecimal amount,
      @Param("businessAt") Instant businessAt);

  @Select(
      """
      SELECT id, event_type, amount_cny, business_at
        FROM crm_order_receivable_event
       WHERE order_id = #{orderId}
       ORDER BY id
      """)
  List<ReceivableEventRow> listReceivableEvents(@Param("orderId") long orderId);

  record ReceivableEventRow(long id, String eventType, BigDecimal amountCny, Instant businessAt) {}

  /**
   * Cumulative sales of one creator (workbench total, task 112): Σ order pay amount — freight
   * included, refunds not deducted — over the creator's attributed, paid orders. One SQL aggregate;
   * the tenant predicate comes from the tenant interceptor.
   */
  @Select(
      """
      SELECT COALESCE(SUM(pay_amount), 0)
        FROM crm_order
       WHERE kol_id = #{kolId}
         AND attribution_status = 'ATTRIBUTED'
         AND pay_time IS NOT NULL
         AND is_deleted = FALSE
      """)
  BigDecimal sumAttributedPayAmount(@Param("kolId") long kolId);

  /**
   * Latest ATTRIBUTED pay_time per KOL (task 25a idle cleanup). Empty {@code kolIds} returns an
   * empty list without querying.
   */
  @Select(
      """
      <script>
      SELECT kol_id AS kolId, MAX(pay_time) AS payTime
        FROM crm_order
       WHERE attribution_status = 'ATTRIBUTED'
         AND pay_time IS NOT NULL
         AND is_deleted = FALSE
         AND kol_id IN
         <foreach collection='kolIds' item='id' open='(' separator=',' close=')'>
           #{id}
         </foreach>
       GROUP BY kol_id
      </script>
      """)
  List<KolLastPayRow> lastAttributedPayTimes(@Param("kolIds") Collection<Long> kolIds);

  /**
   * Orders of one shop whose last settlement commission recompute failed (task 91, L-023). The
   * tenant predicate comes from the interceptor.
   */
  @Select(
      """
      SELECT id FROM crm_order
       WHERE shop_id = #{shopId}
         AND settlement_recompute_failures > 0
         AND is_deleted = FALSE
       ORDER BY id
      """)
  List<Long> listSettlementRecomputePending(@Param("shopId") long shopId);

  /** Adds one failure to the order's recompute mark (task 91, L-023). */
  @Update(
      """
      UPDATE crm_order
         SET settlement_recompute_failures = settlement_recompute_failures + 1
       WHERE id = #{orderId}
      """)
  int markSettlementRecomputeFailed(@Param("orderId") long orderId);

  /** Failure count of the order's recompute mark; 0 when unmarked (task 91, L-023). */
  @Select("SELECT settlement_recompute_failures FROM crm_order WHERE id = #{orderId}")
  Integer settlementRecomputeFailures(@Param("orderId") long orderId);

  /** Clears the recompute mark after a successful recompute (task 91, L-023). */
  @Update(
      """
      UPDATE crm_order
         SET settlement_recompute_failures = 0
       WHERE id = #{orderId} AND settlement_recompute_failures > 0
      """)
  int clearSettlementRecomputeFailed(@Param("orderId") long orderId);

  /** Mapper row for {@link #lastAttributedPayTimes}. */
  class KolLastPayRow {
    private Long kolId;
    private Instant payTime;

    public Long getKolId() {
      return kolId;
    }

    public void setKolId(Long kolId) {
      this.kolId = kolId;
    }

    public Instant getPayTime() {
      return payTime;
    }

    public void setPayTime(Instant payTime) {
      this.payTime = payTime;
    }
  }

  /**
   * Per-shop missing-field counts for the monitoring view (task 40 §3.5). CASE sums instead of
   * FILTER clauses: the tenant interceptor re-parses every statement with JSqlParser. The tenant
   * predicate comes from the interceptor.
   */
  @Select(
      """
      SELECT shop_id AS shopId,
             SUM(CASE WHEN pay_time IS NULL THEN 1 ELSE 0 END) AS missingPayTime,
             SUM(CASE WHEN order_time IS NULL THEN 1 ELSE 0 END) AS missingOrderTime,
             SUM(CASE WHEN pay_amount IS NULL THEN 1 ELSE 0 END) AS missingPayAmount,
             SUM(CASE WHEN total_amount IS NULL THEN 1 ELSE 0 END) AS missingTotalAmount
        FROM crm_order
       WHERE is_deleted = FALSE
       GROUP BY shop_id
      """)
  List<ShopQualityRow> missingOrderFields();

  /** Data provenance per shop: the source of the newest order (task 40 §3.5). */
  @Select(
      """
      SELECT shop_id AS shopId, source AS latestSource
        FROM crm_order
       WHERE is_deleted = FALSE
         AND id IN (
           SELECT MAX(id) FROM crm_order WHERE is_deleted = FALSE GROUP BY shop_id
         )
      """)
  List<ShopSourceRow> latestOrderSourcePerShop();

  /** Mapper row for {@link #missingOrderFields()}. */
  class ShopQualityRow {
    private Long shopId;
    private Long missingPayTime;
    private Long missingOrderTime;
    private Long missingPayAmount;
    private Long missingTotalAmount;

    public Long getShopId() {
      return shopId;
    }

    public void setShopId(Long shopId) {
      this.shopId = shopId;
    }

    public Long getMissingPayTime() {
      return missingPayTime;
    }

    public void setMissingPayTime(Long value) {
      missingPayTime = value;
    }

    public Long getMissingOrderTime() {
      return missingOrderTime;
    }

    public void setMissingOrderTime(Long value) {
      missingOrderTime = value;
    }

    public Long getMissingPayAmount() {
      return missingPayAmount;
    }

    public void setMissingPayAmount(Long value) {
      missingPayAmount = value;
    }

    public Long getMissingTotalAmount() {
      return missingTotalAmount;
    }

    public void setMissingTotalAmount(Long value) {
      missingTotalAmount = value;
    }
  }

  /** Mapper row for {@link #latestOrderSourcePerShop()}. */
  class ShopSourceRow {
    private Long shopId;
    private Integer latestSource;

    public Long getShopId() {
      return shopId;
    }

    public void setShopId(Long shopId) {
      this.shopId = shopId;
    }

    public Integer getLatestSource() {
      return latestSource;
    }

    public void setLatestSource(Integer value) {
      latestSource = value;
    }
  }
}
