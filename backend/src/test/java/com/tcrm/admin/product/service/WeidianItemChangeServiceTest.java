package com.tcrm.admin.product.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.tcrm.admin.product.api.ProductStatusChangedEvent;
import com.tcrm.admin.product.api.WeidianItemChangeApi.ChangeResult;
import com.tcrm.admin.product.api.WeidianItemChangeApi.ChangeResult.Status;
import com.tcrm.admin.product.api.WeidianItemSyncApi;
import com.tcrm.admin.product.api.WeidianItemSyncApi.DetailContent;
import com.tcrm.admin.product.api.WeidianItemSyncApi.RemoteItem;
import com.tcrm.admin.product.mapper.KolItemMapper;
import com.tcrm.admin.product.mapper.ProductMapper;
import com.tcrm.admin.product.mapper.ProductSkuMapper;
import com.tcrm.admin.product.mapper.ProductSyncStateMapper;
import com.tcrm.admin.product.mapper.ProductSyncTaskItemMapper;
import com.tcrm.admin.product.mapper.ProductSyncTaskMapper;
import com.tcrm.admin.product.mapper.WeidianChangeInboxMapper;
import com.tcrm.admin.product.model.KolItemDO;
import com.tcrm.admin.product.model.ProductDO;
import com.tcrm.admin.product.model.ProductSyncStateDO;
import com.tcrm.admin.product.model.ProductSyncTaskDO;
import com.tcrm.admin.product.model.ProductSyncTaskItemDO;
import com.tcrm.admin.product.model.ShopDO;
import com.tcrm.admin.product.model.WeidianChangeInboxRow;
import com.tcrm.admin.security.api.CurrentUserContext;
import com.tcrm.admin.shared.TestTransactions;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

/** The product side of the Weidian change flow (ADR-041 §5 steps 2-6, task 171). */
class WeidianItemChangeServiceTest {
  private static final long INBOX_ID = 41L;
  private static final long TENANT_ID = 1L;
  private static final long PRODUCT_ID = 7L;
  private static final long SHOP_ID = 3L;
  private static final String WEIDIAN_SHOP_ID = "100";
  private static final String ITEM_ID = "9001";
  private static final long TASK_ID = 500L;

  private final WeidianChangeInboxMapper inboxes = mock(WeidianChangeInboxMapper.class);
  private final ProductMapper products = mock(ProductMapper.class);
  private final ProductSkuMapper skus = mock(ProductSkuMapper.class);
  private final KolItemMapper kolItems = mock(KolItemMapper.class);
  private final ProductSyncStateMapper states = mock(ProductSyncStateMapper.class);
  private final ProductSyncTaskMapper tasks = mock(ProductSyncTaskMapper.class);
  private final ProductSyncTaskItemMapper taskItems = mock(ProductSyncTaskItemMapper.class);
  private final ShopService shops = mock(ShopService.class);
  private final WeidianItemSyncApi weidian = mock(WeidianItemSyncApi.class);
  private final ProductService productService = mock(ProductService.class);
  private final CurrentUserContext current = mock(CurrentUserContext.class);
  private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);

  private WeidianItemChangeService service;

  @BeforeAll
  static void initMybatisPlus() {
    var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
    TableInfoHelper.initTableInfo(assistant, ProductDO.class);
    TableInfoHelper.initTableInfo(assistant, ProductSyncStateDO.class);
    TableInfoHelper.initTableInfo(assistant, ProductSyncTaskDO.class);
    TableInfoHelper.initTableInfo(assistant, ProductSyncTaskItemDO.class);
    TableInfoHelper.initTableInfo(assistant, KolItemDO.class);
  }

  @BeforeEach
  void setUp() {
    ProductSyncTasks book = new ProductSyncTasks(tasks, taskItems, states, kolItems);
    ProductSyncService sync =
        new ProductSyncService(
            mock(ProductCodeGenerator.class),
            products,
            skus,
            states,
            tasks,
            taskItems,
            kolItems,
            book,
            shops,
            mock(com.tcrm.admin.product.api.WeidianItemCopyApi.class),
            weidian,
            productService,
            current,
            events,
            TestTransactions.template());
    service =
        new WeidianItemChangeService(
            inboxes, products, kolItems, states, shops, weidian, sync, book, productService);
    when(current.id()).thenReturn(99L);
    when(inboxes.selectById(INBOX_ID)).thenReturn(row(2));
    when(shops.findByWeidianId(WEIDIAN_SHOP_ID)).thenReturn(shop());
    when(products.selectOne(any())).thenReturn(product());
    when(products.selectById(PRODUCT_ID)).thenReturn(product());
    when(states.selectOne(any())).thenReturn(state(3, 3, baseline()));
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(state(3, 3, baseline()));
    when(tasks.selectOne(any())).thenReturn(null);
    when(skus.selectList(any())).thenReturn(List.of());
    when(kolItems.countCurrentByProduct(PRODUCT_ID)).thenReturn(1);
    when(kolItems.selectList(any())).thenReturn(List.of(copy()));
    when(products.update(isNull(), any())).thenReturn(1);
    when(states.updateById(any(ProductSyncStateDO.class))).thenReturn(1);
    when(states.update(isNull(), any())).thenReturn(1);
    when(tasks.insert(any(ProductSyncTaskDO.class)))
        .thenAnswer(
            invocation -> {
              invocation.getArgument(0, ProductSyncTaskDO.class).setId(TASK_ID);
              return 1;
            });
    when(taskItems.insert(any(ProductSyncTaskItemDO.class))).thenReturn(1);
  }

  @Test
  void queuesCopyOnlyTaskWhenOnlyTheDetailChanged() {
    RemoteItem remote = item("t171_商品", "20.00", 3, true, List.of());
    when(weidian.probe(SHOP_ID, ITEM_ID)).thenReturn(Optional.of(remote));
    var detail = List.of(new DetailContent(1, null, null, "new detail", null, 1));
    when(weidian.readDetail(remote)).thenReturn(Optional.of(detail));

    ChangeResult result = service.handle(INBOX_ID, TENANT_ID);

    assertThat(result.status()).isEqualTo(Status.DONE);
    verify(tasks)
        .recordUpdate(
            eq(TENANT_ID),
            eq(PRODUCT_ID),
            eq(4L),
            eq(ProductSyncTasks.DETAIL_CHANGE),
            eq("detail"),
            any(),
            any());
    verify(products, never()).update(isNull(), any());
    var captured = ArgumentCaptor.forClass(ProductSyncTaskDO.class);
    verify(tasks).insert(captured.capture());
    assertThat(captured.getValue().getTriggerType()).isEqualTo(ProductSyncTasks.DETAIL_CHANGE);
    assertThat(captured.getValue().getIncludeSource()).isFalse();
    var state = ArgumentCaptor.forClass(ProductSyncStateDO.class);
    verify(states).updateById(state.capture());
    assertThat(ProductSyncSnapshots.detail(state.getValue().getDetailSnapshot())).isEqualTo(detail);
  }

  @Test
  void shouldIgnoreAnAddition() {
    when(inboxes.selectById(INBOX_ID)).thenReturn(row(1));

    ChangeResult result = service.handle(INBOX_ID, TENANT_ID);

    assertThat(result.status()).isEqualTo(Status.IGNORED);
    assertThat(result.reason()).isEqualTo(WeidianItemChangeService.NOT_SUPPORTED_TYPE);
    verify(weidian, never()).probe(anyLong(), any());
  }

  @Test
  void shouldDeleteTheCrmRecordWhenWeidianConfirmsItIsMissing() {
    when(inboxes.selectById(INBOX_ID)).thenReturn(row(3));
    when(weidian.probe(SHOP_ID, ITEM_ID)).thenReturn(Optional.empty());

    assertThat(service.handle(INBOX_ID, TENANT_ID)).isEqualTo(ChangeResult.done(null));
    verify(productService).deleteFromWeidian(any(ProductDO.class));
    verify(tasks, never()).insert(any(ProductSyncTaskDO.class));
  }

  @Test
  void shouldKeepTheCrmRecordIfWeidianStillReturnsTheItemOrTheReadFails() {
    when(inboxes.selectById(INBOX_ID)).thenReturn(row(3));
    when(weidian.probe(SHOP_ID, ITEM_ID))
        .thenReturn(Optional.of(mock(RemoteItem.class)))
        .thenThrow(new IllegalStateException("temporary failure"));

    assertThat(service.handle(INBOX_ID, TENANT_ID).status()).isEqualTo(Status.IGNORED);
    assertThat(service.handle(INBOX_ID, TENANT_ID).status()).isEqualTo(Status.FAILED);
    verify(productService, never()).deleteFromWeidian(any());
  }

  @Test
  void shouldIgnoreAMessageWithoutAnEditType() {
    when(inboxes.selectById(INBOX_ID)).thenReturn(row(null));

    ChangeResult result = service.handle(INBOX_ID, TENANT_ID);

    assertThat(result.status()).isEqualTo(Status.IGNORED);
    assertThat(result.reason()).isEqualTo(WeidianItemChangeService.NOT_SUPPORTED_TYPE);
  }

  @Test
  void shouldIgnoreACopyEditedDirectlyInWeidian() {
    when(products.selectOne(any())).thenReturn(null);
    when(kolItems.findCurrentByShopItem(SHOP_ID, ITEM_ID)).thenReturn(copy());

    ChangeResult result = service.handle(INBOX_ID, TENANT_ID);

    assertThat(result.status()).isEqualTo(Status.IGNORED);
    assertThat(result.reason()).isEqualTo(WeidianItemChangeService.COPY_EDITED);
    verify(weidian, never()).probe(anyLong(), any());
  }

  @Test
  void shouldIgnoreAnItemThatIsNeitherSourceNorCopy() {
    when(products.selectOne(any())).thenReturn(null);

    ChangeResult result = service.handle(INBOX_ID, TENANT_ID);

    assertThat(result.status()).isEqualTo(Status.IGNORED);
    assertThat(result.reason()).isEqualTo(WeidianItemChangeService.UNKNOWN_ITEM);
  }

  @Test
  void shouldIgnoreASourceProductWithoutBaseline_andLeaveItUnchanged() {
    when(states.selectOne(any())).thenReturn(null);

    ChangeResult result = service.handle(INBOX_ID, TENANT_ID);

    assertThat(result.status()).isEqualTo(Status.IGNORED);
    assertThat(result.reason()).isEqualTo(WeidianItemChangeService.NOT_TRACKED);
    verify(products, never()).update(isNull(), any());
    verify(tasks, never()).insert(any(ProductSyncTaskDO.class));
    verify(weidian, never()).probe(anyLong(), any());
  }

  @Test
  void shouldIgnoreAStockOnlyChange_andCreateNoTask() {
    when(states.selectOne(any())).thenReturn(state(3, 3, baseline()));
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(state(3, 3, baseline()));
    when(weidian.probe(SHOP_ID, ITEM_ID))
        .thenReturn(Optional.of(item("t171_商品", "20.00", 4, true, List.of())));

    ChangeResult result = service.handle(INBOX_ID, TENANT_ID);

    assertThat(result.status()).isEqualTo(Status.IGNORED);
    assertThat(result.reason()).isEqualTo(WeidianItemChangeService.NO_RELEVANT_CHANGE);
    verify(products, never()).update(isNull(), any());
    verify(tasks, never()).insert(any(ProductSyncTaskDO.class));
  }

  @Test
  void shouldDeferWhileAnUnfinishedTaskExists() {
    ProductSyncTaskDO active = new ProductSyncTaskDO();
    active.setId(9L);
    active.setStatus(ProductSyncTasks.TASK_PENDING);
    when(tasks.selectOne(any())).thenReturn(active);

    ChangeResult result = service.handle(INBOX_ID, TENANT_ID);

    assertThat(result.status()).isEqualTo(Status.DEFERRED);
    verify(weidian, never()).probe(anyLong(), any());
  }

  @Test
  void shouldWriteTheReadValuesAndCreateACopyTask_whenTheSystemHasNoUnpushedChanges() {
    when(weidian.probe(SHOP_ID, ITEM_ID))
        .thenReturn(Optional.of(item("t171_微店新名称", "25.00", 4, false, List.of())));

    ChangeResult result = service.handle(INBOX_ID, TENANT_ID);

    assertThat(result.status()).isEqualTo(Status.DONE);
    assertThat(result.taskId()).isEqualTo(TASK_ID);
    ArgumentCaptor<Wrapper<ProductDO>> productUpdate = ArgumentCaptor.forClass(Wrapper.class);
    verify(products).update(isNull(), productUpdate.capture());
    @SuppressWarnings("unchecked")
    LambdaUpdateWrapper<ProductDO> update =
        (LambdaUpdateWrapper<ProductDO>) productUpdate.getValue();
    assertThat(update.getParamNameValuePairs().values()).contains("t171_微店新名称");
    ProductSyncTaskDO task = capturedTask();
    assertThat(task.getTriggerType()).isEqualTo(ProductSyncTasks.WEIDIAN_CHANGE);
    assertThat(task.getIncludeSource()).isFalse();
    assertThat(task.getTotalCount()).isEqualTo(1);
    ProductSyncTaskItemDO copy = capturedItem();
    assertThat(copy.getTargetType()).isEqualTo(ProductSyncTasks.COPY);
    verify(states).updateById(any(ProductSyncStateDO.class));
    verify(events).publishEvent(any(ProductStatusChangedEvent.class));
  }

  @Test
  void shouldCreateAConflictTask_whenTheSystemHasUnpushedChanges() {
    when(states.selectOne(any())).thenReturn(state(4, 3, baseline()));
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(state(4, 3, baseline()));
    when(weidian.probe(SHOP_ID, ITEM_ID))
        .thenReturn(Optional.of(item("t171_微店新名称", "20.00", 3, true, List.of())));

    ChangeResult result = service.handle(INBOX_ID, TENANT_ID);

    assertThat(result.status()).isEqualTo(Status.DONE);
    assertThat(result.taskId()).isEqualTo(TASK_ID);
    ProductSyncTaskDO task = capturedTask();
    assertThat(task.getStatus()).isEqualTo(ProductSyncTasks.TASK_CONFLICT);
    assertThat(task.getIncludeSource()).isTrue();
    assertThat(task.getTotalCount()).isEqualTo(1);
    ProductSyncTaskItemDO source = capturedItem();
    assertThat(source.getTargetType()).isEqualTo(ProductSyncTasks.SOURCE);
    assertThat(source.getRemoteSnapshot()).contains("t171_微店新名称");
    verify(products, never()).update(isNull(), any());
  }

  @Test
  void shouldIgnoreWhenAnotherWriterAlreadyAppliedTheSameRead() {
    ProductSyncStateDO moved =
        state(3, 3, baselineOf(item("t171_微店新名称", "25.00", 3, true, List.of())));
    when(states.selectOne(any())).thenReturn(state(3, 3, baseline()));
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(moved);
    when(weidian.probe(SHOP_ID, ITEM_ID))
        .thenReturn(Optional.of(item("t171_微店新名称", "25.00", 3, true, List.of())));

    ChangeResult result = service.handle(INBOX_ID, TENANT_ID);

    assertThat(result.status()).isEqualTo(Status.IGNORED);
    assertThat(result.reason()).isEqualTo(WeidianItemChangeService.NO_RELEVANT_CHANGE);
    verify(products, never()).update(isNull(), any());
  }

  @Test
  void shouldDeferWhenATaskAppearsWhileWeidianWasRead() {
    ProductSyncTaskDO active = new ProductSyncTaskDO();
    active.setId(9L);
    active.setStatus(ProductSyncTasks.TASK_PROCESSING);
    when(tasks.selectOne(any())).thenReturn(null, active);
    when(weidian.probe(SHOP_ID, ITEM_ID))
        .thenReturn(Optional.of(item("t171_微店新名称", "25.00", 3, true, List.of())));

    ChangeResult result = service.handle(INBOX_ID, TENANT_ID);

    assertThat(result.status()).isEqualTo(Status.DEFERRED);
    verify(products, never()).update(isNull(), any());
  }

  @Test
  void shouldFailTheRow_whenTheWeidianReadThrows() {
    when(weidian.probe(SHOP_ID, ITEM_ID)).thenThrow(new IllegalStateException("boom"));

    ChangeResult result = service.handle(INBOX_ID, TENANT_ID);

    assertThat(result.status()).isEqualTo(Status.FAILED);
    assertThat(result.error()).isEqualTo("boom");
    verify(tasks, never()).insert(any(ProductSyncTaskDO.class));
  }

  @Test
  void shouldIgnoreARowOfAnotherCompany() {
    when(inboxes.selectById(INBOX_ID)).thenReturn(row(2, 2L));

    ChangeResult result = service.handle(INBOX_ID, TENANT_ID);

    assertThat(result.status()).isEqualTo(Status.IGNORED);
    assertThat(result.reason()).isEqualTo(WeidianItemChangeService.UNKNOWN_ITEM);
  }

  private ProductSyncTaskDO capturedTask() {
    ArgumentCaptor<ProductSyncTaskDO> captured = ArgumentCaptor.forClass(ProductSyncTaskDO.class);
    verify(tasks).insert(captured.capture());
    return captured.getValue();
  }

  private ProductSyncTaskItemDO capturedItem() {
    ArgumentCaptor<ProductSyncTaskItemDO> captured =
        ArgumentCaptor.forClass(ProductSyncTaskItemDO.class);
    verify(taskItems).insert(captured.capture());
    return captured.getValue();
  }

  private static WeidianChangeInboxRow row(Integer changeType) {
    return row(changeType, TENANT_ID);
  }

  private static WeidianChangeInboxRow row(Integer changeType, long tenantId) {
    WeidianChangeInboxRow row = new WeidianChangeInboxRow();
    row.setId(INBOX_ID);
    row.setTenantId(tenantId);
    row.setWeidianShopId(WEIDIAN_SHOP_ID);
    row.setItemId(ITEM_ID);
    row.setChangeType(changeType);
    return row;
  }

  private static ShopDO shop() {
    ShopDO shop = new ShopDO();
    shop.setId(SHOP_ID);
    shop.setWeidianShopId(WEIDIAN_SHOP_ID);
    shop.setStatus(1);
    return shop;
  }

  private static ProductDO product() {
    ProductDO product = new ProductDO();
    product.setId(PRODUCT_ID);
    product.setTenantId(TENANT_ID);
    product.setShopId(SHOP_ID);
    product.setWeidianItemId(ITEM_ID);
    product.setName("t171_商品");
    product.setPrice(new BigDecimal("20.00"));
    product.setStock(3);
    product.setStatus(1);
    product.setImageUrl("https://img.test/a.jpg");
    return product;
  }

  private static KolItemDO copy() {
    KolItemDO copy = new KolItemDO();
    copy.setId(11L);
    copy.setKolId(21L);
    copy.setProductId(PRODUCT_ID);
    copy.setShopId(4L);
    copy.setWeidianItemId("7001");
    return copy;
  }

  private static ProductSyncStateDO state(long revision, long sourceSynced, String baseline) {
    ProductSyncStateDO state = new ProductSyncStateDO();
    state.setId(9L);
    state.setTenantId(TENANT_ID);
    state.setProductId(PRODUCT_ID);
    state.setRevision(revision);
    state.setSourceSyncedRevision(sourceSynced);
    state.setCopySyncedRevision(3L);
    state.setRemoteSnapshot(baseline);
    state.setSyncStatus(ProductSyncTasks.SYNCED);
    state.setCopyTotal(1);
    state.setCopyFailed(0);
    return state;
  }

  private static String baseline() {
    return baselineOf(item("t171_商品", "20.00", 3, true, List.of()));
  }

  private static String baselineOf(RemoteItem item) {
    return ProductSyncSnapshots.of(item, List.of());
  }

  private static RemoteItem item(
      String name, String price, Integer stock, boolean onSale, List<String> images) {
    return new RemoteItem(
        SHOP_ID,
        ITEM_ID,
        name,
        new BigDecimal(price),
        images,
        onSale,
        stock,
        List.of(),
        true,
        null);
  }
}
