package com.tcrm.admin.product.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tcrm.admin.product.model.ProductSkuDO;
import java.math.BigDecimal;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ProductSkuMapper extends BaseMapper<ProductSkuDO> {
  record Summary(
      Long productId,
      Integer modelCount,
      Long totalStock,
      BigDecimal minPrice,
      BigDecimal maxPrice) {}

  @Select(
      "<script>"
          + "SELECT product_id, COUNT(*)::int AS model_count, SUM(stock) AS total_stock,"
          + " MIN(price) AS min_price, MAX(price) AS max_price"
          + " FROM crm_product_sku WHERE is_deleted = FALSE AND product_id IN"
          + " <foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>"
          + " GROUP BY product_id</script>")
  List<Summary> summarize(@Param("ids") List<Long> ids);
}
