package com.tcrm.admin.product.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.tcrm.admin.product.mapper.KolCleanupItemMapper;
import com.tcrm.admin.product.mapper.ShopMapper;
import com.tcrm.admin.product.model.KolCleanupItemDO;
import com.tcrm.admin.product.model.ShopDO;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class KolCleanupItemServiceTest {
  private final KolCleanupItemMapper items = mock(KolCleanupItemMapper.class);
  private final KolItemLookupService links = mock(KolItemLookupService.class);
  private final ShopMapper shops = mock(ShopMapper.class);
  private final KolCleanupWorker worker = mock(KolCleanupWorker.class);
  private KolCleanupItemService service;

  @BeforeAll
  static void initMybatisPlus() {
    var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
    TableInfoHelper.initTableInfo(assistant, KolCleanupItemDO.class);
    TableInfoHelper.initTableInfo(assistant, ShopDO.class);
  }

  @BeforeEach
  void setUp() {
    service = new KolCleanupItemService(items, links, shops, worker);
  }

  @Test
  void shouldIncludeShopName_whenPaging() {
    KolCleanupItemDO row = new KolCleanupItemDO();
    row.setId(1L);
    row.setKolId(9L);
    row.setKolCode("KOL-1");
    row.setShopId(2L);
    row.setWeidianItemId("w1");
    row.setStatus("PENDING");
    row.setTriggerType("AUTO");
    row.setCleanupTime(Instant.now());
    Page<KolCleanupItemDO> page = new Page<>(1, 20);
    page.setRecords(List.of(row));
    page.setTotal(1);
    when(items.selectPage(any(), any())).thenReturn(page);
    ShopDO shop = new ShopDO();
    shop.setId(2L);
    shop.setShopName("专属店");
    when(shops.selectList(any())).thenReturn(List.of(shop));

    var result = service.page(null, null, null, 1, 20);
    assertThat(result.items()).hasSize(1);
    assertThat(result.items().getFirst().shopName()).isEqualTo("专属店");
    assertThat(result.items().getFirst().shopId()).isEqualTo(2L);
  }

  @Test
  void shouldEnqueue_whenRetryClaimsFailedRow() {
    when(items.update(eq(null), any())).thenReturn(1);
    KolCleanupItemDO row = new KolCleanupItemDO();
    row.setId(3L);
    row.setKolId(9L);
    row.setStatus("PENDING");
    when(items.selectById(3L)).thenReturn(row);

    service.retryFailed(3L);

    verify(worker).submit(9L);
  }

  @Test
  void shouldRejectRetry_whenAtomicClaimMisses() {
    when(items.update(eq(null), any())).thenReturn(0);
    KolCleanupItemDO row = new KolCleanupItemDO();
    row.setId(3L);
    row.setStatus("PENDING");
    when(items.selectById(3L)).thenReturn(row);

    assertThatThrownBy(() -> service.retryFailed(3L))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.COMMON_VALIDATION_FAILED);
  }

  @Test
  void shouldEnqueueDeletesForKol() {
    service.enqueueDeletesForKol(9L);
    verify(worker).submit(9L);
  }

  @Test
  void shouldCreatePendingItemsForAllOpenMappings_whenProductsOrShopsDeleted() {
    com.tcrm.admin.product.model.KolItemDO normal = new com.tcrm.admin.product.model.KolItemDO();
    normal.setId(101L);
    normal.setShopId(11L);
    normal.setWeidianItemId("w-normal");
    com.tcrm.admin.product.model.KolItemDO orphanProduct =
        new com.tcrm.admin.product.model.KolItemDO();
    orphanProduct.setId(102L);
    orphanProduct.setShopId(12L);
    orphanProduct.setWeidianItemId("w-deleted-product");
    com.tcrm.admin.product.model.KolItemDO deletedShop =
        new com.tcrm.admin.product.model.KolItemDO();
    deletedShop.setId(103L);
    deletedShop.setShopId(13L);
    deletedShop.setWeidianItemId("w-deleted-shop");
    when(links.listOpenItemsByKol(9L)).thenReturn(List.of(normal, orphanProduct, deletedShop));
    java.util.concurrent.atomic.AtomicLong ids = new java.util.concurrent.atomic.AtomicLong(700L);
    org.mockito.Mockito.doAnswer(
            invocation -> {
              invocation.getArgument(0, KolCleanupItemDO.class).setId(ids.incrementAndGet());
              return 1;
            })
        .when(items)
        .insert(any(KolCleanupItemDO.class));

    Instant at = Instant.parse("2026-12-28T10:00:00Z");
    List<Long> created =
        service.createPendingItems(9L, "KOL0009", 5L, "MANUAL", "cleanup", at, 42L);

    assertThat(created).containsExactly(701L, 702L, 703L);
    org.mockito.ArgumentCaptor<KolCleanupItemDO> captor =
        org.mockito.ArgumentCaptor.forClass(KolCleanupItemDO.class);
    org.mockito.Mockito.verify(items, org.mockito.Mockito.times(3)).insert(captor.capture());
    assertThat(captor.getAllValues())
        .extracting(
            KolCleanupItemDO::getKolItemId,
            KolCleanupItemDO::getShopId,
            KolCleanupItemDO::getWeidianItemId)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(101L, 11L, "w-normal"),
            org.assertj.core.groups.Tuple.tuple(102L, 12L, "w-deleted-product"),
            org.assertj.core.groups.Tuple.tuple(103L, 13L, "w-deleted-shop"));
    assertThat(captor.getAllValues())
        .allSatisfy(
            row -> {
              assertThat(row.getStatus()).isEqualTo("PENDING");
              assertThat(row.getTriggerType()).isEqualTo("MANUAL");
              assertThat(row.getCleanupTime()).isEqualTo(at);
              assertThat(row.getDeleted()).isFalse();
            });
  }
}
