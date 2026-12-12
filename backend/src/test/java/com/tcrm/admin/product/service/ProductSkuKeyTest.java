package com.tcrm.admin.product.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.tcrm.admin.product.api.WeidianItemSyncApi.ItemAttribute;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Attribute-key rule of design §5.2, used to match SKU rows across refreshes. */
class ProductSkuKeyTest {
  @Test
  void shouldReturnSameKey_whenAttributeOrderDiffers() {
    String first = ProductSkuKey.of(List.of(attr("颜色", "红色"), attr("尺寸", "S")));
    String second = ProductSkuKey.of(List.of(attr("尺寸", "S"), attr("颜色", "红色")));

    assertThat(first).isEqualTo(second).isEqualTo("尺寸:S;颜色:红色");
  }

  @Test
  void shouldIgnoreAttributesWithoutNameOrValue() {
    String key =
        ProductSkuKey.of(
            List.of(attr("颜色", "红色"), attr(" ", "S"), attr(null, "M"), attr("尺寸", null)));

    assertThat(key).isEqualTo("颜色:红色");
  }

  @Test
  void shouldReturnEmptyKey_whenNoAttributeIsUsable() {
    assertThat(ProductSkuKey.of(List.of())).isEmpty();
    assertThat(ProductSkuKey.of(null)).isEmpty();
  }

  @Test
  void shouldKeepWeidianOrderInAttrValues() {
    List<ItemAttribute> attributes = List.of(attr("颜色", "红色"), attr("尺寸", "S"));

    assertThat(ProductSkuKey.attrValuesJson(attributes))
        .isEqualTo(
            "[{\"attrTitle\":\"颜色\",\"attrValue\":\"红色\"},"
                + "{\"attrTitle\":\"尺寸\",\"attrValue\":\"S\"}]");
  }

  private static ItemAttribute attr(String name, String value) {
    return new ItemAttribute(name, value);
  }
}
