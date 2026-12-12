package com.tcrm.admin.integration.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tcrm.admin.integration.model.WeidianPushInboxDO;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface WeidianPushInboxMapper extends BaseMapper<WeidianPushInboxDO> {
  /** Explicit columns instead of {@code SELECT *} (task 145, audit C-02). */
  String SELECT_FROM =
      "SELECT id, tenant_id, seq, source, msg_type, weidian_shop_id, item_id, change_type, payload,"
          + " status, attempts, next_attempt_at, result_reason, task_id, error_message, received_at,"
          + " processed_at, create_time, update_time FROM crm_weidian_push_inbox ";

  /**
   * Rows the worker may try now: due received/deferred rows, failed rows waiting for their backoff,
   * and processing rows whose claim lease expired after a crash. Runs in system scope.
   */
  @Select(
      SELECT_FROM
          + """
      WHERE next_attempt_at <= #{now}
        AND status IN ('received', 'deferred', 'processing', 'failed')
        AND (status <> 'processing' OR update_time < #{leaseExpired})
      ORDER BY next_attempt_at, id
      LIMIT #{limit}
      """)
  List<WeidianPushInboxDO> listDue(
      @Param("now") Instant now,
      @Param("leaseExpired") Instant leaseExpired,
      @Param("limit") int limit);

  /**
   * Newest row of the same shop item that is still pending. When one exists, the row being claimed
   * is superseded and only the newest message of that item is processed (ADR-041 §5 step 1).
   */
  @Select(
      """
      SELECT id FROM crm_weidian_push_inbox
      WHERE tenant_id = #{tenantId}
        AND weidian_shop_id = #{weidianShopId}
        AND item_id = #{itemId}
        AND id > #{id}
        AND status IN ('received', 'deferred', 'processing', 'failed')
      ORDER BY id DESC
      LIMIT 1
      """)
  Long findNewerPending(
      @Param("tenantId") Long tenantId,
      @Param("weidianShopId") String weidianShopId,
      @Param("itemId") String itemId,
      @Param("id") Long id);

  /** Deletes one batch of inbox rows received before the cutoff; the retention job loops on it. */
  @Delete(
      """
      DELETE FROM crm_weidian_push_inbox
      WHERE id IN (
        SELECT id FROM crm_weidian_push_inbox
        WHERE received_at < #{cutoff}
        ORDER BY id
        LIMIT #{limit}
      )
      """)
  int deleteReceivedBefore(@Param("cutoff") Instant cutoff, @Param("limit") int limit);
}
