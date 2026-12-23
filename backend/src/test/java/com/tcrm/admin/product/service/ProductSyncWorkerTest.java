package com.tcrm.admin.product.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.tcrm.admin.integration.service.WeidianApiException;
import com.tcrm.admin.product.api.WeidianItemCopyApi;
import com.tcrm.admin.product.api.WeidianItemSyncApi;
import com.tcrm.admin.product.api.WeidianItemSyncApi.DetailContent;
import com.tcrm.admin.product.api.WeidianItemSyncApi.ItemAttribute;
import com.tcrm.admin.product.api.WeidianItemSyncApi.ItemValues;
import com.tcrm.admin.product.api.WeidianItemSyncApi.RemoteItem;
import com.tcrm.admin.product.api.WeidianItemSyncApi.RemoteSku;
import com.tcrm.admin.product.api.WeidianItemSyncApi.SkuAddition;
import com.tcrm.admin.product.api.WeidianItemSyncApi.SkuValue;
import com.tcrm.admin.product.mapper.KolItemMapper;
import com.tcrm.admin.product.mapper.ProductMapper;
import com.tcrm.admin.product.mapper.ProductSkuMapper;
import com.tcrm.admin.product.mapper.ProductSyncStateMapper;
import com.tcrm.admin.product.mapper.ProductSyncTaskItemMapper;
import com.tcrm.admin.product.mapper.ProductSyncTaskMapper;
import com.tcrm.admin.product.model.KolItemDO;
import com.tcrm.admin.product.model.ProductDO;
import com.tcrm.admin.product.model.ProductSkuDO;
import com.tcrm.admin.product.model.ProductSyncStateDO;
import com.tcrm.admin.product.model.ProductSyncTaskDO;
import com.tcrm.admin.product.model.ProductSyncTaskItemDO;
import com.tcrm.admin.shared.TestTransactions;
import com.tcrm.admin.system.api.EnabledTenantApi;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * What the sync worker does with one task (ADR-041 §4 step 3): source first, copies only after it
 * succeeded, retryable failures backing off, a conflict stopping the round, and disabled companies
 * skipped.
 */
class ProductSyncWorkerTest {
  private static final long TASK_ID = 100L;
  private static final long PRODUCT_ID = 7L;
  private static final long TENANT_ID = 1L;
  private static final long SHOP_ID = 3L;
  private static final long COPY_ITEM_ID = 11L;

  private final ProductSyncTaskMapper tasks = mock(ProductSyncTaskMapper.class);
  private final ProductSyncTaskItemMapper items = mock(ProductSyncTaskItemMapper.class);
  private final ProductSyncStateMapper states = mock(ProductSyncStateMapper.class);
  private final ProductMapper products = mock(ProductMapper.class);
  private final ProductSkuMapper skus = mock(ProductSkuMapper.class);
  private final KolItemMapper kolItems = mock(KolItemMapper.class);
  private final ShopService shops = mock(ShopService.class);
  private final WeidianItemCopyApi copies = mock(WeidianItemCopyApi.class);
  private final WeidianItemSyncApi weidian = mock(WeidianItemSyncApi.class);
  private final EnabledTenantApi tenants = mock(EnabledTenantApi.class);
  private final ProductSyncTasks book = new ProductSyncTasks(tasks, items, states, kolItems);
  private final TransactionTemplate tx = spy(TestTransactions.template());
  private ProductSyncWorker worker;

  @BeforeAll
  static void initMybatisPlus() {
    var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
    TableInfoHelper.initTableInfo(assistant, ProductSyncTaskDO.class);
    TableInfoHelper.initTableInfo(assistant, ProductSyncTaskItemDO.class);
    TableInfoHelper.initTableInfo(assistant, ProductSyncStateDO.class);
    TableInfoHelper.initTableInfo(assistant, ProductDO.class);
    TableInfoHelper.initTableInfo(assistant, ProductSkuDO.class);
    TableInfoHelper.initTableInfo(assistant, KolItemDO.class);
  }

  @BeforeEach
  void setUp() {
    worker =
        new ProductSyncWorker(
            tasks,
            items,
            states,
            products,
            skus,
            kolItems,
            book,
            shops,
            copies,
            weidian,
            tenants,
            tx,
            Duration.ofMinutes(5),
            new DirectExecutor(),
            true,
            Duration.ZERO);
    when(tenants.enabledTenantIds()).thenReturn(List.of(TENANT_ID));
    when(tasks.selectById(TASK_ID)).thenReturn(task());
    when(tasks.selectOne(any())).thenReturn(null);
    when(tasks.update(isNull(), any())).thenReturn(1);
    when(tasks.insert(any(ProductSyncTaskDO.class)))
        .thenAnswer(
            invocation -> {
              invocation.getArgument(0, ProductSyncTaskDO.class).setId(500L);
              return 1;
            });
    when(items.update(isNull(), any())).thenReturn(1);
    when(products.selectById(PRODUCT_ID)).thenReturn(product());
    when(states.selectOne(any())).thenReturn(state());
    when(states.lockByProduct(PRODUCT_ID)).thenAnswer(invocation -> state());
    when(shops.requireEnabled(Long.valueOf(SHOP_ID)))
        .thenReturn(new com.tcrm.admin.product.model.ShopDO());
    when(copies.isShopAuthorized(anyLong())).thenReturn(true);
    when(skus.selectList(any())).thenReturn(List.of());
    when(kolItems.selectById(COPY_ITEM_ID)).thenReturn(copy());
    when(kolItems.selectList(any())).thenReturn(List.of());
    when(weidian.probe(anyLong(), anyString())).thenReturn(Optional.of(remote("t169_系统名")));
    when(weidian.retryable(any())).thenReturn(false);
  }

  @Test
  void shouldNotQueryTheDatabase_whenTheWorkerIsDisabled() {
    ProductSyncWorker disabled =
        new ProductSyncWorker(
            tasks,
            items,
            states,
            products,
            skus,
            kolItems,
            book,
            shops,
            copies,
            weidian,
            tenants,
            tx,
            Duration.ofMinutes(5),
            new DirectExecutor(),
            false,
            Duration.ZERO);

    disabled.scheduled();
    disabled.run(null);

    verify(tasks, never()).listDueIds(any(), anyInt());
    verify(tasks, never()).listUnfinishedIds(anyInt());
    verify(tenants, never()).enabledTenantIds();
  }

  @Test
  void pushesOnlyDetailAndKeepsTargetProductFields() {
    var task = task(false);
    task.setTriggerType(ProductSyncTasks.DETAIL_CHANGE);
    when(tasks.selectById(TASK_ID)).thenReturn(task);
    var state = state();
    var detail = List.of(new DetailContent(1, null, null, "new detail", null, 1));
    state.setDetailSnapshot(ProductSyncSnapshots.detailSnapshot(detail));
    when(states.selectOne(any())).thenReturn(state);
    RemoteItem target = remote("Target name");
    when(weidian.probe(eq(4L), eq("7001"))).thenReturn(Optional.of(target));
    when(weidian.readDetail(target)).thenReturn(Optional.of(List.of()));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(copyItem("pending", null)))
        .thenReturn(List.of(copyItem("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian)
        .updateWithDetail(
            target,
            new ItemValues(
                target.name(), target.images(), target.price(), target.onSale(), List.of()),
            detail);
    verify(weidian, never()).updateStock(anyLong(), anyString(), any(Integer.class));
    verify(weidian, never()).update(any(), any());
  }

  @Test
  void shouldPushTheSourceThenEachCopy_whenEverythingSucceeds() {
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null), copyItem("pending", null)))
        .thenReturn(List.of(source("success", 5L), copyItem("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian, times(2)).update(any(RemoteItem.class), any());
    verify(weidian, times(2)).updateStock(anyLong(), anyString(), eq(5));
    assertThat(itemUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.ITEM_SUCCESS, 5L));
    assertThat(taskUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.TASK_COMPLETED));
  }

  @Test
  void shouldSkipTheCopiesAndFailTheTask_whenTheSourcePushFails() {
    org.mockito.Mockito.doThrow(new IllegalStateException("boom"))
        .when(weidian)
        .update(any(RemoteItem.class), any());
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null), copyItem("pending", null)))
        .thenReturn(List.of(source("pending", null), copyItem("pending", null)))
        .thenReturn(List.of(source("failed", null), copyItem("skipped", null)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian, never()).updateStock(anyLong(), anyString(), any(Integer.class));
    verify(weidian, times(1)).update(any(RemoteItem.class), any());
    assertThat(itemUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.ITEM_FAILED))
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.ITEM_SKIPPED));
    assertThat(taskUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.TASK_FAILED));
  }

  @Test
  void shouldBackOffWithoutTouchingTheCopies_whenTheSourceFailureIsRetryable() {
    org.mockito.Mockito.doThrow(new IllegalStateException("busy"))
        .when(weidian)
        .update(any(RemoteItem.class), any());
    when(weidian.retryable(any())).thenReturn(true);
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null), copyItem("pending", null)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian, times(1)).update(any(RemoteItem.class), any());
    assertThat(itemUpdateValues())
        .anySatisfy(
            values ->
                assertThat(values)
                    .contains(ProductSyncTasks.ITEM_PENDING)
                    .anySatisfy(
                        value ->
                            assertThat(value)
                                .isInstanceOf(Instant.class)
                                .satisfies(
                                    at ->
                                        assertThat((Instant) at)
                                            .isAfter(Instant.now().plus(Duration.ofSeconds(5))))));
    assertThat(taskUpdateValues())
        .noneSatisfy(values -> assertThat(values).contains(ProductSyncTasks.TASK_FAILED));
  }

  @Test
  void shouldMarkTheRoundConflict_withoutPushing_whenWeidianChangedSinceTheBaseline() {
    when(weidian.probe(anyLong(), anyString())).thenReturn(Optional.of(remote("t169_微店改名")));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null), copyItem("pending", null)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian, never()).update(any(RemoteItem.class), any());
    assertThat(itemUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.ITEM_SKIPPED));
    assertThat(taskUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.TASK_CONFLICT));
  }

  @Test
  void shouldFailTheSourceAndSkipTheCopies_whenTheShopIsDisabled() {
    org.mockito.Mockito.doThrow(
            new com.tcrm.admin.shared.BusinessException(
                com.tcrm.admin.shared.ErrorCode.SHOP_DISABLED))
        .when(shops)
        .requireEnabled(SHOP_ID);
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null), copyItem("pending", null)))
        .thenReturn(List.of(source("pending", null), copyItem("pending", null)))
        .thenReturn(List.of(source("failed", null), copyItem("skipped", null)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian, never()).probe(anyLong(), anyString());
    verify(weidian, never()).update(any(RemoteItem.class), any());
    assertThat(itemUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.ITEM_FAILED))
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.ITEM_SKIPPED));
    assertThat(taskUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.TASK_FAILED));
  }

  @Test
  void shouldSkipEveryTaskOfADisabledCompany() {
    when(tenants.enabledTenantIds()).thenReturn(List.of(2L));

    worker.processTask(TASK_ID, Set.of(2L));

    verify(products, never()).selectById(anyLong());
    verify(weidian, never()).probe(anyLong(), anyString());
  }

  @Test
  void shouldReclaimADetailOnly_whenTheClaimWins() {
    when(items.update(isNull(), any())).thenReturn(0);
    assertThat(worker.claimItem(source("pending", null))).isFalse();

    when(items.update(isNull(), any())).thenReturn(1);
    assertThat(worker.claimItem(source("pending", null))).isTrue();
  }

  @Test
  void shouldBackOffLongerWithEachAttempt() {
    assertThat(ProductSyncWorker.backoff(1)).isEqualTo(Duration.ofSeconds(10));
    assertThat(ProductSyncWorker.backoff(2)).isEqualTo(Duration.ofSeconds(30));
    assertThat(ProductSyncWorker.backoff(3)).isEqualTo(Duration.ofMinutes(1));
    assertThat(ProductSyncWorker.backoff(4)).isEqualTo(Duration.ofMinutes(5));
    assertThat(ProductSyncWorker.backoff(9)).isEqualTo(Duration.ofMinutes(10));
  }

  @Test
  void shouldNotClaimADetailBeforeItsNextAttempt() {
    ProductSyncTaskItemDO waiting = source("pending", null);
    waiting.setNextAttemptAt(Instant.now().plus(Duration.ofHours(1)));

    worker.claimItem(waiting);

    ArgumentCaptor<Wrapper<ProductSyncTaskItemDO>> claim = ArgumentCaptor.forClass(Wrapper.class);
    verify(items).update(isNull(), claim.capture());
    assertThat(((LambdaUpdateWrapper<?>) claim.getValue()).getSqlSegment())
        .contains("next_attempt_at");
  }

  @Test
  void shouldPushEveryMatchedModelToTheSource_byAttributeCombination() {
    ProductSkuDO red = skuRow(11L, "尺寸:S;颜色:红色", "9.00", 2);
    when(skus.selectList(any())).thenReturn(List.of(red));
    when(states.selectOne(any()))
        .thenReturn(
            state(
                "[{\"attrKey\":\"尺寸:S;颜色:红色\",\"attrValues\":[{\"attrTitle\":\"颜色\","
                    + "\"attrValue\":\"红色\"},{\"attrTitle\":\"尺寸\",\"attrValue\":\"S\"}],"
                    + "\"price\":\"10.00\",\"stock\":1}]"));
    RemoteItem before =
        remoteWithSkus(
            SHOP_ID,
            "9001",
            List.of(remoteSku(List.of(201L, 101L), List.of(attr("尺寸", "S"), attr("颜色", "红色")))));
    RemoteItem after =
        remoteWithSkus(
            SHOP_ID,
            "9001",
            "t169_系统名",
            "9.00",
            null,
            List.of(
                remoteSku(
                    9001L,
                    List.of(201L, 101L),
                    List.of(attr("尺寸", "S"), attr("颜色", "红色")),
                    "9.00",
                    2)));
    when(weidian.probe(anyLong(), anyString())).thenReturn(Optional.of(before), Optional.of(after));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    ArgumentCaptor<ItemValues> values = ArgumentCaptor.forClass(ItemValues.class);
    verify(weidian).update(any(RemoteItem.class), values.capture());
    assertThat(values.getValue().skus())
        .containsExactly(new SkuValue(9001L, new BigDecimal("9.00"), 2));
    verify(weidian, never()).updateStock(anyLong(), anyString(), any(Integer.class));
    assertThat(itemUpdateValues())
        .anySatisfy(update -> assertThat(update).contains(ProductSyncTasks.ITEM_SUCCESS));
  }

  @Test
  void failsSourceWhenTitleReadBackAfterWriteIsStale() {
    when(weidian.probe(anyLong(), anyString()))
        .thenReturn(Optional.of(remote("t169_系统名")))
        .thenReturn(Optional.of(remote("t1217_old")));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("failed", null)));
    worker.processTask(TASK_ID, Set.of(TENANT_ID));
    verify(weidian).update(any(), any());
    verify(weidian, times(1 + ProductSyncWorker.REREAD_ATTEMPTS)).probe(anyLong(), anyString());
    assertThat(itemUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.ITEM_FAILED));
  }

  @Test
  void shouldWaitForThePushedPrice_whenTheFirstSourceRereadIsStale() {
    RemoteItem old =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t169_系统名",
            new BigDecimal("19.00"),
            List.of("https://img.test/a.jpg"),
            true,
            5,
            List.of(),
            true,
            null);
    RemoteItem fresh =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t169_系统名",
            new BigDecimal("20.00"),
            List.of("https://img.test/a.jpg"),
            true,
            5,
            List.of(),
            true,
            null);
    ProductSyncStateDO baseline = state();
    baseline.setRemoteSnapshot(ProductSyncSnapshots.of(old, List.of()));
    when(states.selectOne(any())).thenReturn(baseline);
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(baseline);
    when(weidian.probe(anyLong(), anyString()))
        .thenReturn(Optional.of(old), Optional.of(old), Optional.of(fresh));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian, times(3)).probe(anyLong(), anyString());
    assertThat(itemUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.ITEM_SUCCESS));
    assertThat(stateUpdateValues())
        .anySatisfy(text -> assertThat(text).contains("\"price\":\"20.00\""));
  }

  @Test
  void shouldFailWithoutWritingTheBaseline_whenTheSourceRereadStaysAtTheOldPrice() {
    RemoteItem old =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t169_系统名",
            new BigDecimal("19.00"),
            List.of("https://img.test/a.jpg"),
            true,
            5,
            List.of(),
            true,
            null);
    ProductSyncStateDO baseline = state();
    baseline.setRemoteSnapshot(ProductSyncSnapshots.of(old, List.of()));
    when(states.selectOne(any())).thenReturn(baseline);
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(baseline);
    when(weidian.probe(anyLong(), anyString())).thenReturn(Optional.of(old));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("failed", null)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian, times(1 + ProductSyncWorker.REREAD_ATTEMPTS)).probe(anyLong(), anyString());
    assertThat(itemUpdateValues())
        .anySatisfy(
            values ->
                assertThat(values)
                    .contains(ProductSyncTasks.ITEM_FAILED)
                    .anySatisfy(
                        value ->
                            assertThat(value)
                                .isInstanceOf(String.class)
                                .satisfies(
                                    text -> assertThat((String) text).contains("微店回读未确认商品价格"))));
    assertThat(taskUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.TASK_FAILED));
    ArgumentCaptor<Wrapper<ProductSyncStateDO>> stateUpdates =
        ArgumentCaptor.forClass(Wrapper.class);
    verify(states, org.mockito.Mockito.atLeastOnce()).update(isNull(), stateUpdates.capture());
    assertThat(
            stateUpdates.getAllValues().stream()
                .map(wrapper -> ((LambdaUpdateWrapper<?>) wrapper).getSqlSet())
                .filter(sql -> sql != null && sql.contains("remote_snapshot")))
        .isEmpty();
  }

  @Test
  void shouldWaitForThePushedModelPrice_whenTheFirstSourceRereadIsStale() {
    when(skus.selectList(any())).thenReturn(List.of(skuRow(11L, "颜色:红色", "9.00", 2)));
    RemoteItem before =
        remoteWithSkus(
            SHOP_ID, "9001", List.of(remoteSku(9001L, List.of(101L), List.of(attr("颜色", "红色")))));
    RemoteItem stale =
        remoteWithSkus(
            SHOP_ID,
            "9001",
            "t169_系统名",
            "9.00",
            null,
            List.of(remoteSku(9001L, List.of(101L), List.of(attr("颜色", "红色")), "10.00", 1)));
    RemoteItem fresh =
        remoteWithSkus(
            SHOP_ID,
            "9001",
            "t169_系统名",
            "9.00",
            null,
            List.of(remoteSku(9001L, List.of(101L), List.of(attr("颜色", "红色")), "9.00", 2)));
    ProductSyncStateDO baseline = state();
    baseline.setRemoteSnapshot(ProductSyncSnapshots.of(before, List.of()));
    when(states.selectOne(any())).thenReturn(baseline);
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(baseline);
    when(weidian.probe(anyLong(), anyString()))
        .thenReturn(Optional.of(before), Optional.of(stale), Optional.of(fresh));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian, times(3)).probe(anyLong(), anyString());
    assertThat(itemUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.ITEM_SUCCESS));
    assertThat(stateUpdateValues())
        .anySatisfy(text -> assertThat(text).contains("\"price\":\"9.00\""));
  }

  @Test
  void failsCopyWhenStatusReadBackAfterWriteIsStale() {
    var off =
        new RemoteItem(
            4L, "7001", "t1217_copy", BigDecimal.TEN, List.of(), false, 5, List.of(), true, null);
    when(weidian.probe(4L, "7001")).thenReturn(Optional.of(off));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null), copyItem("pending", null)))
        .thenReturn(List.of(source("success", 5L), copyItem("failed", null)));
    worker.processTask(TASK_ID, Set.of(TENANT_ID));
    verify(weidian, times(1 + ProductSyncWorker.REREAD_ATTEMPTS)).probe(4L, "7001");
    assertThat(itemUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.ITEM_FAILED));
  }

  @Test
  void shouldWaitForTheCopyStatus_whenTheFirstStatusRereadIsStale() {
    var off =
        new RemoteItem(
            4L, "7001", "t1217_copy", BigDecimal.TEN, List.of(), false, 5, List.of(), true, null);
    var on =
        new RemoteItem(
            4L, "7001", "t1217_copy", BigDecimal.TEN, List.of(), true, 5, List.of(), true, null);
    when(tasks.selectById(TASK_ID)).thenReturn(task(false));
    when(weidian.probe(4L, "7001")).thenReturn(Optional.of(off), Optional.of(off), Optional.of(on));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(copyItem("pending", null)))
        .thenReturn(List.of(copyItem("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian, times(3)).probe(4L, "7001");
    assertThat(itemUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.ITEM_SUCCESS));
  }

  @Test
  void rejectsUnconfirmedSaleAndTitleChanges() {
    ProductDO desired = product();
    ProductSyncWorker.verifySource(desired, remote(" t169_系统名 "));
    desired.setStatus(0);
    assertThatThrownBy(() -> ProductSyncWorker.verifySource(desired, remote("t169_系统名")))
        .isInstanceOf(IllegalStateException.class);
    desired.setStatus(1);
    assertThatThrownBy(() -> ProductSyncWorker.verifySource(desired, remote("t1217_old")))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void blocksSourceWriteWhenAttributeNamesAreMissing() {
    RemoteSku unresolved =
        new RemoteSku(9001L, List.of(101L), List.of(), new BigDecimal("20.00"), 3);
    when(weidian.probe(anyLong(), anyString()))
        .thenReturn(Optional.of(remoteWithSkus(SHOP_ID, "9001", List.of(unresolved))));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("failed", null)));
    worker.processTask(TASK_ID, Set.of(TENANT_ID));
    verify(weidian, never()).update(any(), any());
    verify(weidian, never()).deleteSku(anyLong(), anyString(), anyLong());
    assertThat(itemUpdateValues())
        .anySatisfy(
            values ->
                assertThat(values)
                    .contains(ProductSyncTasks.ITEM_FAILED)
                    .anySatisfy(
                        value ->
                            assertThat(value)
                                .isInstanceOf(String.class)
                                .satisfies(
                                    text ->
                                        assertThat((String) text)
                                            .contains(ProductSyncWorker.ATTRIBUTE_READ_ANOMALY))));
  }

  @Test
  void blocksCopyWriteWhenAttributeNamesAreMissing() {
    when(tasks.selectById(TASK_ID)).thenReturn(task(false));
    when(skus.selectList(any())).thenReturn(List.of(skuRow(11L, "颜色:红色", "9.00", 2)));
    RemoteSku unresolved =
        new RemoteSku(8001L, List.of(101L), List.of(), new BigDecimal("20.00"), 3);
    when(weidian.probe(eq(4L), eq("7001")))
        .thenReturn(Optional.of(remoteWithSkus(4L, "7001", List.of(unresolved))));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(copyItem("pending", null)))
        .thenReturn(List.of(copyItem("failed", null)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian, never()).update(any(), any());
    verify(weidian, never()).updateWithDetail(any(), any(), any());
    verify(weidian, never()).addSku(any(), any());
    verify(weidian, never()).deleteSku(anyLong(), anyString(), anyLong());
    assertThat(itemUpdateValues())
        .anySatisfy(
            values ->
                assertThat(values)
                    .contains(ProductSyncTasks.ITEM_FAILED)
                    .anySatisfy(
                        value ->
                            assertThat(value)
                                .isInstanceOf(String.class)
                                .satisfies(
                                    text ->
                                        assertThat((String) text)
                                            .contains(ProductSyncWorker.ATTRIBUTE_READ_ANOMALY))));
  }

  @Test
  void shouldEvictTheOldestAttrList_andKeepItemsIsolated() {
    String attrA =
        "[{\"attrTitle\":\"颜色\",\"attrValues\":[{\"attrId\":101,\"attrValue\":\"红色\"}]}]";
    String attrB =
        "[{\"attrTitle\":\"颜色\",\"attrValues\":[{\"attrId\":102,\"attrValue\":\"蓝色\"}]}]";
    RemoteItem first = remoteWithAttrList(3L, "9001", attrA);
    RemoteItem otherShop = remoteWithAttrList(4L, "9001", attrB);
    RemoteItem second = remoteWithAttrList(3L, "9002", attrA);
    RemoteItem third = remoteWithAttrList(3L, "9003", attrB);
    when(weidian.probe(3L, "9001")).thenReturn(Optional.of(first));
    when(weidian.probe(3L, "9001", attrA)).thenReturn(Optional.of(first));
    when(weidian.probe(4L, "9001")).thenReturn(Optional.of(otherShop));
    when(weidian.probe(4L, "9001", attrA)).thenReturn(Optional.of(otherShop));
    when(weidian.probe(3L, "9002")).thenReturn(Optional.of(second));
    when(weidian.probe(3L, "9003")).thenReturn(Optional.of(third));
    ProductSyncWorker limited =
        new ProductSyncWorker(
            tasks,
            items,
            states,
            products,
            skus,
            kolItems,
            book,
            shops,
            copies,
            weidian,
            tenants,
            tx,
            Duration.ofMinutes(5),
            new DirectExecutor(),
            true,
            2);

    limited.read(3L, "9001", null);
    limited.read(3L, "9001", null);
    limited.read(4L, "9001", null);
    limited.read(3L, "9002", null);
    limited.read(3L, "9003", null);
    limited.read(3L, "9001", null);

    verify(weidian).probe(3L, "9001", attrA);
    verify(weidian, times(2)).probe(3L, "9001");
    verify(weidian).probe(4L, "9001");
    verify(weidian, never()).probe(4L, "9001", attrA);
    verify(weidian).probe(3L, "9002");
    verify(weidian).probe(3L, "9003");
  }

  @Test
  void shouldAddSourceModelsAndNotUpdateStock_whenTheReadHasNoModelsButTheSystemHasRows() {
    when(skus.selectList(any())).thenReturn(List.of(skuRow(11L, "颜色:红色", "9.00", 2)));
    RemoteItem before = remoteWithSkus(SHOP_ID, "9001", List.of());
    RemoteItem after =
        remoteWithSkus(
            SHOP_ID,
            "9001",
            "t169_系统名",
            "9.00",
            null,
            List.of(remoteSku(9001L, List.of(101L), List.of(attr("颜色", "红色")), "9.00", 2)));
    when(weidian.probe(anyLong(), anyString())).thenReturn(Optional.of(before), Optional.of(after));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    ArgumentCaptor<ItemValues> values = ArgumentCaptor.forClass(ItemValues.class);
    verify(weidian).update(any(RemoteItem.class), values.capture());
    assertThat(values.getValue().skus()).isEmpty();
    assertThat(values.getValue().price()).isEqualByComparingTo("9.00");
    verify(weidian).addSku(any(RemoteItem.class), any(SkuAddition.class));
    verify(weidian, never()).updateStock(anyLong(), anyString(), any(Integer.class));
    assertThat(itemUpdateValues())
        .anySatisfy(update -> assertThat(update).contains(ProductSyncTasks.ITEM_SUCCESS));
  }

  @Test
  void shouldBlockTheSourcePush_whenTheReadHasModelsAndTheSystemHasNoRows() {
    RemoteItem remote =
        remoteWithSkus(
            SHOP_ID,
            "9001",
            "t169_系统名",
            "20.00",
            null,
            List.of(remoteSku(9001L, List.of(101L), List.of(attr("颜色", "红色")), "20.00", 1)));
    when(weidian.probe(anyLong(), anyString())).thenReturn(Optional.of(remote));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("failed", null)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian, never()).update(any(RemoteItem.class), any());
    verify(weidian, never()).updateStock(anyLong(), anyString(), any(Integer.class));
    verify(weidian, never()).addSku(any(RemoteItem.class), any(SkuAddition.class));
    verify(weidian, never()).deleteSku(anyLong(), anyString(), any());
    assertThat(
            itemUpdateValues().stream()
                .flatMap(values -> values.stream())
                .filter(String.class::isInstance)
                .map(String.class::cast)
                .toList())
        .anySatisfy(text -> assertThat(text).contains("本地缺少型号映射"));
  }

  @Test
  void shouldMarkAConflict_whenModelsAppearOnAModelLessBaseline() {
    RemoteItem baselineItem = remoteWithSkus(SHOP_ID, "9001", "t169_系统名", "20.00", 5, null);
    ProductSyncStateDO baseline = state();
    baseline.setRemoteSnapshot(ProductSyncSnapshots.of(baselineItem, List.of()));
    when(states.selectOne(any())).thenReturn(baseline);
    RemoteItem nowWithModels =
        remoteWithSkus(
            SHOP_ID,
            "9001",
            "t169_系统名",
            "20.00",
            null,
            List.of(remoteSku(9001L, List.of(101L), List.of(attr("颜色", "红色")), "20.00", 1)));
    when(weidian.probe(anyLong(), anyString())).thenReturn(Optional.of(nowWithModels));
    when(items.listByTask(TASK_ID)).thenReturn(List.of(source("pending", null)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian, never()).update(any(RemoteItem.class), any());
    verify(weidian, never()).updateStock(anyLong(), anyString(), any(Integer.class));
    assertThat(itemUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.ITEM_SKIPPED));
    assertThat(taskUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.TASK_CONFLICT));
  }

  @Test
  void shouldPushOnlyItemFields_whenTheSourceReadHasNoSkuList() {
    when(skus.selectList(any())).thenReturn(List.of(skuRow(11L, "颜色:红色", "9.00", 2)));
    when(weidian.probe(anyLong(), anyString()))
        .thenReturn(Optional.of(remoteWithSkus(SHOP_ID, "9001", null)));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    ArgumentCaptor<ItemValues> values = ArgumentCaptor.forClass(ItemValues.class);
    verify(weidian).update(any(RemoteItem.class), values.capture());
    assertThat(values.getValue().skus()).isEmpty();
    assertThat(values.getValue().price()).isEqualByComparingTo("9.00");
    verify(weidian, never()).updateStock(anyLong(), anyString(), any(Integer.class));
  }

  @Test
  void shouldUpdateSourceStock_whenSkusAreAbsentOnAModelLessProduct() {
    RemoteItem before = remoteWithSkus(SHOP_ID, "9001", "t169_系统名", "20.00", 3, null);
    RemoteItem after = remoteWithSkus(SHOP_ID, "9001", "t169_系统名", "20.00", 5, null);
    when(weidian.probe(anyLong(), anyString())).thenReturn(Optional.of(before), Optional.of(after));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    ArgumentCaptor<ItemValues> values = ArgumentCaptor.forClass(ItemValues.class);
    verify(weidian).update(any(RemoteItem.class), values.capture());
    assertThat(values.getValue().skus()).isEmpty();
    assertThat(values.getValue().price()).isEqualByComparingTo("20.00");
    verify(weidian).updateStock(SHOP_ID, "9001", 5);
    assertThat(stateUpdateValues()).anySatisfy(text -> assertThat(text).contains("skusAbsent"));
    assertThat(itemUpdateValues())
        .anySatisfy(update -> assertThat(update).contains(ProductSyncTasks.ITEM_SUCCESS));
  }

  @Test
  void shouldUpdateCopyStock_whenSkusAreAbsentOnAModelLessProduct() {
    when(tasks.selectById(TASK_ID)).thenReturn(task(false));
    when(weidian.probe(eq(4L), eq("7001")))
        .thenReturn(Optional.of(remoteWithSkus(4L, "7001", "t169_系统名", "20.00", 3, null)));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(copyItem("pending", null)))
        .thenReturn(List.of(copyItem("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    ArgumentCaptor<ItemValues> values = ArgumentCaptor.forClass(ItemValues.class);
    verify(weidian).update(any(RemoteItem.class), values.capture());
    assertThat(values.getValue().skus()).isEmpty();
    verify(weidian).updateStock(4L, "7001", 5);
    assertThat(itemUpdateValues())
        .anySatisfy(update -> assertThat(update).contains(ProductSyncTasks.ITEM_SUCCESS));
  }

  @Test
  void shouldStillUpdateStock_whenSkusIsAnExplicitEmptyList() {
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    ArgumentCaptor<ItemValues> values = ArgumentCaptor.forClass(ItemValues.class);
    verify(weidian).update(any(RemoteItem.class), values.capture());
    assertThat(values.getValue().skus()).isEmpty();
    verify(weidian).updateStock(SHOP_ID, "9001", 5);
    assertThat(itemUpdateValues())
        .anySatisfy(update -> assertThat(update).contains(ProductSyncTasks.ITEM_SUCCESS));
  }

  @Test
  void shouldAddAModelOnTheCopy_usingTheSystemAttributes() {
    when(tasks.selectById(TASK_ID)).thenReturn(task(false));
    when(skus.selectList(any()))
        .thenReturn(List.of(skuRow(11L, "颜色:红色", "9.00", 2), skuRow(12L, "颜色:蓝色", "7.50", 0)));
    when(weidian.probe(eq(4L), eq("7001")))
        .thenReturn(
            Optional.of(
                remoteWithSkus(
                    4L, "7001", List.of(remoteSku(List.of(101L), List.of(attr("颜色", "红色")))))));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(copyItem("pending", null)))
        .thenReturn(List.of(copyItem("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian).addSku(any(RemoteItem.class), any(SkuAddition.class));
    ArgumentCaptor<SkuAddition> addition = ArgumentCaptor.forClass(SkuAddition.class);
    verify(weidian).addSku(any(RemoteItem.class), addition.capture());
    assertThat(addition.getValue().attributes()).containsExactly(new ItemAttribute("颜色", "蓝色"));
    assertThat(addition.getValue().price()).isEqualByComparingTo("7.50");
    assertThat(addition.getValue().stock()).isZero();
    verify(weidian, never()).deleteSku(anyLong(), anyString(), any());
  }

  @Test
  void shouldNotReconcileCopyModels_whenTheReadHasNoSkuList() {
    when(tasks.selectById(TASK_ID)).thenReturn(task(false));
    when(skus.selectList(any())).thenReturn(List.of(skuRow(11L, "颜色:红色", "9.00", 2)));
    when(weidian.probe(eq(4L), eq("7001")))
        .thenReturn(Optional.of(remoteWithSkus(4L, "7001", null)));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(copyItem("pending", null)))
        .thenReturn(List.of(copyItem("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian, never()).addSku(any(RemoteItem.class), any(SkuAddition.class));
    verify(weidian, never()).deleteSku(anyLong(), anyString(), any());
    verify(weidian, never()).updateStock(anyLong(), anyString(), any(Integer.class));
    ArgumentCaptor<ItemValues> values = ArgumentCaptor.forClass(ItemValues.class);
    verify(weidian).update(any(RemoteItem.class), values.capture());
    assertThat(values.getValue().skus()).isEmpty();
    assertThat(itemUpdateValues())
        .anySatisfy(v -> assertThat(v).contains(ProductSyncTasks.ITEM_SUCCESS));
  }

  @Test
  void shouldUseTheLowestModelPriceAsTheSourceItemPrice() {
    ProductSkuDO red = skuRow(11L, "颜色:红色", "9.00", 2);
    ProductSkuDO blue = skuRow(12L, "颜色:蓝色", "7.50", 0);
    when(skus.selectList(any())).thenReturn(List.of(red, blue));
    when(states.selectOne(any()))
        .thenReturn(
            state(
                "[{\"attrKey\":\"颜色:红色\",\"attrValues\":[{\"attrTitle\":\"颜色\","
                    + "\"attrValue\":\"红色\"}],\"price\":\"9.00\",\"stock\":2},"
                    + "{\"attrKey\":\"颜色:蓝色\",\"attrValues\":[{\"attrTitle\":\"颜色\","
                    + "\"attrValue\":\"蓝色\"}],\"price\":\"7.50\",\"stock\":0}]"));
    RemoteItem before =
        remoteWithSkus(
            SHOP_ID,
            "9001",
            List.of(
                new RemoteSku(
                    9001L, List.of(101L), List.of(attr("颜色", "红色")), new BigDecimal("9.00"), 2),
                new RemoteSku(
                    9002L, List.of(102L), List.of(attr("颜色", "蓝色")), new BigDecimal("7.50"), 0)));
    RemoteItem after =
        remoteWithSkus(
            SHOP_ID,
            "9001",
            "t169_系统名",
            "7.50",
            null,
            List.of(
                new RemoteSku(
                    9001L, List.of(101L), List.of(attr("颜色", "红色")), new BigDecimal("9.00"), 2),
                new RemoteSku(
                    9002L, List.of(102L), List.of(attr("颜色", "蓝色")), new BigDecimal("7.50"), 0)));
    when(weidian.probe(anyLong(), anyString())).thenReturn(Optional.of(before), Optional.of(after));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    ArgumentCaptor<ItemValues> values = ArgumentCaptor.forClass(ItemValues.class);
    verify(weidian).update(any(RemoteItem.class), values.capture());
    assertThat(values.getValue().price()).isEqualByComparingTo("7.50");
    assertThat(itemUpdateValues())
        .anySatisfy(update -> assertThat(update).contains(ProductSyncTasks.ITEM_SUCCESS));
  }

  @Test
  void shouldDeleteTheModelThatTheSourceDoesNotHave() {
    when(tasks.selectById(TASK_ID)).thenReturn(task(false));
    when(skus.selectList(any())).thenReturn(List.of(skuRow(11L, "颜色:红色", "9.00", 2)));
    when(weidian.probe(eq(4L), eq("7001")))
        .thenReturn(
            Optional.of(
                remoteWithSkus(
                    4L,
                    "7001",
                    List.of(
                        remoteSku(8001L, List.of(101L), List.of(attr("颜色", "红色"))),
                        remoteSku(8002L, List.of(102L), List.of(attr("颜色", "绿色")))))));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(copyItem("pending", null)))
        .thenReturn(List.of(copyItem("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian).deleteSku(4L, "7001", 8002L);
    verify(weidian, never()).addSku(any(RemoteItem.class), any(SkuAddition.class));
    ArgumentCaptor<ItemValues> values = ArgumentCaptor.forClass(ItemValues.class);
    verify(weidian).update(any(RemoteItem.class), values.capture());
    assertThat(values.getValue().skus())
        .containsExactly(new SkuValue(8001L, new BigDecimal("9.00"), 2));
  }

  @Test
  void shouldRecordAnUnmatchableModelInTheRemark_andKeepTheCopySuccessful() {
    when(tasks.selectById(TASK_ID)).thenReturn(task(false));
    when(skus.selectList(any())).thenReturn(List.of(skuRow(11L, "颜色:红色", "9.00", 2)));
    // The extra SKU names an attribute id that the item's attrList does not resolve, so its
    // combination cannot be keyed and the worker must not delete it.
    when(weidian.probe(eq(4L), eq("7001")))
        .thenReturn(
            Optional.of(
                remoteWithSkus(
                    4L,
                    "7001",
                    List.of(
                        remoteSku(8001L, List.of(101L), List.of(attr("颜色", "红色"))),
                        new RemoteSku(
                            8002L,
                            List.of(101L, 999L),
                            List.of(attr("颜色", "红色")),
                            new BigDecimal("5.00"),
                            0)))));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(copyItem("pending", null)))
        .thenReturn(List.of(copyItem("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian, never()).deleteSku(anyLong(), anyString(), any());
    assertThat(
            itemUpdateValues().stream()
                .flatMap(values -> values.stream())
                .filter(String.class::isInstance)
                .map(String.class::cast)
                .toList())
        .anySatisfy(text -> assertThat(text).contains("无法对应的型号"));
    assertThat(itemUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.ITEM_SUCCESS));
  }

  @Test
  void shouldFailTheCopyDetail_whenWeidianRefusesTheModelChange() {
    when(tasks.selectById(TASK_ID)).thenReturn(task(false));
    when(skus.selectList(any()))
        .thenReturn(List.of(skuRow(11L, "颜色:红色", "9.00", 2), skuRow(12L, "颜色:蓝色", "7.50", 0)));
    when(weidian.probe(eq(4L), eq("7001")))
        .thenReturn(
            Optional.of(
                remoteWithSkus(
                    4L,
                    "7001",
                    List.of(remoteSku(8001L, List.of(101L), List.of(attr("颜色", "红色")))))));
    org.mockito.Mockito.doThrow(
            new com.tcrm.admin.shared.BusinessException(
                com.tcrm.admin.shared.ErrorCode.WEIDIAN_API_FAILED, "微店商品缺少属性值 颜色=蓝色", null))
        .when(weidian)
        .addSku(any(RemoteItem.class), any(SkuAddition.class));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(copyItem("pending", null)))
        .thenReturn(List.of(copyItem("failed", null)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    assertThat(
            itemUpdateValues().stream()
                .flatMap(values -> values.stream())
                .filter(String.class::isInstance)
                .map(String.class::cast)
                .toList())
        .anySatisfy(text -> assertThat(text).contains("微店商品缺少属性值 颜色=蓝色"));
    assertThat(taskUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.TASK_PARTIAL_FAILED));
  }

  @Test
  void shouldStopOnAConflict_whenTheSourceModelStructureChangedInWeidian() {
    when(skus.selectList(any())).thenReturn(List.of(skuRow(11L, "颜色:红色", "9.00", 2)));
    when(states.selectOne(any()))
        .thenReturn(
            state(
                "[{\"attrKey\":\"颜色:红色\",\"attrValues\":[{\"attrTitle\":\"颜色\","
                    + "\"attrValue\":\"红色\"}],\"price\":\"10.00\",\"stock\":1}]"));
    when(weidian.probe(anyLong(), anyString()))
        .thenReturn(Optional.of(remoteWithSkus(SHOP_ID, "9001", List.of())));
    when(items.listByTask(TASK_ID)).thenReturn(List.of(source("pending", null)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian, never()).update(any(RemoteItem.class), any());
    assertThat(taskUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.TASK_CONFLICT));
  }

  @Test
  void shouldAddAndDeleteSourceModels_usingTheSourceAttributeIds() {
    when(skus.selectList(any()))
        .thenReturn(List.of(skuRow(11L, "颜色:红色", "9.00", 2), skuRow(12L, "颜色:蓝色", "7.50", 0)));
    RemoteItem before =
        remoteWithSkus(
            SHOP_ID,
            "9001",
            List.of(
                remoteSku(9001L, List.of(101L), List.of(attr("颜色", "红色"))),
                remoteSku(9002L, List.of(103L), List.of(attr("颜色", "绿色")))));
    RemoteItem after =
        remoteWithSkus(
            SHOP_ID,
            "9001",
            "t169_系统名",
            "7.50",
            null,
            List.of(
                remoteSku(9001L, List.of(101L), List.of(attr("颜色", "红色")), "9.00", 2),
                remoteSku(9003L, List.of(102L), List.of(attr("颜色", "蓝色")), "7.50", 0)));
    when(weidian.probe(anyLong(), anyString())).thenReturn(Optional.of(before), Optional.of(after));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    ArgumentCaptor<SkuAddition> addition = ArgumentCaptor.forClass(SkuAddition.class);
    verify(weidian).addSku(any(RemoteItem.class), addition.capture());
    assertThat(addition.getValue().attributes()).containsExactly(new ItemAttribute("颜色", "蓝色"));
    assertThat(addition.getValue().price()).isEqualByComparingTo("7.50");
    assertThat(addition.getValue().stock()).isZero();
    verify(weidian).deleteSku(SHOP_ID, "9001", 9002L);
    ArgumentCaptor<ItemValues> values = ArgumentCaptor.forClass(ItemValues.class);
    verify(weidian).update(any(RemoteItem.class), values.capture());
    assertThat(values.getValue().skus())
        .containsExactly(new SkuValue(9001L, new BigDecimal("9.00"), 2));
    assertThat(itemUpdateValues())
        .anySatisfy(update -> assertThat(update).contains(ProductSyncTasks.ITEM_SUCCESS));
  }

  @Test
  void shouldFailTheSourceDetail_whenTheTargetLacksAnAttributeValue() {
    when(skus.selectList(any()))
        .thenReturn(List.of(skuRow(11L, "颜色:红色", "9.00", 2), skuRow(12L, "颜色:蓝色", "7.50", 0)));
    when(weidian.probe(anyLong(), anyString()))
        .thenReturn(
            Optional.of(
                remoteWithSkus(
                    SHOP_ID,
                    "9001",
                    List.of(remoteSku(9001L, List.of(101L), List.of(attr("颜色", "红色")))))));
    org.mockito.Mockito.doThrow(
            new com.tcrm.admin.shared.BusinessException(
                com.tcrm.admin.shared.ErrorCode.WEIDIAN_API_FAILED, "微店商品缺少属性值 颜色=蓝色", null))
        .when(weidian)
        .addSku(any(RemoteItem.class), any(SkuAddition.class));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("failed", null)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    assertThat(itemUpdateValues())
        .anySatisfy(
            values ->
                assertThat(values)
                    .contains(ProductSyncTasks.ITEM_FAILED)
                    .anySatisfy(
                        value ->
                            assertThat(value)
                                .isInstanceOf(String.class)
                                .satisfies(
                                    text ->
                                        assertThat((String) text).contains("微店商品缺少属性值 颜色=蓝色"))));
    verify(weidian, never()).deleteSku(anyLong(), anyString(), any());
  }

  @Test
  void shouldRefreshTheSourceBaselineBeforeARetry_andNotAddTheSameModelTwice() {
    when(skus.selectList(any()))
        .thenReturn(List.of(skuRow(11L, "颜色:红色", "9.00", 2), skuRow(12L, "颜色:蓝色", "7.50", 0)));
    RemoteItem before =
        remoteWithSkus(
            SHOP_ID,
            "9001",
            List.of(
                remoteSku(9001L, List.of(101L), List.of(attr("颜色", "红色"))),
                remoteSku(9002L, List.of(103L), List.of(attr("颜色", "绿色")))));
    RemoteItem partialAfter =
        remoteWithSkus(
            SHOP_ID,
            "9001",
            "t169_系统名",
            "7.50",
            null,
            List.of(
                remoteSku(9001L, List.of(101L), List.of(attr("颜色", "红色")), "9.00", 2),
                remoteSku(9002L, List.of(103L), List.of(attr("颜色", "绿色")), "10.00", 1),
                remoteSku(9003L, List.of(102L), List.of(attr("颜色", "蓝色")), "7.50", 0)));
    RemoteItem completeAfter =
        remoteWithSkus(
            SHOP_ID,
            "9001",
            "t169_系统名",
            "7.50",
            null,
            List.of(
                remoteSku(9001L, List.of(101L), List.of(attr("颜色", "红色")), "9.00", 2),
                remoteSku(9003L, List.of(102L), List.of(attr("颜色", "蓝色")), "7.50", 0)));
    ProductSyncStateDO stateBefore = state();
    stateBefore.setRemoteSnapshot(ProductSyncSnapshots.of(before, List.of()));
    ProductSyncStateDO stateAfter = state();
    stateAfter.setRemoteSnapshot(ProductSyncSnapshots.of(partialAfter, List.of()));
    when(states.selectOne(any())).thenReturn(stateBefore, stateAfter);
    when(weidian.probe(anyLong(), anyString()))
        .thenReturn(
            Optional.of(before),
            Optional.of(partialAfter),
            Optional.of(partialAfter),
            Optional.of(completeAfter));
    when(weidian.retryable(any())).thenReturn(true);
    org.mockito.Mockito.doThrow(new WeidianApiException(10004, "busy", true))
        .doNothing()
        .when(weidian)
        .deleteSku(eq(SHOP_ID), eq("9001"), eq(9002L));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));
    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian, times(1)).addSku(any(RemoteItem.class), any(SkuAddition.class));
    verify(weidian, times(2)).deleteSku(SHOP_ID, "9001", 9002L);
    assertThat(itemUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.ITEM_PENDING))
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.ITEM_SUCCESS));
    assertThat(taskUpdateValues())
        .noneSatisfy(values -> assertThat(values).contains(ProductSyncTasks.TASK_CONFLICT));
    ArgumentCaptor<Wrapper<ProductSyncStateDO>> stateUpdates =
        ArgumentCaptor.forClass(Wrapper.class);
    verify(states, org.mockito.Mockito.atLeastOnce()).update(isNull(), stateUpdates.capture());
    assertThat(
            stateUpdates.getAllValues().stream()
                .map(wrapper -> ((LambdaUpdateWrapper<?>) wrapper).getSqlSet())
                .filter(sql -> sql != null && sql.contains("remote_snapshot"))
                .count())
        .isEqualTo(2);
  }

  @Test
  void shouldSucceedAndKeepTheAttrList_whenTheRereadOmitsItAfterADelete() {
    String attrList =
        "[{\"attrTitle\":\"颜色\",\"attrValues\":[{\"attrId\":101,\"attrValue\":\"红色\"},"
            + "{\"attrId\":102,\"attrValue\":\"蓝色\"}]}]";
    RemoteItem before =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t169_系统名",
            new BigDecimal("20.00"),
            List.of("https://img.test/a.jpg"),
            true,
            null,
            List.of(
                remoteSku(9001L, List.of(101L), List.of(attr("颜色", "红色"))),
                remoteSku(9002L, List.of(102L), List.of(attr("颜色", "蓝色")))),
            true,
            null,
            attrList);
    // After the delete Weidian omits attrList; the carried copy still names the remaining model.
    RemoteItem afterDelete =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t169_系统名",
            new BigDecimal("10.00"),
            List.of("https://img.test/a.jpg"),
            true,
            null,
            List.of(remoteSku(9001L, List.of(101L), List.of(attr("颜色", "红色")))),
            true,
            null,
            attrList);
    ProductSyncStateDO baseline = state();
    baseline.setRemoteSnapshot(ProductSyncSnapshots.of(before, List.of()));
    when(states.selectOne(any())).thenReturn(baseline);
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(baseline);
    when(skus.selectList(any())).thenReturn(List.of(skuRow(11L, "颜色:红色", "10.00", 1)));
    when(weidian.probe(eq(SHOP_ID), eq("9001"), anyString()))
        .thenReturn(Optional.of(before), Optional.of(afterDelete));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    // The re-read carried the pre-push attrList, so the 24 remaining models stay named.
    verify(weidian, org.mockito.Mockito.atLeastOnce())
        .probe(eq(SHOP_ID), eq("9001"), org.mockito.ArgumentMatchers.contains("attrId"));
    verify(weidian).deleteSku(SHOP_ID, "9001", 9002L);
    assertThat(itemUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.ITEM_SUCCESS));
    String written =
        stateUpdateValues().stream()
            .filter(text -> text.contains("\"skus\""))
            .findFirst()
            .orElseThrow();
    assertThat(written).contains("\"attrKey\":\"颜色:红色\"");
    assertThat(written).contains("\"attrList\"");
    assertThat(written).doesNotContain("颜色:蓝色");
  }

  @Test
  void shouldAddTheNextModelUsingTheAttrListCarriedFromTheBaseline() {
    String attrList =
        "[{\"attrTitle\":\"颜色\",\"attrValues\":[{\"attrId\":101,\"attrValue\":\"红色\"},"
            + "{\"attrId\":102,\"attrValue\":\"蓝色\"}]}]";
    RemoteItem readWithoutAttrList =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t169_系统名",
            new BigDecimal("20.00"),
            List.of("https://img.test/a.jpg"),
            true,
            null,
            List.of(remoteSku(9001L, List.of(101L), List.of(attr("颜色", "红色")))),
            true,
            null,
            attrList);
    RemoteItem afterAdd =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t169_系统名",
            new BigDecimal("7.50"),
            List.of("https://img.test/a.jpg"),
            true,
            null,
            List.of(
                remoteSku(9001L, List.of(101L), List.of(attr("颜色", "红色")), "10.00", 1),
                remoteSku(9003L, List.of(102L), List.of(attr("颜色", "蓝色")), "7.50", 0)),
            true,
            null,
            attrList);
    ProductSyncStateDO baseline = state();
    baseline.setRemoteSnapshot(ProductSyncSnapshots.of(readWithoutAttrList, List.of()));
    when(states.selectOne(any())).thenReturn(baseline);
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(baseline);
    when(skus.selectList(any()))
        .thenReturn(List.of(skuRow(11L, "颜色:红色", "10.00", 1), skuRow(12L, "颜色:蓝色", "7.50", 0)));
    when(weidian.probe(anyLong(), anyString())).thenReturn(Optional.of(readWithoutAttrList));
    when(weidian.probe(eq(SHOP_ID), eq("9001"), anyString()))
        .thenReturn(Optional.of(readWithoutAttrList), Optional.of(afterAdd));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian, org.mockito.Mockito.atLeastOnce())
        .probe(eq(SHOP_ID), eq("9001"), org.mockito.ArgumentMatchers.contains("attrId"));
    ArgumentCaptor<SkuAddition> addition = ArgumentCaptor.forClass(SkuAddition.class);
    verify(weidian).addSku(any(RemoteItem.class), addition.capture());
    assertThat(addition.getValue().attributes()).containsExactly(new ItemAttribute("颜色", "蓝色"));
    assertThat(addition.getValue().price()).isEqualByComparingTo("7.50");
    assertThat(itemUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.ITEM_SUCCESS));
  }

  @Test
  void shouldFailTheSourceDetail_whenAttrListStaysUnreadableAfterOneReread() {
    when(skus.selectList(any())).thenReturn(List.of(skuRow(11L, "颜色:红色", "9.00", 2)));
    RemoteItem readable =
        remoteWithSkus(
            SHOP_ID, "9001", List.of(remoteSku(9001L, List.of(101L), List.of(attr("颜色", "红色")))));
    RemoteItem unreadable =
        remoteWithSkus(
            SHOP_ID,
            "9001",
            List.of(new RemoteSku(9001L, List.of(101L), List.of(), new BigDecimal("9.00"), 2)));
    when(weidian.probe(anyLong(), anyString()))
        .thenReturn(Optional.of(readable), Optional.of(unreadable), Optional.of(unreadable));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("failed", null)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian, times(3)).probe(anyLong(), anyString());
    assertThat(itemUpdateValues())
        .anySatisfy(
            values ->
                assertThat(values)
                    .contains(ProductSyncTasks.ITEM_FAILED)
                    .anySatisfy(
                        value ->
                            assertThat(value)
                                .isInstanceOf(String.class)
                                .satisfies(
                                    text ->
                                        assertThat((String) text)
                                            .contains(ProductSyncWorker.ATTRIBUTE_READ_ANOMALY))));
    ArgumentCaptor<Wrapper<ProductSyncStateDO>> stateUpdates =
        ArgumentCaptor.forClass(Wrapper.class);
    verify(states, org.mockito.Mockito.atLeastOnce()).update(isNull(), stateUpdates.capture());
    assertThat(
            stateUpdates.getAllValues().stream()
                .map(wrapper -> ((LambdaUpdateWrapper<?>) wrapper).getSqlSet())
                .filter(sql -> sql != null && sql.contains("remote_snapshot")))
        .isEmpty();
  }

  @Test
  void shouldFailWithoutWritingTheBaseline_whenTheKnownAttrListDoesNotNameTheModels() {
    String attrList =
        "[{\"attrTitle\":\"颜色\",\"attrValues\":[{\"attrId\":101,\"attrValue\":\"红色\"}]}]";
    RemoteItem readable =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t169_系统名",
            new BigDecimal("20.00"),
            List.of("https://img.test/a.jpg"),
            true,
            null,
            List.of(remoteSku(9001L, List.of(101L), List.of(attr("颜色", "红色")))),
            true,
            null,
            attrList);
    RemoteItem unreadable =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t169_系统名",
            new BigDecimal("20.00"),
            List.of("https://img.test/a.jpg"),
            true,
            null,
            List.of(new RemoteSku(9001L, List.of(999L), List.of(), new BigDecimal("20.00"), 1)),
            true,
            null,
            null);
    ProductSyncStateDO baseline = state();
    baseline.setRemoteSnapshot(ProductSyncSnapshots.of(readable, List.of()));
    when(states.selectOne(any())).thenReturn(baseline);
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(baseline);
    when(skus.selectList(any())).thenReturn(List.of(skuRow(11L, "颜色:红色", "10.00", 1)));
    when(weidian.probe(eq(SHOP_ID), eq("9001"), anyString()))
        .thenReturn(Optional.of(readable), Optional.of(unreadable), Optional.of(unreadable));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("failed", null)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    assertThat(itemUpdateValues())
        .anySatisfy(
            values ->
                assertThat(values)
                    .contains(ProductSyncTasks.ITEM_FAILED)
                    .anySatisfy(
                        value ->
                            assertThat(value)
                                .isInstanceOf(String.class)
                                .satisfies(
                                    text ->
                                        assertThat((String) text)
                                            .contains(ProductSyncWorker.ATTRIBUTE_READ_ANOMALY))));
    ArgumentCaptor<Wrapper<ProductSyncStateDO>> stateUpdates =
        ArgumentCaptor.forClass(Wrapper.class);
    verify(states, org.mockito.Mockito.atLeastOnce()).update(isNull(), stateUpdates.capture());
    assertThat(
            stateUpdates.getAllValues().stream()
                .map(wrapper -> ((LambdaUpdateWrapper<?>) wrapper).getSqlSet())
                .filter(sql -> sql != null && sql.contains("remote_snapshot")))
        .isEmpty();
  }

  @Test
  void shouldRecordTheRevisionReadBeforeThePush_whenAnEditHappensDuringIt() {
    ProductSyncStateDO state = state();
    when(states.selectOne(any())).thenReturn(state);
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(state);
    AtomicBoolean edited = new AtomicBoolean();
    org.mockito.Mockito.doAnswer(
            invocation -> {
              if (edited.compareAndSet(false, true)) {
                state.setRevision(6L);
              }
              return null;
            })
        .when(weidian)
        .update(any(RemoteItem.class), any());
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null), copyItem("pending", null)))
        .thenReturn(List.of(source("success", 5L), copyItem("success", 6L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    // The source push was based on revision 5; the edit made during it must stay unpushed.
    assertThat(itemUpdateValues()).anySatisfy(values -> assertThat(values).contains(5L));
    ArgumentCaptor<ProductSyncTaskDO> inserted = ArgumentCaptor.forClass(ProductSyncTaskDO.class);
    verify(tasks).insert(inserted.capture());
    assertThat(inserted.getValue().getBasedOnRevision()).isEqualTo(6L);
    assertThat(inserted.getValue().getIncludeSource()).isTrue();
  }

  @Test
  void shouldLockTheStateBeforeWritingTheBaseline_whenTheSourceSucceeds() {
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null), copyItem("pending", null)))
        .thenReturn(List.of(source("success", 5L), copyItem("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    InOrder order = inOrder(states);
    order.verify(states).lockByProduct(PRODUCT_ID);
    order.verify(states).update(isNull(), any());
  }

  @Test
  void shouldRunTheWholeTaskFailureInOneTransaction() {
    when(products.selectById(PRODUCT_ID)).thenReturn(null);
    when(items.listByTask(TASK_ID)).thenReturn(List.of(source("pending", null)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(tx, times(1)).execute(any());
    assertThat(taskUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.TASK_FAILED));
  }

  @Test
  void shouldPushStatusOnlyThroughOnSaleAndUpdateOnlyBaselineStatus() {
    ProductDO offProduct = product();
    offProduct.setStatus(0);
    when(products.selectById(PRODUCT_ID)).thenReturn(offProduct);
    ProductSyncStateDO baseline = state();
    baseline.setRemoteSnapshot(
        "{\"name\":\"t169_系统名\",\"images\":[\"https://img.test/a.jpg\"],"
            + "\"status\":1,\"incompleteModels\":true}");
    when(states.selectOne(any())).thenReturn(baseline);
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(baseline);
    when(skus.selectList(any())).thenReturn(List.of(skuRow(11L, "颜色:红色", "9.00", 2)));
    when(tasks.changedFieldsBetween(PRODUCT_ID, 4L, 5L)).thenReturn(List.of("offSale"));
    when(weidian.probe(eq(SHOP_ID), eq("9001")))
        .thenReturn(Optional.of(remote("t169_系统名")))
        .thenReturn(Optional.of(remoteWithStatus("t169_系统名", false)));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian).updateOnSale(any(RemoteItem.class), eq(false));
    verify(weidian, never()).update(any(), any());
    verify(weidian, never()).updateStock(anyLong(), anyString(), any(Integer.class));
    assertThat(itemUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.ITEM_SUCCESS, 5L));
    String written =
        stateUpdateValues().stream()
            .filter(text -> text.contains("\"status\":0"))
            .findFirst()
            .orElseThrow();
    assertThat(written)
        .contains("\"name\":\"t169_系统名\"", "\"incompleteModels\":true")
        .doesNotContain("\"skus\"", "\"stock\"");
  }

  @Test
  void shouldCallOnSaleForTheSourceAndEveryCopy() {
    ProductDO offProduct = product();
    offProduct.setStatus(0);
    when(products.selectById(PRODUCT_ID)).thenReturn(offProduct);
    when(tasks.changedFieldsBetween(PRODUCT_ID, 4L, 5L)).thenReturn(List.of("offSale"));
    RemoteItem copyOn =
        new RemoteItem(
            4L,
            "7001",
            "t1217_copy",
            BigDecimal.TEN,
            List.of("https://img.test/c.jpg"),
            true,
            5,
            List.of(),
            true,
            null);
    RemoteItem copyOff =
        new RemoteItem(
            4L,
            "7001",
            "t1217_copy",
            BigDecimal.TEN,
            List.of("https://img.test/c.jpg"),
            false,
            5,
            List.of(),
            true,
            null);
    when(weidian.probe(eq(SHOP_ID), eq("9001")))
        .thenReturn(Optional.of(remote("t169_系统名")))
        .thenReturn(Optional.of(remoteWithStatus("t169_系统名", false)));
    when(weidian.probe(eq(4L), eq("7001")))
        .thenReturn(Optional.of(copyOn))
        .thenReturn(Optional.of(copyOff));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null), copyItem("pending", null)))
        .thenReturn(List.of(source("success", 5L), copyItem("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    ArgumentCaptor<RemoteItem> targets = ArgumentCaptor.forClass(RemoteItem.class);
    verify(weidian, times(2)).updateOnSale(targets.capture(), eq(false));
    assertThat(targets.getAllValues())
        .extracting(RemoteItem::shopId, RemoteItem::itemId)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(SHOP_ID, "9001"),
            org.assertj.core.groups.Tuple.tuple(4L, "7001"));
    verify(weidian, never()).update(any(), any());
    verify(weidian, never()).updateStock(anyLong(), anyString(), any(Integer.class));
    assertThat(taskUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.TASK_COMPLETED));
  }

  @Test
  void shouldFailStatusOnlySource_whenStatusReadBackNeverConfirms() {
    ProductDO offProduct = product();
    offProduct.setStatus(0);
    when(products.selectById(PRODUCT_ID)).thenReturn(offProduct);
    when(tasks.changedFieldsBetween(PRODUCT_ID, 4L, 5L)).thenReturn(List.of("offSale"));
    when(weidian.probe(anyLong(), anyString())).thenReturn(Optional.of(remote("t169_系统名")));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("failed", null)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian, times(1 + ProductSyncWorker.REREAD_ATTEMPTS)).probe(SHOP_ID, "9001");
    assertThat(itemUpdateValues())
        .anySatisfy(
            values ->
                assertThat(values)
                    .contains(ProductSyncTasks.ITEM_FAILED)
                    .anySatisfy(
                        value ->
                            assertThat(value)
                                .isInstanceOf(String.class)
                                .satisfies(
                                    text -> assertThat((String) text).contains("微店回读未确认商品上下架状态"))));
    ArgumentCaptor<Wrapper<ProductSyncStateDO>> stateUpdates =
        ArgumentCaptor.forClass(Wrapper.class);
    verify(states, org.mockito.Mockito.atLeastOnce()).update(isNull(), stateUpdates.capture());
    assertThat(
            stateUpdates.getAllValues().stream()
                .map(wrapper -> ((LambdaUpdateWrapper<?>) wrapper).getSqlSet())
                .filter(sql -> sql != null && sql.contains("remote_snapshot")))
        .isEmpty();
  }

  @Test
  void shouldFailStatusOnlySource_whenOnSaleReturnsAnErrorCode() {
    ProductDO offProduct = product();
    offProduct.setStatus(0);
    when(products.selectById(PRODUCT_ID)).thenReturn(offProduct);
    when(tasks.changedFieldsBetween(PRODUCT_ID, 4L, 5L)).thenReturn(List.of("offSale"));
    org.mockito.Mockito.doThrow(new WeidianApiException(200056, "Weidian API error 200056", false))
        .when(weidian)
        .updateOnSale(any(RemoteItem.class), anyBoolean());
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null), copyItem("pending", null)))
        .thenReturn(List.of(source("failed", null), copyItem("skipped", null)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    assertThat(itemUpdateValues())
        .anySatisfy(
            values ->
                assertThat(values)
                    .contains(ProductSyncTasks.ITEM_FAILED)
                    .anySatisfy(
                        value ->
                            assertThat(value)
                                .isInstanceOf(String.class)
                                .satisfies(text -> assertThat((String) text).contains("200056"))));
    assertThat(taskUpdateValues())
        .anySatisfy(values -> assertThat(values).contains(ProductSyncTasks.TASK_FAILED));
  }

  @Test
  void shouldFailStatusOnlySource_whenTheWriteAllowlistRefusesIt() {
    ProductDO offProduct = product();
    offProduct.setStatus(0);
    when(products.selectById(PRODUCT_ID)).thenReturn(offProduct);
    when(tasks.changedFieldsBetween(PRODUCT_ID, 4L, 5L)).thenReturn(List.of("offSale"));
    org.mockito.Mockito.doThrow(
            new com.tcrm.admin.shared.BusinessException(
                com.tcrm.admin.shared.ErrorCode.WEIDIAN_WRITE_NOT_ALLOWED,
                "The Weidian write allowlist does not permit item 9001 (1 configured item ids)",
                null))
        .when(weidian)
        .updateOnSale(any(RemoteItem.class), anyBoolean());
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("failed", null)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    assertThat(itemUpdateValues())
        .anySatisfy(
            values ->
                assertThat(values)
                    .contains(ProductSyncTasks.ITEM_FAILED)
                    .anySatisfy(
                        value ->
                            assertThat(value)
                                .isInstanceOf(String.class)
                                .satisfies(
                                    text ->
                                        assertThat((String) text)
                                            .contains("write allowlist does not permit"))));
  }

  @Test
  void shouldAdvanceTheRevisionAndQueueTheNextTask_afterAStatusOnlyRound() {
    ProductDO offProduct = product();
    offProduct.setStatus(0);
    when(products.selectById(PRODUCT_ID)).thenReturn(offProduct);
    ProductSyncStateDO state = state();
    when(states.selectOne(any())).thenReturn(state);
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(state);
    when(tasks.changedFieldsBetween(PRODUCT_ID, 4L, 5L)).thenReturn(List.of("offSale"));
    when(weidian.probe(eq(SHOP_ID), eq("9001")))
        .thenReturn(Optional.of(remote("t169_系统名")))
        .thenReturn(Optional.of(remoteWithStatus("t169_系统名", false)));
    AtomicBoolean pushed = new AtomicBoolean();
    org.mockito.Mockito.doAnswer(
            invocation -> {
              if (pushed.compareAndSet(false, true)) {
                state.setRevision(6L);
              }
              return null;
            })
        .when(weidian)
        .updateOnSale(any(RemoteItem.class), anyBoolean());
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    assertThat(itemUpdateValues()).anySatisfy(values -> assertThat(values).contains(5L));
    ArgumentCaptor<ProductSyncTaskDO> inserted = ArgumentCaptor.forClass(ProductSyncTaskDO.class);
    verify(tasks).insert(inserted.capture());
    assertThat(inserted.getValue().getBasedOnRevision()).isEqualTo(6L);
    assertThat(inserted.getValue().getIncludeSource()).isTrue();
  }

  @Test
  void shouldNotTreatMissingReadFieldsAsAConflict() {
    RemoteItem partial =
        new RemoteItem(SHOP_ID, "9001", "t169_系统名", null, null, null, null, null, true, null);
    when(weidian.probe(anyLong(), anyString())).thenReturn(Optional.of(partial));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("success", 5L)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    verify(weidian).update(any(RemoteItem.class), any());
    assertThat(taskUpdateValues())
        .noneSatisfy(values -> assertThat(values).contains(ProductSyncTasks.TASK_CONFLICT));
  }

  @Test
  void failsSourceWithoutWritingTheBaseline_whenTheReadBackPriceIsMissing() {
    assertReadBackFailure(
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t169_系统名",
            null,
            List.of("https://img.test/a.jpg"),
            true,
            5,
            List.of(),
            true,
            null),
        "微店回读未确认商品价格");
  }

  @Test
  void failsSourceWithoutWritingTheBaseline_whenTheReadBackStockIsMissing() {
    assertReadBackFailure(
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t169_系统名",
            new BigDecimal("20.00"),
            List.of("https://img.test/a.jpg"),
            true,
            null,
            List.of(),
            true,
            null),
        "微店回读未确认商品库存");
  }

  @Test
  void failsSourceWithoutWritingTheBaseline_whenTheReadBackImagesAreMissing() {
    assertReadBackFailure(
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t169_系统名",
            new BigDecimal("20.00"),
            null,
            true,
            5,
            List.of(),
            true,
            null),
        "微店回读未确认商品图片");
  }

  private void assertReadBackFailure(RemoteItem after, String reason) {
    ProductSyncStateDO baseline = state();
    when(states.selectOne(any())).thenReturn(baseline);
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(baseline);
    when(weidian.probe(anyLong(), anyString()))
        .thenReturn(Optional.of(remote("t169_系统名")))
        .thenReturn(Optional.of(after));
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null)))
        .thenReturn(List.of(source("failed", null)));

    worker.processTask(TASK_ID, Set.of(TENANT_ID));

    assertThat(itemUpdateValues())
        .anySatisfy(
            values ->
                assertThat(values)
                    .contains(ProductSyncTasks.ITEM_FAILED)
                    .anySatisfy(
                        value ->
                            assertThat(value)
                                .isInstanceOf(String.class)
                                .satisfies(text -> assertThat((String) text).contains(reason))));
    ArgumentCaptor<Wrapper<ProductSyncStateDO>> stateUpdates =
        ArgumentCaptor.forClass(Wrapper.class);
    verify(states, org.mockito.Mockito.atLeastOnce()).update(isNull(), stateUpdates.capture());
    assertThat(
            stateUpdates.getAllValues().stream()
                .map(wrapper -> ((LambdaUpdateWrapper<?>) wrapper).getSqlSet())
                .filter(sql -> sql != null && sql.contains("remote_snapshot")))
        .isEmpty();
  }

  private static RemoteItem remoteWithStatus(String name, boolean onSale) {
    return new RemoteItem(
        SHOP_ID,
        "9001",
        name,
        new BigDecimal("20.00"),
        List.of("https://img.test/a.jpg"),
        onSale,
        5,
        List.of(),
        true,
        null);
  }

  @SuppressWarnings("unchecked")
  private List<java.util.Collection<Object>> itemUpdateValues() {
    ArgumentCaptor<Wrapper<ProductSyncTaskItemDO>> captured =
        ArgumentCaptor.forClass(Wrapper.class);
    verify(items, org.mockito.Mockito.atLeastOnce()).update(isNull(), captured.capture());
    return captured.getAllValues().stream().map(ProductSyncWorkerTest::values).toList();
  }

  @SuppressWarnings("unchecked")
  private List<java.util.Collection<Object>> taskUpdateValues() {
    ArgumentCaptor<Wrapper<ProductSyncTaskDO>> captured = ArgumentCaptor.forClass(Wrapper.class);
    verify(tasks, org.mockito.Mockito.atLeastOnce()).update(isNull(), captured.capture());
    return captured.getAllValues().stream().map(ProductSyncWorkerTest::values).toList();
  }

  private static java.util.Collection<Object> values(Wrapper<?> wrapper) {
    return ((LambdaUpdateWrapper<?>) wrapper).getParamNameValuePairs().values();
  }

  private static ProductSyncTaskDO task() {
    return task(true);
  }

  private static ProductSyncTaskDO task(boolean includeSource) {
    ProductSyncTaskDO task = new ProductSyncTaskDO();
    task.setId(TASK_ID);
    task.setTenantId(TENANT_ID);
    task.setProductId(PRODUCT_ID);
    task.setTriggerType("SYSTEM_EDIT");
    task.setBasedOnRevision(5L);
    task.setIncludeSource(includeSource);
    task.setStatus("pending");
    task.setUpdateTime(Instant.parse("2026-12-12T00:00:00Z"));
    return task;
  }

  private static ProductDO product() {
    ProductDO product = new ProductDO();
    product.setId(PRODUCT_ID);
    product.setTenantId(TENANT_ID);
    product.setShopId(SHOP_ID);
    product.setWeidianItemId("9001");
    product.setName("t169_系统名");
    product.setPrice(new BigDecimal("20.00"));
    product.setStock(5);
    product.setStatus(1);
    product.setImages("[\"https://img.test/a.jpg\"]");
    return product;
  }

  private static ProductSyncStateDO state() {
    return state("[]");
  }

  private java.util.List<String> stateUpdateValues() {
    ArgumentCaptor<Wrapper<ProductSyncStateDO>> updates = ArgumentCaptor.forClass(Wrapper.class);
    verify(states, org.mockito.Mockito.atLeastOnce()).update(isNull(), updates.capture());
    return updates.getAllValues().stream()
        .map(wrapper -> ((LambdaUpdateWrapper<?>) wrapper).getParamNameValuePairs().values())
        .flatMap(java.util.Collection::stream)
        .filter(String.class::isInstance)
        .map(String.class::cast)
        .toList();
  }

  private static ProductSyncStateDO state(String skusJson) {
    ProductSyncStateDO state = new ProductSyncStateDO();
    state.setProductId(PRODUCT_ID);
    state.setRevision(5L);
    state.setSourceSyncedRevision(4L);
    state.setCopySyncedRevision(4L);
    state.setRemoteSnapshot(
        "{\"name\":\"t169_系统名\",\"images\":[\"https://img.test/a.jpg\"],"
            + "\"price\":\"20.00\",\"status\":1,\"skus\":"
            + skusJson
            + "}");
    return state;
  }

  private static RemoteItem remoteWithAttrList(long shopId, String itemId, String attrList) {
    return new RemoteItem(
        shopId,
        itemId,
        "t1217_属性商品",
        new BigDecimal("20.00"),
        List.of("https://img.test/a.jpg"),
        true,
        null,
        List.of(),
        true,
        null,
        attrList);
  }

  private static RemoteItem remoteWithSkus(long shopId, String itemId, List<RemoteSku> skus) {
    return new RemoteItem(
        shopId,
        itemId,
        "t169_系统名",
        new BigDecimal("20.00"),
        List.of("https://img.test/a.jpg"),
        true,
        null,
        skus,
        true,
        null);
  }

  private static RemoteItem remoteWithSkus(
      long shopId, String itemId, String name, String price, Integer stock, List<RemoteSku> skus) {
    return new RemoteItem(
        shopId,
        itemId,
        name,
        new BigDecimal(price),
        List.of("https://img.test/a.jpg"),
        true,
        stock,
        skus,
        true,
        null);
  }

  private static RemoteSku remoteSku(List<Long> attributeIds, List<ItemAttribute> attributes) {
    return remoteSku(9001L, attributeIds, attributes);
  }

  private static RemoteSku remoteSku(
      Long skuId, List<Long> attributeIds, List<ItemAttribute> attributes) {
    return new RemoteSku(skuId, attributeIds, attributes, new BigDecimal("10.00"), 1);
  }

  private static RemoteSku remoteSku(
      Long skuId,
      List<Long> attributeIds,
      List<ItemAttribute> attributes,
      String price,
      int stock) {
    return new RemoteSku(skuId, attributeIds, attributes, new BigDecimal(price), stock);
  }

  private static ItemAttribute attr(String name, String value) {
    return new ItemAttribute(name, value);
  }

  private static ProductSkuDO skuRow(long id, String attrKey, String price, int stock) {
    ProductSkuDO row = new ProductSkuDO();
    row.setId(id);
    row.setProductId(PRODUCT_ID);
    row.setAttrKey(attrKey);
    row.setAttrValues("[" + attrKeyEntries(attrKey) + "]");
    row.setPrice(new BigDecimal(price));
    row.setStock(stock);
    row.setSort(0);
    return row;
  }

  private static String attrKeyEntries(String attrKey) {
    StringBuilder out = new StringBuilder();
    for (String pair : attrKey.split(";")) {
      String[] parts = pair.split(":", 2);
      if (!out.isEmpty()) {
        out.append(',');
      }
      out.append("{\"attrTitle\":\"")
          .append(parts[0])
          .append("\",\"attrValue\":\"")
          .append(parts[1])
          .append("\"}");
    }
    return out.toString();
  }

  private static RemoteItem remote(String name) {
    return new RemoteItem(
        SHOP_ID,
        "9001",
        name,
        new BigDecimal("20.00"),
        List.of("https://img.test/a.jpg"),
        true,
        5,
        List.of(),
        true,
        null);
  }

  private static KolItemDO copy() {
    KolItemDO copy = new KolItemDO();
    copy.setId(COPY_ITEM_ID);
    copy.setKolId(21L);
    copy.setShopId(4L);
    copy.setWeidianItemId("7001");
    return copy;
  }

  private static ProductSyncTaskItemDO source(String status, Long pushedRevision) {
    return item(1000L, "SOURCE", status, null, pushedRevision);
  }

  private static ProductSyncTaskItemDO copyItem(String status, Long pushedRevision) {
    return item(1001L, "COPY", status, COPY_ITEM_ID, pushedRevision);
  }

  private static ProductSyncTaskItemDO item(
      long id, String target, String status, Long kolItemId, Long pushedRevision) {
    ProductSyncTaskItemDO item = new ProductSyncTaskItemDO();
    item.setId(id);
    item.setPushedRevision(pushedRevision);
    item.setTaskId(TASK_ID);
    item.setProductId(PRODUCT_ID);
    item.setTargetType(target);
    item.setStatus(status);
    item.setShopId(kolItemId == null ? SHOP_ID : 4L);
    item.setWeidianItemId(kolItemId == null ? "9001" : "7001");
    item.setKolItemId(kolItemId);
    item.setKolId(kolItemId == null ? null : 21L);
    item.setAttempts(0);
    item.setNextAttemptAt(Instant.parse("2026-12-12T00:00:00Z"));
    item.setUpdateTime(Instant.parse("2026-12-12T00:00:00Z"));
    return item;
  }

  private static final class DirectExecutor extends AbstractExecutorService {
    @Override
    public void shutdown() {}

    @Override
    public List<Runnable> shutdownNow() {
      return List.of();
    }

    @Override
    public boolean isShutdown() {
      return false;
    }

    @Override
    public boolean isTerminated() {
      return false;
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) {
      return true;
    }

    @Override
    public void execute(Runnable command) {
      command.run();
    }
  }

  @Test
  void shouldPushToVerifiedBranch() {
    checkBranchSync(true);
  }

  @Test
  void shouldSkipUnverifiedBranch() {
    checkBranchSync(false);
  }

  private void checkBranchSync(boolean permitted) {
    when(kolItems.registryEnabled()).thenReturn(true);
    when(kolItems.verified(PRODUCT_ID, COPY_ITEM_ID)).thenReturn(permitted);
    var p = product();
    p.setName("edited title");
    p.setStock(501);
    p.setPrice(new BigDecimal("92.00"));
    when(products.selectById(PRODUCT_ID)).thenReturn(p);
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("pending", null), copyItem("pending", null)))
        .thenReturn(
            List.of(source("success", 5L), copyItem(permitted ? "success" : "skipped", 5L)));
    var sent =
        new java.util.HashMap<String, com.tcrm.admin.product.api.WeidianItemSyncApi.ItemValues>();
    org.mockito.Mockito.doAnswer(
            call -> {
              RemoteItem cur = call.getArgument(0);
              sent.put(cur.itemId(), call.getArgument(1));
              return null;
            })
        .when(weidian)
        .update(any(), any());
    when(weidian.probe(anyLong(), anyString()))
        .thenAnswer(
            call -> {
              String id = call.getArgument(1);
              var v = sent.get(id);
              return Optional.of(
                  new RemoteItem(
                      (long) call.getArgument(0),
                      id,
                      v == null ? "t169_系统名" : v.name(),
                      v == null ? new BigDecimal("20.00") : v.price(),
                      List.of("https://img.test/a.jpg"),
                      true,
                      v == null ? 5 : 501,
                      List.of(),
                      true,
                      null));
            });
    worker.processTask(TASK_ID, Set.of(TENANT_ID));
    assertThat(sent).hasSize(permitted ? 2 : 1).containsKey("9001");
    for (var v : sent.values()) {
      assertThat(v.name()).isEqualTo("edited title");
      assertThat(v.price()).isEqualByComparingTo("92.00");
    }
    verify(weidian, times(permitted ? 1 : 0)).probe(4L, "7001");
    verify(weidian).updateStock(SHOP_ID, "9001", 501);
    verify(weidian, times(permitted ? 1 : 0)).updateStock(4L, "7001", 501);
  }

  @Test
  void shouldSkipReassignedBranchBeforeProbing() {
    var reassigned = copy();
    reassigned.setKolId(22L);
    when(kolItems.selectById(COPY_ITEM_ID)).thenReturn(reassigned);
    when(items.listByTask(TASK_ID))
        .thenReturn(List.of(source("success", 5L), copyItem("pending", null)))
        .thenReturn(List.of(source("success", 5L), copyItem("skipped", null)));
    worker.processTask(TASK_ID, Set.of(TENANT_ID));
    verify(weidian, never()).probe(4L, "7001");
    verify(weidian, never()).update(any(), any());
  }
}
