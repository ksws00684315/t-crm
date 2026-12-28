package com.tcrm.admin.product.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.tcrm.admin.product.api.ProductInventoryApi;
import com.tcrm.admin.product.mapper.KolItemMapper;
import com.tcrm.admin.product.mapper.ProductMapper;
import com.tcrm.admin.product.mapper.ProductSkuMapper;
import com.tcrm.admin.product.mapper.ProductSyncStateMapper;
import com.tcrm.admin.product.mapper.ShopMapper;
import com.tcrm.admin.product.model.ProductChildRow;
import com.tcrm.admin.product.model.ProductCopyTotal;
import com.tcrm.admin.product.model.ProductDO;
import com.tcrm.admin.product.model.ProductSyncStateDO;
import com.tcrm.admin.product.model.ShopDO;
import com.tcrm.admin.security.api.AccountDTO;
import com.tcrm.admin.security.api.CurrentUserContext;
import com.tcrm.admin.security.api.DataScope;
import com.tcrm.admin.security.api.Role;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.context.ApplicationEventPublisher;

/** List page summary aggregation (task 184): model count, stock and price range. */
class ProductServiceTest {
  private final ProductMapper products = mock(ProductMapper.class);
  private final ShopMapper shops = mock(ShopMapper.class);
  private final KolItemMapper kolItems = mock(KolItemMapper.class);
  private final ProductSkuMapper skus = mock(ProductSkuMapper.class);
  private final ProductSyncStateMapper syncStates = mock(ProductSyncStateMapper.class);
  private final ProductCodeGenerator codes = mock(ProductCodeGenerator.class);
  private final CurrentUserContext current = mock(CurrentUserContext.class);
  private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
  private final ProductInventoryApi inventory = mock(ProductInventoryApi.class);

  private ProductService service;

  @BeforeAll
  static void initMybatisPlus() {
    var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
    TableInfoHelper.initTableInfo(assistant, ProductDO.class);
    TableInfoHelper.initTableInfo(assistant, ShopDO.class);
    TableInfoHelper.initTableInfo(assistant, ProductSyncStateDO.class);
  }

  @BeforeEach
  void setUp() {
    service =
        new ProductService(
            products, shops, kolItems, skus, syncStates, codes, current, events, inventory);
    when(current.user())
        .thenReturn(
            new AccountDTO(
                1L,
                "operator",
                null,
                "运营",
                null,
                Role.STAFF,
                DataScope.ALL,
                1,
                null,
                Instant.parse("2026-01-01T00:00:00Z"),
                1,
                1L,
                "默认公司",
                true,
                Set.of("product:view"),
                null));
    ShopDO shop = new ShopDO();
    shop.setId(2L);
    shop.setShopName("来源店");
    shop.setWeidianShopId("100");
    when(shops.selectList(any())).thenReturn(List.of(shop));
    when(products.paidSales(any(), any())).thenReturn(List.of());
    when(syncStates.selectList(any())).thenReturn(List.of());
    when(kolItems.countCurrentByProductIds(any())).thenReturn(List.of());
  }

  private static ProductFilterDTO filter() {
    return new ProductFilterDTO(
        null, null, null, null, null, 1, 20, null, null, null, null, null, null, null, null, null);
  }

  private static ProductDO product() {
    ProductDO product = new ProductDO();
    product.setId(7L);
    product.setProductCode("P000007");
    product.setShopId(2L);
    product.setWeidianItemId("2001");
    product.setName("鞋");
    product.setPrice(new BigDecimal("0.01"));
    product.setPriceCurrency("CNY");
    product.setStatus(1);
    product.setStock(5);
    product.setCreateTime(Instant.parse("2026-01-01T00:00:00Z"));
    return product;
  }

  private void stubPage(int totalModels, Long totalStock, BigDecimal min, BigDecimal max) {
    Page<ProductDO> page = new Page<>(1, 20);
    page.setRecords(List.of(product()));
    page.setTotal(1);
    when(products.selectPage(ArgumentMatchers.<Page<ProductDO>>any(), any())).thenReturn(page);
    when(skus.summarize(List.of(7L)))
        .thenReturn(List.of(new ProductSkuMapper.Summary(7L, totalModels, totalStock, min, max)));
  }

  @Test
  void adjustmentTimesUseChangeHistoryAndLeaveMissingHistoryBlank() {
    stubPage(1, 5L, BigDecimal.ONE, BigDecimal.ONE);
    var rows = service.page(filter()).items();
    assertThat(service.adjustmentTimes(rows)).isEmpty();
    var time = Instant.parse("2026-12-25T01:02:03Z");
    when(products.adjustments(List.of(7L)))
        .thenReturn(List.of(new ProductMapper.Adjustment(7L, time)));
    assertThat(service.adjustmentTimes(rows)).containsEntry(7L, time);
  }

  @Test
  void childListIncludesPendingBindingsWithoutChangingSyncTotals() {
    stubPage(1, 5L, BigDecimal.ONE, BigDecimal.ONE);
    when(products.registryEnabled()).thenReturn(true);
    when(products.selectById(7L)).thenReturn(product());
    var count = new ProductCopyTotal();
    count.setProductId(7L);
    count.setTotal(1);
    when(kolItems.childCounts(List.of(7L), true, null)).thenReturn(List.of(count));
    var child = new ProductChildRow("777", "creator", "K01", "branch", "S02");
    when(kolItems.children(7L, true, null)).thenReturn(List.of(child));
    var rows = service.page(filter()).items();
    assertThat(service.childCounts(rows)).containsEntry(7L, 1);
    assertThat(service.children(7L)).containsExactly(child);
    assertThat(rows.getFirst().copyTotal()).isZero();
  }

  @Test
  @SuppressWarnings({"unchecked", "rawtypes"})
  void shouldOrderByLatestAdjustmentWithNullsLast_whenAdjustedOrderIsGiven() {
    Page<ProductDO> empty = new Page<>(1, 20);
    empty.setRecords(List.of());
    when(products.selectPage(ArgumentMatchers.<Page<ProductDO>>any(), any())).thenReturn(empty);
    org.mockito.ArgumentCaptor<Wrapper<ProductDO>> captor =
        org.mockito.ArgumentCaptor.forClass(Wrapper.class);

    service.page(filterWithAdjustedOrder("asc"));
    service.page(filterWithAdjustedOrder("desc"));
    service.page(filterWithAdjustedOrder(null));
    service.page(filterWithAdjustedOrder(""));

    org.mockito.Mockito.verify(products, org.mockito.Mockito.times(4))
        .selectPage(ArgumentMatchers.<Page<ProductDO>>any(), captor.capture());
    var sqls = captor.getAllValues().stream().map(Wrapper::getSqlSegment).toList();
    String asc = sqls.get(0);
    assertThat(asc)
        .contains("ORDER BY (SELECT MAX(l.update_time) FROM crm_product_update_log l")
        .contains("ASC NULLS LAST, id DESC")
        .doesNotContain("create_time DESC");
    String desc = sqls.get(1);
    assertThat(desc).contains("DESC NULLS LAST, id DESC").doesNotContain("create_time DESC");
    for (int i = 2; i < 4; i++) {
      assertThat(sqls.get(i)).doesNotContain("crm_product_update_log").contains("create_time DESC");
    }
  }

  private static ProductFilterDTO filterWithAdjustedOrder(String adjustedOrder) {
    return new ProductFilterDTO(
        null,
        null,
        null,
        null,
        null,
        1,
        20,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        adjustedOrder);
  }

  @Test
  void shouldPassModelPriceRangeFromSummary() {
    stubPage(2, 8L, new BigDecimal("0.01"), new BigDecimal("100.00"));

    ProductDTO row = service.page(filter()).items().getFirst();

    assertThat(row.price()).isEqualByComparingTo("0.01");
    assertThat(row.modelCount()).isEqualTo(2);
    assertThat(row.totalStock()).isEqualTo(8L);
    assertThat(row.minPrice()).isEqualByComparingTo("0.01");
    assertThat(row.maxPrice()).isEqualByComparingTo("100.00");
  }

  @Test
  void shouldLeavePriceRangeNull_whenProductHasNoModels() {
    stubPage(0, 0L, null, null);

    ProductDTO row = service.page(filter()).items().getFirst();

    assertThat(row.minPrice()).isNull();
    assertThat(row.maxPrice()).isNull();
    assertThat(row.modelCount()).isZero();
    assertThat(row.totalStock()).isZero();
  }
}
