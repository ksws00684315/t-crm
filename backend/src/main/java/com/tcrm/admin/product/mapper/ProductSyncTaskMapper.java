package com.tcrm.admin.product.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.tcrm.admin.product.model.ProductSyncTaskDO;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ProductSyncTaskMapper extends BaseMapper<ProductSyncTaskDO> {
  @Insert(
      """
      INSERT INTO crm_product_update_log (tenant_id, product_id, revision, origin, changed_fields, update_time)
      VALUES (#{tenantId}, #{productId}, #{revision}, #{origin}, #{fields}, #{time})
      """)
  void recordUpdate(
      @Param("tenantId") Long tenantId,
      @Param("productId") Long productId,
      @Param("revision") long revision,
      @Param("origin") String origin,
      @Param("fields") String fields,
      @Param("time") Instant time);

  @Select(
      """
      SELECT revision, origin, changed_fields, update_time
      FROM crm_product_update_log WHERE product_id = #{productId}
      ORDER BY revision DESC
      """)
  IPage<ProductUpdate> updates(IPage<ProductUpdate> page, @Param("productId") Long productId);

  record ProductUpdate(Long revision, String origin, String changedFields, Instant updateTime) {}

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

  /** Finished tasks older than the retention cutoff, oldest first, for the cleanup job. */
  @Select(
      """
      SELECT id FROM crm_product_sync_task
      WHERE finished_at IS NOT NULL AND finished_at < #{cutoff}
      ORDER BY id
      LIMIT #{limit}
      """)
  List<Long> listExpiredIds(@Param("cutoff") Instant cutoff, @Param("limit") int limit);

  /** Deletes the given tasks; their details are removed first by the caller. */
  @Delete(
      """
      <script>
      DELETE FROM crm_product_sync_task WHERE id IN
      <foreach collection="taskIds" item="id" open="(" separator="," close=")">#{id}</foreach>
      </script>
      """)
  int deleteTasksByIds(@Param("taskIds") List<Long> taskIds);
}
