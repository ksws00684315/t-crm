package com.tcrm.admin.product.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tcrm.admin.product.model.ProductSyncTaskDO;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ProductSyncTaskMapper extends BaseMapper<ProductSyncTaskDO> {
  /**
   * Unfinished tasks with at least one due detail, for the worker's two-second poll. Runs in system
   * scope, so both tables are read without a company filter.
   */
  @Select(
      """
      SELECT DISTINCT t.id
      FROM crm_product_sync_task t
      JOIN crm_product_sync_task_item i
        ON i.task_id = t.id AND i.tenant_id = t.tenant_id
      WHERE t.status IN ('pending', 'processing')
        AND i.status IN ('pending', 'processing')
        AND i.next_attempt_at <= #{now}
      ORDER BY t.id
      LIMIT #{limit}
      """)
  List<Long> listDueIds(@Param("now") Instant now, @Param("limit") int limit);

  /** Unfinished tasks resumed after a restart, oldest first. */
  @Select(
      """
      SELECT id FROM crm_product_sync_task
      WHERE status IN ('pending', 'processing')
      ORDER BY id
      LIMIT #{limit}
      """)
  List<Long> listUnfinishedIds(@Param("limit") int limit);
}
