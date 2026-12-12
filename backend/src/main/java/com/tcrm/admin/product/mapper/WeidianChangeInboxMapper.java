package com.tcrm.admin.product.mapper;

import com.tcrm.admin.product.model.WeidianChangeInboxRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * Reads the trigger fields of one Weidian push inbox row (ADR-041 §5, task 171). The table is owned
 * by {@code integration}; the product module only reads the columns needed to locate the source
 * product, so the port is called with {@code (inboxId, tenantId)} and no raw message.
 */
@Mapper
public interface WeidianChangeInboxMapper {
  /**
   * The row visible in the current company scope, or null. The tenant line filter makes another
   * company's row unreadable even when its id is known.
   */
  @Select(
      """
      SELECT id, tenant_id, weidian_shop_id, item_id, change_type
      FROM crm_weidian_push_inbox
      WHERE id = #{id}
      """)
  WeidianChangeInboxRow selectById(@Param("id") long id);
}
