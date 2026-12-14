package com.tcrm.admin.product.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tcrm.admin.product.model.ProductSyncStateDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ProductSyncStateMapper extends BaseMapper<ProductSyncStateDO> {
  /**
   * Locks the product's sync state until the surrounding transaction ends. Task creation and the
   * worker's revision bookkeeping run under this lock, so the partial unique index on unfinished
   * tasks is never raced and revision updates serialise per product (ADR-041 §3).
   *
   * @return the state row, or null when the product has never been refreshed
   */
  @Select(
      """
      SELECT id, tenant_id, product_id, revision, source_synced_revision, copy_synced_revision,
             remote_snapshot, detail_snapshot, sync_status, copy_total, copy_failed, last_task_id, last_synced_at,
             last_error, create_by, create_time, update_by, update_time, is_deleted
      FROM crm_product_sync_state
      WHERE product_id = #{productId} AND NOT is_deleted
      FOR UPDATE
      """)
  ProductSyncStateDO lockByProduct(@Param("productId") Long productId);
}
