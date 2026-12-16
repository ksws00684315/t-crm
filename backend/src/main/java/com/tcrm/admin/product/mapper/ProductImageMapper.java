package com.tcrm.admin.product.mapper;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ProductImageMapper {
  @Insert(
      """
      INSERT INTO crm_product_image (id, tenant_id, content_type, content)
      VALUES (CAST(#{id} AS uuid), #{tenantId}, #{contentType}, #{content})
      """)
  void insertImage(
      @Param("id") String id,
      @Param("tenantId") Long tenantId,
      @Param("contentType") String contentType,
      @Param("content") byte[] content);

  /** Product images are published by their unguessable URL for Weidian to retrieve. */
  @InterceptorIgnore(tenantLine = "true")
  @Select(
      """
      SELECT content_type, content FROM crm_product_image WHERE id = CAST(#{id} AS uuid)
      """)
  Image findPublished(@Param("id") String id);

  record Image(String contentType, byte[] content) {}
}
