package com.tcrm.admin.product.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.tcrm.admin.product.model.ProductSyncTaskDO;
import com.tcrm.admin.product.model.SyncHistoryRow;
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
      INSERT INTO crm_product_update_log (tenant_id, product_id, revision, origin, changed_fields, update_time, change_values)
      VALUES (#{tenantId}, #{productId}, #{revision}, #{origin}, #{fields}, #{time}, CAST(#{values} AS JSONB))
      """)
  void recordUpdate(
      @Param("tenantId") Long tenantId,
      @Param("productId") Long productId,
      @Param("revision") long revision,
      @Param("origin") String origin,
      @Param("fields") String fields,
      @Param("time") Instant time,
      @Param("values") String values);

  @Select(
      """
      SELECT CAST(change_values AS TEXT) FROM crm_product_update_log
      WHERE product_id = #{productId} AND revision = #{revision}
      """)
  String changeValues(@Param("productId") Long productId, @Param("revision") Long revision);

  @Select(
      """
      SELECT revision, origin, changed_fields, update_time
      FROM crm_product_update_log WHERE product_id = #{productId}
      ORDER BY revision DESC
      """)
  IPage<ProductUpdate> updates(IPage<ProductUpdate> page, @Param("productId") Long productId);

  /**
   * Changed-field lists of the revisions in {@code (afterRevision, throughRevision]}. Used by the
   * worker to recognise a status-only task (only {@code onSale}/{@code offSale} changed) without a
   * new trigger value or migration (issue #370).
   */
  @Select(
      """
      SELECT changed_fields FROM crm_product_update_log
      WHERE product_id = #{productId}
        AND revision > #{afterRevision}
        AND revision <= #{throughRevision}
      ORDER BY revision
      """)
  List<String> changedFieldsBetween(
      @Param("productId") Long productId,
      @Param("afterRevision") long afterRevision,
      @Param("throughRevision") long throughRevision);

  record ProductUpdate(Long revision, String origin, String changedFields, Instant updateTime) {}

  // Keep updates without tasks and manual tasks whose revision predates update logging.
  @Select(
      """
      <script>
      SELECT p.id AS product_id, p.weidian_item_id AS item_id, p.name AS title, h.revision,
             h.update_time, h.source, h.changed_fields, t.id AS task_id, t.create_time AS task_time,
             t.trigger_type, t.status,
             count(i.id) AS total_count,
             count(CASE WHEN i.status = 'success' THEN 1 END) AS success_count,
             count(CASE WHEN i.status = 'failed' THEN 1 END) AS fail_count,
             count(CASE WHEN i.status = 'skipped' THEN 1 END) AS skip_count,
             coalesce((SELECT coalesce(nullif(src.error_message, ''), src.remark)
               FROM crm_product_sync_task_item src WHERE src.task_id = t.id AND src.tenant_id = p.tenant_id
               AND src.target_type = 'SOURCE' AND src.status = 'failed' LIMIT 1),
               nullif(t.error_message, ''), min(CASE WHEN i.status = 'failed'
                        THEN coalesce(nullif(i.error_message, ''), i.remark) END)) AS failure
      FROM (
        SELECT u.tenant_id, u.product_id, u.revision, u.update_time, u.changed_fields,
               CASE WHEN u.origin = 'SYSTEM_EDIT' THEN 'CRM' ELSE 'WEIDIAN' END AS source
        FROM crm_product_update_log u
        UNION ALL
        SELECT DISTINCT x.tenant_id, x.product_id, x.based_on_revision, CAST(NULL AS TIMESTAMPTZ), NULL, NULL
        FROM crm_product_sync_task x
        WHERE NOT EXISTS (SELECT 1 FROM crm_product_update_log l
          WHERE l.tenant_id = x.tenant_id AND l.product_id = x.product_id AND l.revision = x.based_on_revision)
      ) h
      JOIN crm_product p ON p.id = h.product_id AND p.tenant_id = h.tenant_id
      LEFT JOIN crm_product_sync_task t ON t.product_id = h.product_id AND t.tenant_id = h.tenant_id
        AND t.based_on_revision = h.revision
      LEFT JOIN crm_product_sync_task_item i ON i.task_id = t.id AND i.tenant_id = t.tenant_id
        AND i.target_type = 'COPY'
      WHERE p.is_deleted = false
      <if test="parent != null"> AND p.weidian_item_id = #{parent} </if>
      <if test="child != null"> AND EXISTS (SELECT 1 FROM crm_product_sync_task_item c
          WHERE c.task_id = t.id AND c.tenant_id = t.tenant_id AND c.target_type = 'COPY'
          AND c.weidian_item_id = #{child}) </if>
      <if test="source != null"> AND h.source = #{source} </if>
      <if test="field != null"> AND concat(',', h.changed_fields, ',') LIKE concat('%,', #{field}, ',%') </if>
      GROUP BY p.tenant_id, p.id, p.weidian_item_id, p.name, h.revision, h.update_time, h.source, h.changed_fields,
               t.id, t.create_time, t.trigger_type, t.status, t.error_message
      ORDER BY coalesce(h.update_time,t.create_time) DESC, p.id DESC, h.revision DESC, t.create_time DESC, t.id DESC
      </script>
      """)
  IPage<SyncHistoryRow> history(
      IPage<SyncHistoryRow> page,
      @Param("parent") String parent,
      @Param("child") String child,
      @Param("source") String source,
      @Param("field") String field);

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
