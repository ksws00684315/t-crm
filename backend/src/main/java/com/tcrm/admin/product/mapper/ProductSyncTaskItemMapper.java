package com.tcrm.admin.product.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tcrm.admin.product.model.ProductSyncItemLatest;
import com.tcrm.admin.product.model.ProductSyncTaskItemDO;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ProductSyncTaskItemMapper extends BaseMapper<ProductSyncTaskItemDO> {
  /** Explicit columns instead of {@code SELECT *} (task 145, audit C-02). */
  String SELECT_FROM =
      "SELECT id, tenant_id, task_id, product_id, target_type, kol_item_id, kol_id, shop_id,"
          + " weidian_item_id, status, attempts, next_attempt_at, pushed_revision,"
          + " remote_snapshot, error_message, remark, started_at, finished_at, create_time,"
          + " update_time FROM crm_product_sync_task_item ";

  /** The source detail first, then the copies in id order. */
  @Select(
      SELECT_FROM
          + """
      WHERE task_id = #{taskId}
      ORDER BY CASE target_type WHEN 'SOURCE' THEN 0 ELSE 1 END, id
      """)
  List<ProductSyncTaskItemDO> listByTask(@Param("taskId") Long taskId);

  /**
   * Latest detail of each copy (design §6.2): the creator-item list filtered by source item shows
   * the status, terminal time and failure reason of the copy's most recent sync attempt.
   */
  @Select(
      """
      <script>
      SELECT DISTINCT ON (kol_item_id)
             kol_item_id, status, finished_at, error_message
      FROM crm_product_sync_task_item
      WHERE kol_item_id IN
      <foreach collection="kolItemIds" item="id" open="(" separator="," close=")">#{id}</foreach>
      ORDER BY kol_item_id, id DESC
      </script>
      """)
  List<ProductSyncItemLatest> latestByKolItemIds(@Param("kolItemIds") Collection<Long> kolItemIds);

  @Select(
      """
      <script>
      SELECT task_id, count(*) AS total,
             count(*) FILTER (WHERE status = 'success') AS success,
             count(*) FILTER (WHERE status = 'failed') AS failed,
             count(*) FILTER (WHERE status = 'skipped') AS skipped
      FROM crm_product_sync_task_item
      WHERE target_type = 'COPY' AND task_id IN
      <foreach collection="taskIds" item="id" open="(" separator="," close=")">#{id}</foreach>
      GROUP BY task_id
      </script>
      """)
  List<CopyCounts> countCopies(@Param("taskIds") List<Long> taskIds);

  record CopyCounts(Long taskId, int total, int success, int failed, int skipped) {}

  /** Deletes the details of these tasks before the tasks themselves are removed. */
  @Delete(
      """
      <script>
      DELETE FROM crm_product_sync_task_item WHERE task_id IN
      <foreach collection="taskIds" item="id" open="(" separator="," close=")">#{id}</foreach>
      </script>
      """)
  int deleteByTaskIds(@Param("taskIds") List<Long> taskIds);
}
