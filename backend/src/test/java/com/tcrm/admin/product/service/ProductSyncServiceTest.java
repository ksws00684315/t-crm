package com.tcrm.admin.product.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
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
import com.tcrm.admin.product.api.WeidianItemCopyApi;
import com.tcrm.admin.product.api.WeidianItemSyncApi;
import com.tcrm.admin.product.api.WeidianItemSyncApi.ItemAttribute;
import com.tcrm.admin.product.api.WeidianItemSyncApi.RemoteItem;
import com.tcrm.admin.product.api.WeidianItemSyncApi.RemoteSku;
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
import com.tcrm.admin.product.model.ShopDO;
import com.tcrm.admin.security.api.CurrentUserContext;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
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

/** Refresh from Weidian (ADR-041 §7): what is written, what is kept, and which failures surface. */
class ProductSyncServiceTest {
  private static final long PRODUCT_ID = 7L;
  private static final long SHOP_ID = 3L;
  private static final long TENANT_ID = 1L;
  private static final long ACTOR = 99L;

  private final ProductMapper products = mock(ProductMapper.class);
  private final ProductSkuMapper skus = mock(ProductSkuMapper.class);
  private final ProductSyncStateMapper states = mock(ProductSyncStateMapper.class);
  private final ProductSyncTaskMapper tasks = mock(ProductSyncTaskMapper.class);
  private final ProductSyncTaskItemMapper taskItems = mock(ProductSyncTaskItemMapper.class);
  private final KolItemMapper kolItems = mock(KolItemMapper.class);
  private final ShopService shops = mock(ShopService.class);
  private final WeidianItemCopyApi copies = mock(WeidianItemCopyApi.class);
  private final WeidianItemSyncApi weidian = mock(WeidianItemSyncApi.class);
  private final ProductService productService = mock(ProductService.class);
  private final CurrentUserContext current = mock(CurrentUserContext.class);
  private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);

  private ProductSyncService sync;

  @BeforeAll
  static void initMybatisPlus() {
    var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
    TableInfoHelper.initTableInfo(assistant, ProductDO.class);
    TableInfoHelper.initTableInfo(assistant, ProductSkuDO.class);
    TableInfoHelper.initTableInfo(assistant, ProductSyncStateDO.class);
  }

  @BeforeEach
  void setUp() {
    ProductSyncTasks book = new ProductSyncTasks(tasks, taskItems, states, kolItems);
    sync =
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
            copies,
            weidian,
            productService,
            current,
            events,
            TestTransactions.template());
    when(products.selectById(PRODUCT_ID)).thenReturn(product());
    when(shops.requireEnabled(Long.valueOf(SHOP_ID))).thenReturn(new ShopDO());
    when(copies.isShopAuthorized(SHOP_ID)).thenReturn(true);
    when(current.id()).thenReturn(ACTOR);
    when(skus.selectList(any())).thenReturn(List.of());
    when(states.selectOne(any())).thenReturn(null);
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(null);
    when(tasks.insert(any(ProductSyncTaskDO.class)))
        .thenAnswer(
            invocation -> {
              invocation.getArgument(0, ProductSyncTaskDO.class).setId(500L);
              return 1;
            });
    when(kolItems.countCurrentByProduct(PRODUCT_ID)).thenReturn(0);
    when(weidian.probe(SHOP_ID, "9001")).thenReturn(Optional.of(remoteItem(null, List.of())));
  }

  @Test
  void retriesOnlyFailedCurrentCopiesEvenAfterRevisionChanges() {
    var state = new ProductSyncStateDO();
    state.setRemoteSnapshot("{}");
    state.setRevision(5L);
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(state);
    var task = new ProductSyncTaskDO();
    task.setProductId(PRODUCT_ID);
    task.setBasedOnRevision(4L);
    task.setStatus("partial_failed");
    when(tasks.selectById(9L)).thenReturn(task);
    var rows = new java.util.ArrayList<ProductSyncTaskItemDO>();
    var targets = new java.util.ArrayList<KolItemDO>();
    for (String status : List.of("success", "failed", "skipped", "failed")) {
      var row = new ProductSyncTaskItemDO();
      row.setTargetType(ProductSyncTasks.COPY);
      row.setStatus(status);
      row.setKolItemId(rows.size() + 1L);
      rows.add(row);
      var copy = new KolItemDO();
      copy.setId(row.getKolItemId());
      targets.add(copy);
    }
    when(taskItems.listByTask(9L)).thenReturn(rows);
    when(kolItems.selectList(any())).thenReturn(targets.subList(0, 3));

    sync.retryFailedCopies(9L);

    var inserted = ArgumentCaptor.forClass(ProductSyncTaskItemDO.class);
    verify(taskItems).insert(inserted.capture());
    assertThat(inserted.getValue().getKolItemId()).isEqualTo(2L);
  }

  @Test
  void incompleteReadPreservesRowsAndBlocksEditingWithoutCreatingCopyTasks() {
    var bad = new RemoteSku(1L, List.of(2L), List.of(), BigDecimal.TEN, 3);
    var remote =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t1217_partial",
            BigDecimal.TEN,
            List.of(),
            true,
            1,
            List.of(bad),
            true,
            null);
    when(weidian.probe(SHOP_ID, "9001")).thenReturn(Optional.of(remote));
    when(kolItems.countCurrentByProduct(PRODUCT_ID)).thenReturn(2);
    sync.refresh(PRODUCT_ID);
    var saved = ArgumentCaptor.forClass(ProductSyncStateDO.class);
    verify(states).insert(saved.capture());
    var state = saved.getValue();
    assertThat(state.getSyncStatus()).isEqualTo(ProductSyncTasks.FAILED);
    assertThat(state.getLastError())
        .isEqualTo(WeidianItemSyncApi.ATTRIBUTE_READ_ANOMALY)
        .contains("attrList", "重新保存型号")
        .doesNotContainIgnoringCase("token")
        .doesNotContainIgnoringCase("secret");
    assertThat(state.getLastError().length()).isLessThanOrEqualTo(500);
    assertThat(ProductSyncSnapshots.incompleteModels(state.getRemoteSnapshot())).isTrue();
    verify(tasks, never()).insert(any(ProductSyncTaskDO.class));
    when(states.selectOne(any())).thenReturn(state);
    var local =
        new ProductService(
            products,
            mock(com.tcrm.admin.product.mapper.ShopMapper.class),
            kolItems,
            skus,
            states,
            mock(ProductCodeGenerator.class),
            current,
            events,
            mock(com.tcrm.admin.product.api.ProductInventoryApi.class));
    var stored = local.get(PRODUCT_ID);
    assertThat(stored.remoteLoaded()).isFalse();
    assertThat(stored.modelCount()).isOne();
    assertThat(stored.totalStock()).isEqualTo(3L);
  }

  @Test
  void distinguishesOldPlaceholderZeroFromVerifiedEmptyStock() {
    assertThat(ProductSyncSnapshots.incompleteModels("{\"stock\":0,\"skus\":[]}")).isTrue();
    var item =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t1217_zero",
            BigDecimal.TEN,
            List.of(),
            false,
            0,
            List.of(),
            true,
            null);
    assertThat(ProductSyncSnapshots.incompleteModels(ProductSyncSnapshots.of(item, List.of())))
        .isFalse();
  }

  @Test
  void shouldWriteStockAndBaseline_whenNoModelRefreshHasNoSkusField() {
    when(weidian.probe(SHOP_ID, "9001")).thenReturn(Optional.of(remoteItem("t184_无型号", null)));

    sync.refresh(PRODUCT_ID);

    LambdaUpdateWrapper<ProductDO> update = capturedProductUpdate();
    assertThat(update.getSqlSet()).contains("stock=");
    assertThat(update.getParamNameValuePairs().values()).contains(7);
    ProductSyncStateDO state = savedState();
    assertThat(state.getRemoteSnapshot()).contains("\"skusAbsent\":true", "\"stock\":7");
    assertThat(state.getSyncStatus()).isEqualTo(ProductSyncTasks.SYNCED);
    assertThat(state.getLastError()).isNull();
    verify(skus, never()).insert(any(ProductSkuDO.class));
    verify(skus, never()).deleteById(anyLong());
  }

  @Test
  void shouldNotWriteStock_whenNoModelRefreshHasNoSkusFieldAndNoStock() {
    RemoteItem remote =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t184_无型号缺库存",
            new BigDecimal("20.00"),
            List.of("https://img.test/a.jpg"),
            true,
            null,
            null,
            true,
            null);
    when(weidian.probe(SHOP_ID, "9001")).thenReturn(Optional.of(remote));

    sync.refresh(PRODUCT_ID);

    assertThat(capturedProductUpdate().getSqlSet()).doesNotContain("stock=");
    ProductSyncStateDO state = savedState();
    assertThat(state.getRemoteSnapshot())
        .contains("\"skusAbsent\":true")
        .doesNotContain("\"stock\"");
    assertThat(state.getSyncStatus()).isEqualTo(ProductSyncTasks.SYNCED);
  }

  @Test
  void shouldLogStockWithoutSkus_whenNoModelRefreshStockChanges() {
    RemoteItem baselineItem =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t184_无型号",
            new BigDecimal("20.00"),
            List.of("https://img.test/a.jpg"),
            true,
            5,
            null,
            true,
            null);
    RemoteItem remote = remoteItem("t184_无型号", null);
    ProductDO product = product();
    product.setStock(5);
    ProductDO updated = product();
    updated.setStock(7);
    when(products.selectById(PRODUCT_ID)).thenReturn(product, product, updated);
    ProductSyncStateDO existing = new ProductSyncStateDO();
    existing.setId(31L);
    existing.setRevision(1L);
    existing.setSourceSyncedRevision(1L);
    existing.setCopySyncedRevision(1L);
    existing.setSyncStatus(ProductSyncTasks.SYNCED);
    existing.setRemoteSnapshot(ProductSyncSnapshots.of(baselineItem, List.of()));
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(existing);
    when(states.selectOne(any())).thenReturn(existing);
    when(weidian.probe(SHOP_ID, "9001")).thenReturn(Optional.of(remote));

    sync.refresh(PRODUCT_ID);

    LambdaUpdateWrapper<ProductDO> update = capturedProductUpdate();
    assertThat(update.getSqlSet()).contains("stock=");
    assertThat(update.getParamNameValuePairs().values()).contains(7);
    ArgumentCaptor<String> values = ArgumentCaptor.forClass(String.class);
    verify(tasks)
        .recordUpdate(
            eq(TENANT_ID),
            eq(PRODUCT_ID),
            eq(2L),
            eq(ProductSyncTasks.REFRESH),
            eq("stock"),
            any(),
            values.capture());
    assertThat(values.getValue()).contains("\"stock\":5", "\"stock\":7");
    ArgumentCaptor<ProductSyncStateDO> saved = ArgumentCaptor.forClass(ProductSyncStateDO.class);
    verify(states).updateById(saved.capture());
    assertThat(saved.getValue().getRemoteSnapshot()).contains("\"stock\":7");
    assertThat(saved.getValue().getSyncStatus()).isEqualTo(ProductSyncTasks.SYNCED);
  }

  @Test
  void marksANoModelRefreshSynced_whenTheReadHasNoSkusField() {
    when(weidian.probe(SHOP_ID, "9001")).thenReturn(Optional.of(remoteItem("t1217_无型号", null)));

    sync.refresh(PRODUCT_ID);

    ProductSyncStateDO state = savedState();
    assertThat(state.getSyncStatus()).isEqualTo(ProductSyncTasks.SYNCED);
    assertThat(state.getLastError()).isNull();
    assertThat(state.getRemoteSnapshot()).contains("\"skusAbsent\":true");
    assertThat(ProductSyncSnapshots.incompleteModels(state.getRemoteSnapshot())).isFalse();
    verify(tasks, never()).insert(any(ProductSyncTaskDO.class));
  }

  @Test
  void recordsAnActionableFailure_whenTheFirstReadHasModelsWithoutAttrList() {
    when(weidian.probe(SHOP_ID, "9001")).thenReturn(Optional.of(incompleteRemote()));

    sync.refresh(PRODUCT_ID);

    ProductSyncStateDO state = savedState();
    assertThat(state.getSyncStatus()).isEqualTo(ProductSyncTasks.FAILED);
    assertThat(state.getLastError())
        .isEqualTo(WeidianItemSyncApi.ATTRIBUTE_READ_ANOMALY)
        .contains("attrList", "重新保存型号", "从微店刷新")
        .doesNotContainIgnoringCase("token")
        .doesNotContainIgnoringCase("secret");
    assertThat(state.getLastError().length()).isLessThanOrEqualTo(500);
    assertThat(ProductSyncSnapshots.incompleteModels(state.getRemoteSnapshot())).isTrue();
    assertThat(state.getRemoteSnapshot()).contains("\"readCount\":24", "\"readStock\":120");
    verify(tasks, never()).insert(any(ProductSyncTaskDO.class));
  }

  @Test
  void addsSellerItemWithBaseline() {
    addSellerItem(false, false);
    verify(products, never()).registerMother(any(), any(), any());
  }

  @Test
  void registersNewMotherDuringImport() {
    addSellerItem(true, false);
    verify(products).registerMother(1L, SHOP_ID, "9001");
  }

  @Test
  void importsPreviouslyRegisteredMotherWithoutDuplicateRegistration() {
    addSellerItem(true, true);
    verify(products, never()).registerMother(any(), any(), any());
  }

  @Test
  void rejectsNonSourceShopBeforeReadingWeidianWhenManaged() {
    when(products.registryEnabled()).thenReturn(true);
    assertThatThrownBy(() -> sync.addSource(SHOP_ID, "9001")).isInstanceOf(BusinessException.class);
    verify(weidian, never()).probe(SHOP_ID, "9001");
    verify(products, never()).registerMother(any(), any(), any());
  }

  private void addSellerItem(boolean managed, boolean registered) {
    ShopDO source = new ShopDO();
    source.setSource(true);
    source.setTenantId(1L);
    when(shops.requireEnabled(Long.valueOf(SHOP_ID))).thenReturn(source);
    when(products.registryEnabled()).thenReturn(managed);
    when(products.listedMother(SHOP_ID, "9001")).thenReturn(registered);
    when(products.findDeletedShopItemId(SHOP_ID, "9001")).thenReturn(null);
    var remote =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t1217_hat",
            BigDecimal.TEN,
            List.of(),
            false,
            7,
            List.of(),
            true,
            null);
    when(weidian.probe(SHOP_ID, "9001")).thenReturn(Optional.of(remote));
    when(products.insert(any(ProductDO.class)))
        .thenAnswer(
            call -> {
              ProductDO added = call.getArgument(0);
              added.setId(PRODUCT_ID);
              assertThat(added.getStatus()).isZero();
              return 1;
            });
    assertThat(sync.addSource(SHOP_ID, "9001")).isEqualTo(PRODUCT_ID);
    verify(states).insert(any(ProductSyncStateDO.class));
  }

  @Test
  void refusesDuplicateAndExclusiveItems() {
    when(products.findDeletedShopItemId(SHOP_ID, "9002")).thenReturn(null);
    when(products.existsAliveShopItem(SHOP_ID, "9001")).thenReturn(true);
    when(kolItems.existsCurrentShopItem(SHOP_ID, "9002")).thenReturn(true);
    assertThatThrownBy(() -> sync.addSource(SHOP_ID, "9001")).isInstanceOf(BusinessException.class);
    assertThatThrownBy(() -> sync.addSource(SHOP_ID, "9002")).isInstanceOf(BusinessException.class);
    verify(products, never()).insert(any(ProductDO.class));
  }

  @Test
  void shouldWriteNoSkuItemAndCreateBaseline_whenRefreshed() {
    RemoteItem remote =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t168_新名称",
            new BigDecimal("20.00"),
            List.of("https://img.test/a.jpg", "https://img.test/b.jpg"),
            false,
            7,
            List.of(),
            true,
            null);
    when(weidian.probe(SHOP_ID, "9001")).thenReturn(Optional.of(remote));

    sync.refresh(PRODUCT_ID);

    LambdaUpdateWrapper<ProductDO> update = capturedProductUpdate();
    assertThat(update.getSqlSet())
        .contains("name=", "images=", "image_url=", "price=", "status=", "stock=");
    assertThat(update.getParamNameValuePairs().values())
        .contains(
            "t168_新名称",
            "[\"https://img.test/a.jpg\",\"https://img.test/b.jpg\"]",
            "https://img.test/a.jpg",
            new BigDecimal("20.00"),
            0,
            7);
    ArgumentCaptor<ProductSyncStateDO> state = ArgumentCaptor.forClass(ProductSyncStateDO.class);
    verify(states).insert(state.capture());
    assertThat(state.getValue().getRevision()).isEqualTo(1L);
    assertThat(state.getValue().getSourceSyncedRevision()).isEqualTo(1L);
    assertThat(state.getValue().getCopySyncedRevision()).isEqualTo(1L);
    assertThat(state.getValue().getSyncStatus()).isEqualTo(ProductSyncTasks.SYNCED);
    assertThat(state.getValue().getLastSyncedAt()).isNotNull();
    assertThat(state.getValue().getRemoteSnapshot())
        .contains("\"name\":\"t168_新名称\"")
        .contains("\"price\":\"20.00\"")
        .contains("\"stock\":7")
        .contains("\"status\":0")
        .contains("\"skus\":[]")
        .contains("\"incompleteModels\":false");
    verify(events).publishEvent(any(ProductStatusChangedEvent.class));
    verify(skus, never()).deleteById(anyLong());
  }

  @Test
  void shouldInsertSkuRows_whenTheReadHasModelsAndTheSystemHasNone() {
    RemoteItem remote =
        remoteItem("t184_首次带型号", List.of(sku("9001", 20, 3, attr("颜色", "红色"), attr("尺寸", "S"))));
    when(weidian.probe(SHOP_ID, "9001")).thenReturn(Optional.of(remote));

    sync.refresh(PRODUCT_ID);

    ArgumentCaptor<ProductSkuDO> inserted = ArgumentCaptor.forClass(ProductSkuDO.class);
    verify(skus).insert(inserted.capture());
    assertThat(inserted.getValue().getAttrKey()).isEqualTo("尺寸:S;颜色:红色");
    assertThat(inserted.getValue().getPrice()).isEqualByComparingTo("20.00");
    assertThat(inserted.getValue().getStock()).isEqualTo(3);
    assertThat(snapshotJson())
        .contains("\"incompleteModels\":false", "\"attrKey\":\"尺寸:S;颜色:红色\"")
        .doesNotContain("\"stock\":7", "\"skusAbsent\"");
  }

  @Test
  void shouldClearStockAndReplaceSkus_whenItemHasSkusAndNoItemPrice() {
    RemoteItem remote =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t168_带型号商品",
            null,
            List.of("https://img.test/a.jpg"),
            true,
            null,
            List.of(
                sku("9001", 20, 3, attr("颜色", "红色"), attr("尺寸", "S")),
                sku("9002", 25, 4, attr("颜色", "蓝色"), attr("尺寸", "M"))),
            true,
            null);
    when(weidian.probe(SHOP_ID, "9001")).thenReturn(Optional.of(remote));
    ProductSkuDO kept = existingSku(11L, "尺寸:S;颜色:红色");
    ProductSkuDO stale = existingSku(12L, "尺寸:L");
    when(skus.selectList(any())).thenReturn(List.of(kept, stale));

    sync.refresh(PRODUCT_ID);

    LambdaUpdateWrapper<ProductDO> update = capturedProductUpdate();
    assertThat(update.getSqlSet()).contains("stock=");
    assertThat(update.getParamNameValuePairs().values()).contains(new BigDecimal("20"));
    ArgumentCaptor<ProductSkuDO> updated = ArgumentCaptor.forClass(ProductSkuDO.class);
    verify(skus).updateById(updated.capture());
    assertThat(updated.getValue().getId()).isEqualTo(11L);
    assertThat(updated.getValue().getPrice()).isEqualByComparingTo("20.00");
    assertThat(updated.getValue().getStock()).isEqualTo(3);
    assertThat(updated.getValue().getSort()).isZero();
    ArgumentCaptor<ProductSkuDO> inserted = ArgumentCaptor.forClass(ProductSkuDO.class);
    verify(skus).insert(inserted.capture());
    assertThat(inserted.getValue().getAttrKey()).isEqualTo("尺寸:M;颜色:蓝色");
    assertThat(inserted.getValue().getPrice()).isEqualByComparingTo("25.00");
    assertThat(inserted.getValue().getSort()).isEqualTo(1);
    verify(skus).deleteById(12L);
    ArgumentCaptor<ProductSyncStateDO> state = ArgumentCaptor.forClass(ProductSyncStateDO.class);
    verify(states).insert(state.capture());
    assertThat(state.getValue().getRemoteSnapshot())
        .contains("\"price\":\"20.00\"")
        .contains("\"attrKey\":\"尺寸:S;颜色:红色\"");
    verify(events, never()).publishEvent(any(ProductStatusChangedEvent.class));
  }

  @Test
  void shouldKeepExistingSkuRow_whenReadSkuHasNoPrice() {
    RemoteItem remote =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t168_带型号商品",
            new BigDecimal("20.00"),
            List.of("https://img.test/a.jpg"),
            true,
            null,
            List.of(new RemoteSku(9001L, List.of(101L), List.of(attr("颜色", "红色")), null, null)),
            true,
            null);
    when(weidian.probe(SHOP_ID, "9001")).thenReturn(Optional.of(remote));
    when(skus.selectList(any())).thenReturn(List.of(existingSku(11L, "颜色:红色")));

    sync.refresh(PRODUCT_ID);

    verify(skus, never()).insert(any(ProductSkuDO.class));
    verify(skus, never()).deleteById(anyLong());
    verify(skus, never()).updateById(any(ProductSkuDO.class));
    // The baseline records the kept row's effective values, not the unread ones.
    String snapshot = snapshotJson();
    assertThat(snapshot).contains("\"attrKey\":\"颜色:红色\"", "\"price\":\"10.00\"", "\"stock\":1");
  }

  @Test
  void shouldKeepSkuRows_whenReadSkuAttributesAreIncomplete() {
    // Weidian returned two attribute ids but only one resolved name/value (ADR-041 §9 row 3):
    // the combination cannot be keyed, so nothing may be written or deleted.
    RemoteItem remote =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t168_带型号商品",
            new BigDecimal("20.00"),
            List.of("https://img.test/a.jpg"),
            true,
            null,
            List.of(
                new RemoteSku(
                    9001L,
                    List.of(101L, 201L),
                    List.of(attr("颜色", "红色")),
                    new BigDecimal("20.00"),
                    3)),
            true,
            null);
    when(weidian.probe(SHOP_ID, "9001")).thenReturn(Optional.of(remote));
    when(skus.selectList(any()))
        .thenReturn(List.of(existingSku(11L, "尺寸:S;颜色:红色"), existingSku(12L, "尺寸:L")));

    sync.refresh(PRODUCT_ID);

    verify(skus, never()).insert(any(ProductSkuDO.class));
    verify(skus, never()).updateById(any(ProductSkuDO.class));
    verify(skus, never()).deleteById(anyLong());
    assertThat(snapshotJson()).doesNotContain("\"skus\"");
  }

  @Test
  void shouldKeepSkuRows_whenSameAttributeCountButABlankValue() {
    // Two attributes for two ids, but one value is a blank string: the key would silently drop it
    // and match a shorter key, so the combination is not storable (ADR-041 §9 row 3). Without the
    // blank check the complete key 颜色:红色 would insert and the existing row would be deleted.
    RemoteItem remote =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t168_带型号商品",
            new BigDecimal("20.00"),
            List.of("https://img.test/a.jpg"),
            true,
            null,
            List.of(
                new RemoteSku(
                    9001L,
                    List.of(101L, 201L),
                    List.of(attr("颜色", "红色"), attr("尺寸", " ")),
                    new BigDecimal("20.00"),
                    3)),
            true,
            null);
    when(weidian.probe(SHOP_ID, "9001")).thenReturn(Optional.of(remote));
    when(skus.selectList(any())).thenReturn(List.of(existingSku(11L, "尺寸:S;颜色:红色")));

    sync.refresh(PRODUCT_ID);

    verify(skus, never()).insert(any(ProductSkuDO.class));
    verify(skus, never()).updateById(any(ProductSkuDO.class));
    verify(skus, never()).deleteById(anyLong());
    assertThat(snapshotJson()).doesNotContain("\"skus\"");
  }

  @Test
  void shouldKeepSkuRows_whenSameAttributeCountButANullValue() {
    RemoteItem remote =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t168_带型号商品",
            new BigDecimal("20.00"),
            List.of("https://img.test/a.jpg"),
            true,
            null,
            List.of(
                new RemoteSku(
                    9001L,
                    List.of(101L, 201L),
                    List.of(attr("颜色", "红色"), attr("尺寸", null)),
                    new BigDecimal("20.00"),
                    3)),
            true,
            null);
    when(weidian.probe(SHOP_ID, "9001")).thenReturn(Optional.of(remote));
    when(skus.selectList(any())).thenReturn(List.of(existingSku(11L, "尺寸:S;颜色:红色")));

    sync.refresh(PRODUCT_ID);

    verify(skus, never()).insert(any(ProductSkuDO.class));
    verify(skus, never()).updateById(any(ProductSkuDO.class));
    verify(skus, never()).deleteById(anyLong());
    assertThat(snapshotJson()).doesNotContain("\"skus\"");
  }

  @Test
  void shouldNotWriteOrDeleteSkus_whenSkuListWasNotRead() {
    // The port returns null when Weidian did not return the SKU list: that is not "no SKUs".
    when(weidian.probe(SHOP_ID, "9001")).thenReturn(Optional.of(remoteItem("t168_带型号商品", null)));
    when(skus.selectList(any())).thenReturn(List.of(existingSku(11L, "尺寸:S;颜色:红色")));

    sync.refresh(PRODUCT_ID);

    verify(skus, never()).insert(any(ProductSkuDO.class));
    verify(skus, never()).updateById(any(ProductSkuDO.class));
    verify(skus, never()).deleteById(anyLong());
    ArgumentCaptor<ProductSyncStateDO> state = ArgumentCaptor.forClass(ProductSyncStateDO.class);
    verify(states).insert(state.capture());
    String snapshot = state.getValue().getRemoteSnapshot();
    assertThat(snapshot).contains("\"incompleteModels\":true");
    assertThat(snapshot).doesNotContain("\"skus\"");
    // A field Weidian did not return is not part of the baseline (ADR-041 §9 row 3).
    assertThat(snapshot).doesNotContain("\"stock\"");
    assertThat(capturedProductUpdate().getSqlSet()).doesNotContain("stock=");
    assertThat(state.getValue().getSyncStatus()).isEqualTo(ProductSyncTasks.FAILED);
  }

  @Test
  void shouldDeleteSkuRows_whenTheItemHasNoSkus() {
    // An empty array is an explicit "this item has no SKUs": the rows are replaced with nothing.
    when(weidian.probe(SHOP_ID, "9001"))
        .thenReturn(Optional.of(remoteItem("t168_无型号商品", List.of())));
    when(skus.selectList(any()))
        .thenReturn(List.of(existingSku(11L, "尺寸:S;颜色:红色"), existingSku(12L, "尺寸:L")));

    sync.refresh(PRODUCT_ID);

    verify(skus, never()).insert(any(ProductSkuDO.class));
    verify(skus, never()).updateById(any(ProductSkuDO.class));
    verify(skus).deleteById(11L);
    verify(skus).deleteById(12L);
    LambdaUpdateWrapper<ProductDO> update = capturedProductUpdate();
    assertThat(update.getSqlSet()).contains("stock=");
    assertThat(update.getParamNameValuePairs().values()).contains(7);
    assertThat(snapshotJson()).contains("\"incompleteModels\":false", "\"skus\":[]", "\"stock\":7");
  }

  @Test
  void shouldStartCopySyncedRevisionAtZero_whenTheFirstRefreshHasCopiesAndChanges() {
    RemoteItem remote =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t168_新名称",
            new BigDecimal("20.00"),
            List.of("https://img.test/a.jpg"),
            true,
            7,
            List.of(),
            true,
            null);
    when(weidian.probe(SHOP_ID, "9001")).thenReturn(Optional.of(remote));
    when(kolItems.countCurrentByProduct(PRODUCT_ID)).thenReturn(1);
    var copy = new KolItemDO();
    copy.setId(77L);
    when(kolItems.selectList(any())).thenReturn(List.of(copy));

    sync.refresh(PRODUCT_ID);

    ArgumentCaptor<ProductSyncStateDO> state = ArgumentCaptor.forClass(ProductSyncStateDO.class);
    verify(states).insert(state.capture());
    assertThat(state.getValue().getCopySyncedRevision()).isZero();
    assertThat(state.getValue().getSyncStatus()).isEqualTo(ProductSyncTasks.PENDING);
    verify(tasks).insert(any(ProductSyncTaskDO.class));
  }

  @Test
  void shouldIncrementRevision_whenRefreshedAgain() {
    ProductSyncStateDO state = new ProductSyncStateDO();
    state.setId(31L);
    state.setRevision(4L);
    state.setSourceSyncedRevision(4L);
    state.setCopySyncedRevision(4L);
    state.setCopyFailed(3);
    state.setSyncStatus(ProductSyncTasks.SYNCED);
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(state);

    sync.refresh(PRODUCT_ID);

    verify(states, never()).insert(any(ProductSyncStateDO.class));
    ArgumentCaptor<ProductSyncStateDO> updated = ArgumentCaptor.forClass(ProductSyncStateDO.class);
    verify(states).updateById(updated.capture());
    assertThat(updated.getValue().getRevision()).isEqualTo(5L);
    assertThat(updated.getValue().getSourceSyncedRevision()).isEqualTo(5L);
    assertThat(updated.getValue().getCopySyncedRevision()).isEqualTo(5L);
    assertThat(updated.getValue().getCopyTotal()).isZero();
    assertThat(updated.getValue().getCopyFailed()).isZero();
  }

  @Test
  void shouldReuseTheBaselineAttrList_whenTheRefreshReadOmitsIt() {
    String attrList =
        "[{\"attrTitle\":\"颜色\",\"attrValues\":[{\"attrId\":101,\"attrValue\":\"红色\"}]}]";
    RemoteSku red =
        new RemoteSku(
            9001L,
            List.of(101L),
            List.of(new ItemAttribute("颜色", "红色")),
            new BigDecimal("20.00"),
            3);
    RemoteItem read =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t168_带属性列表",
            new BigDecimal("20.00"),
            List.of("https://img.test/a.jpg"),
            true,
            null,
            List.of(red),
            true,
            null,
            attrList);
    ProductSyncStateDO state = new ProductSyncStateDO();
    state.setId(31L);
    state.setRevision(4L);
    state.setSourceSyncedRevision(4L);
    state.setCopySyncedRevision(4L);
    state.setSyncStatus(ProductSyncTasks.SYNCED);
    state.setRemoteSnapshot(ProductSyncSnapshots.of(read, List.of()));
    when(states.selectOne(any())).thenReturn(state);
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(state);
    ArgumentCaptor<String> known = ArgumentCaptor.forClass(String.class);
    when(weidian.probe(eq(SHOP_ID), eq("9001"), known.capture())).thenReturn(Optional.of(read));

    sync.refresh(PRODUCT_ID);

    assertThat(known.getValue()).contains("\"attrId\":101");
    ArgumentCaptor<ProductSkuDO> inserted = ArgumentCaptor.forClass(ProductSkuDO.class);
    verify(skus).insert(inserted.capture());
    assertThat(inserted.getValue().getAttrKey()).isEqualTo("颜色:红色");
    ArgumentCaptor<ProductSyncStateDO> updated = ArgumentCaptor.forClass(ProductSyncStateDO.class);
    verify(states).updateById(updated.capture());
    assertThat(updated.getValue().getRemoteSnapshot()).contains("\"attrList\"");
    assertThat(updated.getValue().getSyncStatus()).isEqualTo(ProductSyncTasks.SYNCED);
    assertThat(updated.getValue().getLastError()).isNull();
  }

  @Test
  void shouldBlockModelEvidenceReadWithoutSkus_andNotWriteItemStock() {
    RemoteItem remote =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t1217_缺型号列表",
            null,
            List.of("https://img.test/a.jpg"),
            true,
            96,
            null,
            true,
            null,
            null,
            null,
            true);
    when(weidian.probe(SHOP_ID, "9001")).thenReturn(Optional.of(remote));

    sync.refresh(PRODUCT_ID);

    LambdaUpdateWrapper<ProductDO> update = capturedProductUpdate();
    assertThat(update.getSqlSet()).doesNotContain("stock=");
    verify(skus, never()).insert(any(ProductSkuDO.class));
    verify(skus, never()).deleteById(anyLong());
    ProductSyncStateDO state = savedState();
    assertThat(state.getRemoteSnapshot())
        .contains("\"incompleteModels\":true", "\"modelsIndicated\":true")
        .doesNotContain("\"skusAbsent\"", "\"stock\"", "\"skus\"");
    assertThat(state.getSyncStatus()).isEqualTo(ProductSyncTasks.FAILED);
    assertThat(state.getLastError()).isEqualTo(WeidianItemSyncApi.SKUS_READ_ANOMALY);
    verify(tasks, never()).insert(any(ProductSyncTaskDO.class));
  }

  @Test
  void shouldKeepFields_whenReadResultIsIncomplete() {
    RemoteItem remote =
        new RemoteItem(SHOP_ID, "9001", null, null, List.of(), null, null, List.of(), true, null);
    when(weidian.probe(SHOP_ID, "9001")).thenReturn(Optional.of(remote));

    sync.refresh(PRODUCT_ID);

    verify(products, never()).update(isNull(), any(Wrapper.class));
    ArgumentCaptor<ProductSyncStateDO> state = ArgumentCaptor.forClass(ProductSyncStateDO.class);
    verify(states).insert(state.capture());
    assertThat(state.getValue().getRevision()).isEqualTo(1L);
    String snapshot = state.getValue().getRemoteSnapshot();
    assertThat(snapshot).contains("\"images\":[]");
    assertThat(snapshot).doesNotContain("\"name\"", "\"price\"", "\"stock\"", "\"status\"");
  }

  @Test
  void shouldReturnRemoteNotFound_whenWeidianDoesNotReturnTheItem() {
    when(weidian.probe(SHOP_ID, "9001")).thenReturn(Optional.empty());

    assertThatThrownBy(() -> sync.refresh(PRODUCT_ID))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.PRODUCT_REMOTE_NOT_FOUND);
    verify(states, never()).insert(any(ProductSyncStateDO.class));
  }

  @Test
  void shouldReturnRemoteNotFound_whenSellerIsNotConfirmed() {
    when(weidian.probe(SHOP_ID, "9001"))
        .thenReturn(
            Optional.of(
                new RemoteItem(
                    SHOP_ID,
                    "9001",
                    "t168_别人的商品",
                    null,
                    List.of(),
                    true,
                    1,
                    List.of(),
                    false,
                    null)));

    assertThatThrownBy(() -> sync.refresh(PRODUCT_ID))
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.PRODUCT_REMOTE_NOT_FOUND);
  }

  @Test
  void shouldReturnWeidianFailed_whenThePortThrows() {
    when(weidian.probe(SHOP_ID, "9001")).thenThrow(new IllegalStateException("boom"));

    assertThatThrownBy(() -> sync.refresh(PRODUCT_ID))
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.WEIDIAN_API_FAILED);
  }

  @Test
  void shouldReturnProductNotFound_whenProductIsNotInTheCompany() {
    when(products.selectById(PRODUCT_ID)).thenReturn(null);

    assertThatThrownBy(() -> sync.refresh(PRODUCT_ID))
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.PRODUCT_NOT_FOUND);
    verify(weidian, never()).probe(anyLong(), any());
  }

  @Test
  void shouldRejectDisabledShopBeforeCallingWeidian() {
    when(shops.requireEnabled(Long.valueOf(SHOP_ID)))
        .thenThrow(new BusinessException(ErrorCode.SHOP_DISABLED));

    assertThatThrownBy(() -> sync.refresh(PRODUCT_ID))
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.SHOP_DISABLED);
    verify(weidian, never()).probe(anyLong(), any());
  }

  @Test
  void shouldRejectUnauthorizedShopBeforeCallingWeidian() {
    when(copies.isShopAuthorized(SHOP_ID)).thenReturn(false);

    assertThatThrownBy(() -> sync.refresh(PRODUCT_ID))
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.WEIDIAN_SHOP_NOT_AUTHORIZED);
    verify(weidian, never()).probe(anyLong(), any());
  }

  @Test
  void shouldBumpTheRevisionAndCreateTheTask_whenASyncFieldChanges() {
    ProductDO product = editableProduct();
    when(products.selectById(PRODUCT_ID)).thenReturn(product);
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(syncState(3));
    when(states.update(isNull(), any())).thenReturn(1);

    sync.edit(
        PRODUCT_ID,
        command("t169_新名称", List.of("https://img.test/new.jpg"), "10.00", 1, null, null, 3L));

    ArgumentCaptor<Wrapper<ProductSyncStateDO>> guard = ArgumentCaptor.forClass(Wrapper.class);
    verify(states, org.mockito.Mockito.atLeastOnce()).update(isNull(), guard.capture());
    assertThat(
            guard.getAllValues().stream()
                .map(row -> ((LambdaUpdateWrapper<?>) row).getParamNameValuePairs().values())
                .toList())
        .anySatisfy(values -> assertThat(values).contains(4L));
    ArgumentCaptor<ProductSyncTaskDO> task = ArgumentCaptor.forClass(ProductSyncTaskDO.class);
    verify(tasks).insert(task.capture());
    assertThat(task.getValue().getTriggerType()).isEqualTo("SYSTEM_EDIT");
    assertThat(task.getValue().getBasedOnRevision()).isEqualTo(4L);
    assertThat(task.getValue().getIncludeSource()).isTrue();
    verify(products).update(isNull(), any());
  }

  @Test
  void shouldRejectTheEdit_whenTheRevisionIsStale() {
    when(products.selectById(PRODUCT_ID)).thenReturn(editableProduct());
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(syncState(3));
    when(states.update(isNull(), any())).thenReturn(0);

    assertThatThrownBy(
            () ->
                sync.edit(
                    PRODUCT_ID,
                    command(
                        "t169_新名称",
                        List.of("https://img.test/new.jpg"),
                        "10.00",
                        1,
                        null,
                        null,
                        2L)))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.PRODUCT_REVISION_CONFLICT);
    verify(products, never()).update(isNull(), any());
    verify(tasks, never()).insert(any(ProductSyncTaskDO.class));
  }

  @Test
  void shouldNotCreateATask_whenOnlyTheCategoryChanges() {
    when(products.selectById(PRODUCT_ID)).thenReturn(editableProduct());
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(syncState(3));
    when(states.update(isNull(), any())).thenReturn(1);

    sync.edit(
        PRODUCT_ID,
        command("t168_旧名称", List.of("https://img.test/old.jpg"), "10.00", 1, null, "上装", 3L));

    verify(tasks, never()).insert(any(ProductSyncTaskDO.class));
    verify(products).update(isNull(), any());
  }

  @Test
  void shouldWriteModelValuesAndDeriveTheLowestItemPrice_whenTheProductHasSkus() {
    ProductDO product = editableSkuProduct();
    when(products.selectById(PRODUCT_ID)).thenReturn(product);
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(syncState(3));
    when(states.update(isNull(), any())).thenReturn(1);
    ProductSkuDO red = existingSku(11L, "颜色:红色");
    ProductSkuDO blue = existingSku(12L, "颜色:蓝色");
    when(skus.selectList(any())).thenReturn(List.of(red, blue));

    sync.edit(
        PRODUCT_ID,
        command(
            "t168_旧名称",
            List.of("https://img.test/old.jpg"),
            "1.00",
            null,
            List.of(
                new EditProductCommand.EditSku(11L, null, new BigDecimal("9.00"), 2),
                new EditProductCommand.EditSku(12L, null, new BigDecimal("7.50"), 0)),
            null,
            3L));

    assertThat(capturedProductUpdate().getParamNameValuePairs().values())
        .contains(new BigDecimal("7.50"));
    ArgumentCaptor<ProductSkuDO> written = ArgumentCaptor.forClass(ProductSkuDO.class);
    verify(skus, org.mockito.Mockito.times(2)).updateById(written.capture());
    assertThat(written.getAllValues())
        .extracting(ProductSkuDO::getPrice)
        .containsExactly(new BigDecimal("9.00"), new BigDecimal("7.50"));
    assertThat(written.getAllValues()).extracting(ProductSkuDO::getStock).containsExactly(2, 0);
    ArgumentCaptor<ProductSyncTaskDO> task = ArgumentCaptor.forClass(ProductSyncTaskDO.class);
    verify(tasks).insert(task.capture());
    assertThat(task.getValue().getBasedOnRevision()).isEqualTo(4L);
  }

  @Test
  void shouldNotCreateATask_whenEveryModelValueIsUnchanged() {
    ProductDO product = editableSkuProduct();
    when(products.selectById(PRODUCT_ID)).thenReturn(product);
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(syncState(3));
    when(states.update(isNull(), any())).thenReturn(1);
    when(skus.selectList(any())).thenReturn(List.of(existingSku(11L, "颜色:红色")));

    sync.edit(
        PRODUCT_ID,
        command(
            "t168_旧名称",
            List.of("https://img.test/old.jpg"),
            "1.00",
            null,
            List.of(new EditProductCommand.EditSku(11L, null, new BigDecimal("10.00"), 1)),
            null,
            3L));

    verify(tasks, never()).insert(any(ProductSyncTaskDO.class));
    verify(products).update(isNull(), any());
    verify(skus).updateById(any(ProductSkuDO.class));
  }

  @Test
  void shouldLogicallyDeleteTheModel_whenAnExistingIdIsOmitted() {
    when(products.selectById(PRODUCT_ID)).thenReturn(editableSkuProduct());
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(syncState(3));
    when(states.update(isNull(), any())).thenReturn(1);
    when(skus.selectList(any()))
        .thenReturn(List.of(existingSku(11L, "颜色:红色"), existingSku(12L, "颜色:蓝色")));

    sync.edit(
        PRODUCT_ID,
        command(
            "t168_旧名称",
            List.of("https://img.test/old.jpg"),
            "1.00",
            null,
            List.of(new EditProductCommand.EditSku(11L, null, new BigDecimal("9.00"), 2)),
            null,
            3L));

    verify(skus).deleteById(12L);
    ArgumentCaptor<ProductSkuDO> updated = ArgumentCaptor.forClass(ProductSkuDO.class);
    verify(skus).updateById(updated.capture());
    assertThat(updated.getValue().getId()).isEqualTo(11L);
    verify(tasks).insert(any(ProductSyncTaskDO.class));
  }

  @Test
  void shouldInsertANewModel_andKeepTheSubmittedAttributeOrder() {
    when(products.selectById(PRODUCT_ID)).thenReturn(editableSkuProduct());
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(syncState(3));
    when(states.update(isNull(), any())).thenReturn(1);
    when(skus.selectList(any())).thenReturn(List.of(existingSku(11L, "颜色:红色")));

    sync.edit(
        PRODUCT_ID,
        command(
            "t168_旧名称",
            List.of("https://img.test/old.jpg"),
            "1.00",
            null,
            List.of(
                new EditProductCommand.EditSku(11L, null, new BigDecimal("9.00"), 2),
                new EditProductCommand.EditSku(
                    null,
                    List.of(new EditProductCommand.EditAttribute(" 颜色 ", " 蓝色 ")),
                    new BigDecimal("7.50"),
                    4)),
            null,
            3L));

    ArgumentCaptor<ProductSkuDO> inserted = ArgumentCaptor.forClass(ProductSkuDO.class);
    verify(skus).insert(inserted.capture());
    ProductSkuDO row = inserted.getValue();
    assertThat(row.getAttrKey()).isEqualTo("颜色:蓝色");
    assertThat(row.getAttrValues()).isEqualTo("[{\"attrTitle\":\"颜色\",\"attrValue\":\"蓝色\"}]");
    assertThat(row.getPrice()).isEqualByComparingTo("7.50");
    assertThat(row.getStock()).isEqualTo(4);
    assertThat(row.getSort()).isEqualTo(1);
    assertThat(row.getImageUrl()).isNull();
    assertThat(capturedProductUpdate().getParamNameValuePairs().values())
        .contains(new BigDecimal("7.50"));
  }

  @Test
  void shouldRecordSkusInChangedFields_whenModelsAreAddedOrDeleted() {
    when(products.selectById(PRODUCT_ID)).thenReturn(editableSkuProduct());
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(syncState(3));
    when(states.update(isNull(), any())).thenReturn(1);
    when(skus.selectList(any()))
        .thenReturn(List.of(existingSku(11L, "颜色:红色"), existingSku(12L, "颜色:蓝色")));

    sync.edit(
        PRODUCT_ID,
        command(
            "t168_旧名称",
            List.of("https://img.test/old.jpg"),
            "1.00",
            null,
            List.of(
                new EditProductCommand.EditSku(11L, null, new BigDecimal("10.00"), 1),
                new EditProductCommand.EditSku(
                    null,
                    List.of(new EditProductCommand.EditAttribute("颜色", "绿色")),
                    new BigDecimal("7.50"),
                    4)),
            null,
            3L));

    verify(tasks)
        .recordUpdate(
            org.mockito.ArgumentMatchers.eq(TENANT_ID),
            org.mockito.ArgumentMatchers.eq(PRODUCT_ID),
            org.mockito.ArgumentMatchers.eq(4L),
            org.mockito.ArgumentMatchers.eq(ProductSyncTasks.SYSTEM_EDIT),
            org.mockito.ArgumentMatchers.eq("skus"),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.anyString());
    verify(tasks).insert(any(ProductSyncTaskDO.class));
  }

  @Test
  void shouldRejectAnEdit_whenARowHasBothIdAndAttrValues() {
    assertValidationRejects(
        List.of(
            new EditProductCommand.EditSku(
                11L,
                List.of(new EditProductCommand.EditAttribute("颜色", "蓝色")),
                new BigDecimal("9.00"),
                2)),
        ProductSyncService.SKU_SHAPE_INVALID);
  }

  @Test
  void shouldRejectAnEdit_whenARowHasNeitherIdNorAttrValues() {
    assertValidationRejects(
        List.of(new EditProductCommand.EditSku(null, null, new BigDecimal("9.00"), 2)),
        ProductSyncService.SKU_SHAPE_INVALID);
  }

  @Test
  void shouldRejectAnEdit_whenAnExistingIdIsRepeated() {
    assertValidationRejects(
        List.of(
            new EditProductCommand.EditSku(11L, null, new BigDecimal("9.00"), 2),
            new EditProductCommand.EditSku(11L, null, new BigDecimal("9.00"), 2)),
        ProductSyncService.SKU_DUPLICATE);
  }

  @Test
  void shouldRejectAnEdit_whenANewRowHasABlankAttributeValue() {
    assertValidationRejects(
        List.of(
            new EditProductCommand.EditSku(
                null,
                List.of(new EditProductCommand.EditAttribute("颜色", "  ")),
                new BigDecimal("9.00"),
                2)),
        ProductSyncService.SKU_ATTR_MISSING);
  }

  @Test
  void shouldRejectAnEdit_whenANewRowUsesADifferentAttributeCount() {
    assertValidationRejects(
        List.of(
            new EditProductCommand.EditSku(
                null,
                List.of(
                    new EditProductCommand.EditAttribute("颜色", "红色"),
                    new EditProductCommand.EditAttribute("尺码", "M")),
                new BigDecimal("9.00"),
                2)),
        ProductSyncService.SKU_ATTR_COUNT);
  }

  @Test
  void shouldRejectAnEdit_whenNewRowsUseDifferentAttributeNames() {
    assertValidationRejects(
        List.of(
            new EditProductCommand.EditSku(
                null,
                List.of(new EditProductCommand.EditAttribute("颜色", "黑色")),
                new BigDecimal("9.00"),
                2),
            new EditProductCommand.EditSku(
                null,
                List.of(new EditProductCommand.EditAttribute("尺码", "XL")),
                new BigDecimal("9.00"),
                2)),
        ProductSyncService.SKU_ATTR_NAMES);
  }

  @Test
  void shouldRejectAnEdit_whenANewRowDuplicatesAnExistingOrAnotherNewCombination() {
    assertValidationRejects(
        List.of(
            new EditProductCommand.EditSku(
                null,
                List.of(new EditProductCommand.EditAttribute("颜色", "红色")),
                new BigDecimal("9.00"),
                2)),
        ProductSyncService.SKU_DUPLICATE);
    assertValidationRejects(
        List.of(
            new EditProductCommand.EditSku(
                null,
                List.of(new EditProductCommand.EditAttribute("颜色", "绿色")),
                new BigDecimal("9.00"),
                2),
            new EditProductCommand.EditSku(
                null,
                List.of(new EditProductCommand.EditAttribute("颜色", "绿色")),
                new BigDecimal("9.00"),
                2)),
        ProductSyncService.SKU_DUPLICATE);
  }

  @Test
  void shouldRejectAnEdit_whenTheAttributeKeyIsTooLong() {
    assertValidationRejects(
        List.of(
            new EditProductCommand.EditSku(
                null,
                List.of(new EditProductCommand.EditAttribute("颜色", "x".repeat(200))),
                new BigDecimal("9.00"),
                2)),
        ProductSyncService.SKU_KEY_TOO_LONG);
  }

  @Test
  void shouldRejectAnEdit_whenItWouldExceedFiveHundredModels() {
    when(products.selectById(PRODUCT_ID)).thenReturn(editableSkuProduct());
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(syncState(3));
    java.util.ArrayList<ProductSkuDO> rows = new java.util.ArrayList<>();
    for (int i = 0; i < 500; i++) {
      rows.add(existingSku(1000L + i, "颜色:颜色" + i));
    }
    when(skus.selectList(any())).thenReturn(rows);
    List<EditProductCommand.EditSku> edits = new java.util.ArrayList<>();
    for (ProductSkuDO row : rows) {
      edits.add(new EditProductCommand.EditSku(row.getId(), null, new BigDecimal("9.00"), 2));
    }
    edits.add(
        new EditProductCommand.EditSku(
            null,
            List.of(new EditProductCommand.EditAttribute("颜色", "新增")),
            new BigDecimal("9.00"),
            2));

    assertThatThrownBy(
            () ->
                sync.edit(
                    PRODUCT_ID,
                    command(
                        "t168_旧名称",
                        List.of("https://img.test/old.jpg"),
                        "1.00",
                        null,
                        edits,
                        null,
                        3L)))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining(ProductSyncService.SKU_TOO_MANY);
  }

  @Test
  void shouldRejectAnEdit_whenItDeletesEveryModel() {
    assertValidationRejects(List.of(), ProductSyncService.SKUS_REQUIRED);
  }

  private void assertValidationRejects(List<EditProductCommand.EditSku> edits, String reason) {
    when(products.selectById(PRODUCT_ID)).thenReturn(editableSkuProduct());
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(syncState(3));
    when(skus.selectList(any())).thenReturn(List.of(existingSku(11L, "颜色:红色")));
    assertThatThrownBy(
            () ->
                sync.edit(
                    PRODUCT_ID,
                    command(
                        "t168_旧名称",
                        List.of("https://img.test/old.jpg"),
                        "1.00",
                        null,
                        edits,
                        null,
                        3L)))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining(reason);
    verify(products, never()).update(isNull(), any());
  }

  @Test
  void shouldRejectModelEdits_whenTheIdIsNotOneOfTheProduct() {
    when(products.selectById(PRODUCT_ID)).thenReturn(editableSkuProduct());
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(syncState(3));
    when(skus.selectList(any())).thenReturn(List.of(existingSku(11L, "颜色:红色")));

    assertThatThrownBy(
            () ->
                sync.edit(
                    PRODUCT_ID,
                    command(
                        "t168_旧名称",
                        List.of("https://img.test/old.jpg"),
                        "10.00",
                        null,
                        List.of(
                            new EditProductCommand.EditSku(99L, null, new BigDecimal("9.00"), 2)),
                        null,
                        3L)))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining(ProductSyncService.SKU_UNKNOWN);
    verify(products, never()).update(isNull(), any());
  }

  @Test
  void shouldRejectModelEdits_whenAPriceIsNegative() {
    when(products.selectById(PRODUCT_ID)).thenReturn(editableSkuProduct());
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(syncState(3));
    when(skus.selectList(any())).thenReturn(List.of(existingSku(11L, "颜色:红色")));

    assertThatThrownBy(
            () ->
                sync.edit(
                    PRODUCT_ID,
                    command(
                        "t168_旧名称",
                        List.of("https://img.test/old.jpg"),
                        "10.00",
                        null,
                        List.of(
                            new EditProductCommand.EditSku(11L, null, new BigDecimal("-1.00"), 2)),
                        null,
                        3L)))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining(ProductSyncService.SKU_PRICE_INVALID);
  }

  @Test
  void shouldRejectModelEdits_whenAStockIsNegative() {
    when(products.selectById(PRODUCT_ID)).thenReturn(editableSkuProduct());
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(syncState(3));
    when(skus.selectList(any())).thenReturn(List.of(existingSku(11L, "颜色:红色")));

    assertThatThrownBy(
            () ->
                sync.edit(
                    PRODUCT_ID,
                    command(
                        "t168_旧名称",
                        List.of("https://img.test/old.jpg"),
                        "10.00",
                        null,
                        List.of(
                            new EditProductCommand.EditSku(11L, null, new BigDecimal("9.00"), -1)),
                        null,
                        3L)))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining(ProductSyncService.SKU_STOCK_INVALID);
  }

  @Test
  void shouldRejectModels_whenAProductWithoutSkusSubmitsThem() {
    when(products.selectById(PRODUCT_ID)).thenReturn(editableProduct());
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(syncState(3));

    assertThatThrownBy(
            () ->
                sync.edit(
                    PRODUCT_ID,
                    command(
                        "t168_旧名称",
                        List.of("https://img.test/old.jpg"),
                        "10.00",
                        1,
                        List.of(
                            new EditProductCommand.EditSku(11L, null, new BigDecimal("9.00"), 2)),
                        null,
                        3L)))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining(ProductSyncService.SKUS_NOT_ALLOWED);
    verify(products, never()).update(isNull(), any());
  }

  @Test
  void shouldRejectTheEdit_whenTheProductHasNoBaseline() {
    when(products.selectById(PRODUCT_ID)).thenReturn(editableProduct());
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(null);

    assertThatThrownBy(
            () ->
                sync.edit(
                    PRODUCT_ID,
                    command(
                        "t169_新名称",
                        List.of("https://img.test/new.jpg"),
                        "10.00",
                        1,
                        null,
                        null,
                        1L)))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.PRODUCT_REMOTE_NOT_LOADED);
  }

  @Test
  void shouldBlockEveryWriteEntry_whenTheBaselineHasUnreadableModels() {
    ProductSyncStateDO incomplete = incompleteState();
    when(products.selectById(PRODUCT_ID)).thenReturn(editableProduct());
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(incomplete);

    assertBlocked(
        () ->
            sync.edit(
                PRODUCT_ID,
                command(
                    "t1217_新名称", List.of("https://img.test/new.jpg"), "10.00", 1, null, null, 3L)));
    assertBlocked(() -> sync.manualSync(PRODUCT_ID));

    ProductSyncTaskDO failed = new ProductSyncTaskDO();
    failed.setId(9L);
    failed.setProductId(PRODUCT_ID);
    failed.setStatus(ProductSyncTasks.TASK_FAILED);
    when(tasks.selectById(9L)).thenReturn(failed);
    assertBlocked(() -> sync.retry(9L));
    assertBlocked(() -> sync.retryFailedCopies(9L));

    when(states.selectOne(any())).thenReturn(conflictState(incomplete));
    assertBlocked(() -> sync.resolveConflict(PRODUCT_ID, "SYSTEM"));

    verify(products, never()).update(any(), any());
    verify(tasks, never()).insert(any(ProductSyncTaskDO.class));
    verify(weidian, never()).probe(anyLong(), anyString());
    verify(weidian, never()).probe(anyLong(), anyString(), anyString());
  }

  @Test
  void shouldAllowStatusChange_whenTheBaselineModelsAreIncomplete() {
    ProductSyncStateDO incomplete = incompleteState();
    when(products.selectById(PRODUCT_ID)).thenReturn(editableProduct());
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(incomplete);
    when(kolItems.selectList(any())).thenReturn(List.of());

    sync.updateStatus(PRODUCT_ID, 0);

    verify(states, org.mockito.Mockito.atLeastOnce()).update(isNull(), any());
    verify(products).update(isNull(), any());
    verify(events).publishEvent(any(ProductStatusChangedEvent.class));
    verify(tasks)
        .recordUpdate(
            eq(TENANT_ID),
            eq(PRODUCT_ID),
            eq(4L),
            eq(ProductSyncTasks.SYSTEM_EDIT),
            eq("offSale"),
            any(),
            any());
    ArgumentCaptor<ProductSyncTaskDO> task = ArgumentCaptor.forClass(ProductSyncTaskDO.class);
    verify(tasks).insert(task.capture());
    assertThat(task.getValue().getTriggerType()).isEqualTo(ProductSyncTasks.SYSTEM_EDIT);
    assertThat(task.getValue().getBasedOnRevision()).isEqualTo(4L);
    assertThat(task.getValue().getIncludeSource()).isTrue();
  }

  @Test
  void shouldRejectStatusChange_whenThereIsNoBaseline() {
    when(products.selectById(PRODUCT_ID)).thenReturn(editableProduct());
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(null);

    assertThatThrownBy(() -> sync.updateStatus(PRODUCT_ID, 0))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.PRODUCT_REMOTE_NOT_LOADED);
    verify(products, never()).update(any(), any());
    verify(tasks, never()).insert(any(ProductSyncTaskDO.class));
  }

  @Test
  void shouldRejectTheWeidianDecision_whenTheProductIsNotInConflict() {
    when(products.selectById(PRODUCT_ID)).thenReturn(product());
    when(states.selectOne(any())).thenReturn(syncState(3));

    assertThatThrownBy(() -> sync.resolveConflict(PRODUCT_ID, "WEIDIAN"))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.PRODUCT_SYNC_NOT_IN_CONFLICT);
    verify(weidian, never()).probe(anyLong(), anyString());
    verify(copies, never()).isShopAuthorized(anyLong());
  }

  @Test
  void shouldRefuseTheRefresh_whenATaskAppearedWhileReadingWeidian() {
    ProductSyncTaskDO active = new ProductSyncTaskDO();
    active.setId(9L);
    when(tasks.selectOne(any())).thenReturn(null, active);

    assertThatThrownBy(() -> sync.refresh(PRODUCT_ID))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.PRODUCT_SYNC_RUNNING);
    verify(products, never()).update(isNull(), any());
    verify(states, never()).insert(any(ProductSyncStateDO.class));
  }

  @Test
  void shouldPublishNoStatusEvent_whenTheStatusDidNotChange() {
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(syncState(3));

    sync.updateStatus(PRODUCT_ID, 1);

    verify(events, never()).publishEvent(any());
    verify(products, never()).update(isNull(), any());
  }

  @Test
  void shouldDecideTheStatusChangeOnTheRowReadUnderTheLock() {
    ProductDO stale = product();
    stale.setStatus(0);
    ProductDO fresh = product();
    fresh.setStatus(1);
    when(products.selectById(PRODUCT_ID)).thenReturn(stale, fresh);
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(syncState(3));

    sync.updateStatus(PRODUCT_ID, 1);

    verify(states, never()).update(isNull(), any());
    verify(events, never()).publishEvent(any());
  }

  @Test
  void shouldDecideTheEditOnTheRowReadUnderTheLock() {
    ProductDO stale = editableProduct();
    stale.setName("t168_旧名称");
    ProductDO fresh = editableProduct();
    fresh.setName("t168_新名称");
    when(products.selectById(PRODUCT_ID)).thenReturn(stale, fresh);
    when(states.lockByProduct(PRODUCT_ID)).thenReturn(syncState(3));
    when(states.update(isNull(), any())).thenReturn(1);

    sync.edit(
        PRODUCT_ID, command("t168_新名称", List.of("https://img.test/old.jpg"), "10.00", 1, null, 3L));

    verify(tasks, never()).insert(any(ProductSyncTaskDO.class));
    assertThat(stateGuardValues()).contains(3L);
  }

  @SuppressWarnings("unchecked")
  private java.util.Collection<Object> stateGuardValues() {
    ArgumentCaptor<Wrapper<ProductSyncStateDO>> captured = ArgumentCaptor.forClass(Wrapper.class);
    verify(states).update(isNull(), captured.capture());
    return ((LambdaUpdateWrapper<?>) captured.getValue()).getParamNameValuePairs().values();
  }

  private static EditProductCommand command(
      String name,
      List<String> images,
      String price,
      Integer stock,
      String category,
      Long revision) {
    return command(name, images, price, stock, null, category, revision);
  }

  private static EditProductCommand command(
      String name,
      List<String> images,
      String price,
      Integer stock,
      List<EditProductCommand.EditSku> skus,
      String category,
      Long revision) {
    return new EditProductCommand(
        name, category, null, images, new BigDecimal(price), null, stock, skus, revision);
  }

  private static ProductDO editableProduct() {
    ProductDO product = product();
    product.setImages("[]");
    product.setImageUrl("https://img.test/old.jpg");
    product.setPrice(new BigDecimal("10.00"));
    product.setStock(1);
    return product;
  }

  private static ProductDO editableSkuProduct() {
    ProductDO product = editableProduct();
    product.setStock(null);
    return product;
  }

  private static ProductSyncStateDO incompleteState() {
    ProductSyncStateDO state = syncState(3L);
    state.setRemoteSnapshot(ProductSyncSnapshots.of(incompleteRemote(), List.of()));
    state.setSyncStatus(ProductSyncTasks.FAILED);
    state.setLastError(WeidianItemSyncApi.ATTRIBUTE_READ_ANOMALY);
    return state;
  }

  private static ProductSyncStateDO conflictState(ProductSyncStateDO source) {
    ProductSyncStateDO state = new ProductSyncStateDO();
    state.setProductId(source.getProductId());
    state.setRevision(source.getRevision());
    state.setSourceSyncedRevision(source.getSourceSyncedRevision());
    state.setCopySyncedRevision(source.getCopySyncedRevision());
    state.setRemoteSnapshot(source.getRemoteSnapshot());
    state.setSyncStatus(ProductSyncTasks.CONFLICT);
    return state;
  }

  private static RemoteItem incompleteRemote() {
    List<RemoteSku> unresolved = new java.util.ArrayList<>();
    for (int index = 0; index < 24; index++) {
      unresolved.add(
          new RemoteSku(
              9000L + index, List.of(101L + index), List.of(), new BigDecimal("20.00"), 5));
    }
    return new RemoteItem(
        SHOP_ID,
        "9001",
        "t1217_缺属性定义",
        new BigDecimal("20.00"),
        List.of("https://img.test/a.jpg"),
        true,
        null,
        unresolved,
        true,
        null);
  }

  private static void assertBlocked(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
    assertThatThrownBy(call)
        .isInstanceOfSatisfying(
            BusinessException.class,
            error -> {
              assertThat(error.getErrorCode()).isEqualTo(ErrorCode.PRODUCT_REMOTE_NOT_LOADED);
              assertThat(error.getMessage()).isEqualTo(WeidianItemSyncApi.ATTRIBUTE_READ_ANOMALY);
            });
  }

  private ProductSyncStateDO savedState() {
    ArgumentCaptor<ProductSyncStateDO> state = ArgumentCaptor.forClass(ProductSyncStateDO.class);
    verify(states).insert(state.capture());
    return state.getValue();
  }

  private static ProductSyncStateDO syncState(long revision) {
    ProductSyncStateDO state = new ProductSyncStateDO();
    state.setProductId(PRODUCT_ID);
    state.setRevision(revision);
    state.setSourceSyncedRevision(revision);
    state.setCopySyncedRevision(revision);
    state.setRemoteSnapshot("{}");
    state.setSyncStatus(ProductSyncTasks.SYNCED);
    return state;
  }

  @SuppressWarnings("unchecked")
  private LambdaUpdateWrapper<ProductDO> capturedProductUpdate() {
    ArgumentCaptor<Wrapper<ProductDO>> captured = ArgumentCaptor.forClass(Wrapper.class);
    verify(products).update(isNull(), captured.capture());
    return (LambdaUpdateWrapper<ProductDO>) captured.getValue();
  }

  private String snapshotJson() {
    ArgumentCaptor<ProductSyncStateDO> state = ArgumentCaptor.forClass(ProductSyncStateDO.class);
    verify(states).insert(state.capture());
    return state.getValue().getRemoteSnapshot();
  }

  private static ProductDO product() {
    ProductDO product = new ProductDO();
    product.setId(PRODUCT_ID);
    product.setTenantId(TENANT_ID);
    product.setShopId(SHOP_ID);
    product.setWeidianItemId("9001");
    product.setName("t168_旧名称");
    product.setStatus(1);
    return product;
  }

  private static RemoteItem remoteItem(String name, List<RemoteSku> skus) {
    return new RemoteItem(
        SHOP_ID,
        "9001",
        name,
        new BigDecimal("20.00"),
        List.of("https://img.test/a.jpg"),
        true,
        7,
        skus,
        true,
        null);
  }

  private static RemoteSku sku(
      String id, int price, int stock, ItemAttribute first, ItemAttribute second) {
    return new RemoteSku(
        Long.parseLong(id),
        List.of(101L, 201L),
        List.of(first, second),
        new BigDecimal(price),
        stock);
  }

  private static ProductSkuDO existingSku(long id, String attrKey) {
    ProductSkuDO row = new ProductSkuDO();
    row.setId(id);
    row.setProductId(PRODUCT_ID);
    row.setAttrKey(attrKey);
    row.setAttrValues(attrValuesJson(attrKey));
    row.setPrice(new BigDecimal("10.00"));
    row.setStock(1);
    row.setSort(0);
    return row;
  }

  private static String attrValuesJson(String attrKey) {
    StringBuilder out = new StringBuilder("[");
    for (String pair : attrKey.split(";")) {
      String[] parts = pair.split(":", 2);
      if (out.length() > 1) {
        out.append(',');
      }
      out.append("{\"attrTitle\":\"")
          .append(parts[0])
          .append("\",\"attrValue\":\"")
          .append(parts[1])
          .append("\"}");
    }
    return out.append(']').toString();
  }

  private static ItemAttribute attr(String name, String value) {
    return new ItemAttribute(name, value);
  }
}
