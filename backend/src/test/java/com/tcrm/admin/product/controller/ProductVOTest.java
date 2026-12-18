package com.tcrm.admin.product.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.tcrm.admin.product.service.ProductDTO;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class ProductVOTest {
  private static ProductDTO dto(BigDecimal minPrice, BigDecimal maxPrice) {
    return new ProductDTO(
        1L,
        "P000001",
        2L,
        "店",
        "100",
        "2001",
        "鞋",
        "类",
        "https://a.com/x.png",
        List.of("https://a.com/x.png"),
        new BigDecimal("12.50"),
        "CNY",
        new BigDecimal("0.1550"),
        1,
        5,
        3L,
        true,
        "SYNCED",
        2,
        0,
        null,
        Instant.parse("2026-01-01T00:00:00Z"),
        null,
        List.of(),
        Instant.parse("2026-01-01T00:00:00Z"),
        Instant.parse("2026-01-01T00:00:00Z"),
        0L,
        2,
        5L,
        minPrice,
        maxPrice);
  }

  @Test
  void shouldFormatModelPriceRangeWithTwoDecimals() {
    ProductVO vo = ProductVO.from(dto(new BigDecimal("12.5"), new BigDecimal("100")));

    assertThat(vo.minPrice()).isEqualTo("12.50");
    assertThat(vo.maxPrice()).isEqualTo("100.00");
  }

  @Test
  void shouldLeavePriceRangeNull_whenProductHasNoModels() {
    ProductVO vo = ProductVO.from(dto(null, null));

    assertThat(vo.minPrice()).isNull();
    assertThat(vo.maxPrice()).isNull();
  }
}
