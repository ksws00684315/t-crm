package com.tcrm.admin.product.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.tcrm.admin.product.mapper.KolItemMapper;
import com.tcrm.admin.product.mapper.ProductSyncStateMapper;
import com.tcrm.admin.product.mapper.ProductSyncTaskItemMapper;
import com.tcrm.admin.product.mapper.ProductSyncTaskMapper;
import com.tcrm.admin.product.model.KolItemDO;
import com.tcrm.admin.product.model.ProductDO;
import com.tcrm.admin.product.model.ProductSyncStateDO;
import com.tcrm.admin.product.model.ProductSyncTaskDO;
import com.tcrm.admin.product.model.ProductSyncTaskItemDO;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Task building and revision bookkeeping of the source-product sync (ADR-041 §3). */
class ProductSyncTasksTest {
  private static final long PRODUCT_ID = 7L;
  private static final long TENANT_ID = 1L;

  private final ProductSyncTaskMapper tasks = mock(ProductSyncTaskMapper.class);
  private final ProductSyncTaskItemMapper items = mock(ProductSyncTaskItemMapper.class);
  private final ProductSyncStateMapper states = mock(ProductSyncStateMapper.class);
  private final KolItemMapper kolItems = mock(KolItemMapper.class);
  private final ProductSyncTasks book = new ProductSyncTasks(tasks, items, states, kolItems);

  @BeforeAll
  static void initMybatisPlus() {
    var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
    TableInfoHelper.initTableInfo(assistant, ProductSyncTaskDO.class);
    TableInfoHelper.initTableInfo(assistant, ProductSyncTaskItemDO.class);
    TableInfoHelper.initTableInfo(assistant, ProductSyncStateDO.class);
  }

  @BeforeEach
  void setUp() {
    when(tasks.selectOne(any())).thenReturn(null);
    when(kolItems.selectList(any())).thenReturn(List.of());
    when(tasks.insert(any(ProductSyncTaskDO.class)))
        .thenAnswer(
            invocation -> {
              invocation.getArgument(0, ProductSyncTaskDO.class).setId(500L);
              return 1;
            });
  }

  @Test
  void registryDoesNotFallBackToLegacyCopiesWhenNoneAreApproved() {
    when(kolItems.registryEnabled()).thenReturn(true);
    assertThat(book.currentCopies(42L)).isEmpty();
    verify(kolItems).verifiedCopies(42L);
    verify(kolItems, never()).selectList(any());
  }

  @Test
  void onlyApprovedTargetsAreReturned() {
    KolItemDO target = copy(81L, 18L, "12345");
    when(kolItems.registryEnabled()).thenReturn(true);
    when(kolItems.verifiedCopies(42L)).thenReturn(List.of(target));
    assertThat(book.currentCopies(42L)).containsExactly(target);
  }

  @Test
  void shouldCreateOnlyTheSourceDetail_whenTheSourceRevisionIsBehind() {
    ProductSyncStateDO state = state(5, 4, 5);

    Optional<Long> id = book.createForRevision(product(), state, 5, ProductSyncTasks.SYSTEM_EDIT);

    assertThat(id).isPresent();
    ProductSyncTaskDO task = capturedTask();
    assertThat(task.getBasedOnRevision()).isEqualTo(5L);
    assertThat(task.getIncludeSource()).isTrue();
    assertThat(task.getTotalCount()).isEqualTo(1);
    assertThat(task.getTriggerType()).isEqualTo("SYSTEM_EDIT");
    ProductSyncTaskItemDO source = capturedItem();
    assertThat(source.getTargetType()).isEqualTo("SOURCE");
    assertThat(source.getWeidianItemId()).isEqualTo("9001");
  }

  @Test
  void shouldCreateOneDetailPerCopy_whenOnlyTheCopyRevisionIsBehind() {
    ProductSyncStateDO state = state(5, 5, 4);
    when(kolItems.selectList(any()))
        .thenReturn(List.of(copy(11L, 21L, "7001"), copy(12L, 22L, "7002")));
    when(kolItems.countCurrentByProduct(PRODUCT_ID)).thenReturn(2);

    Optional<Long> id = book.createForRevision(product(), state, 5, ProductSyncTasks.REFRESH);

    assertThat(id).isPresent();
    ProductSyncTaskDO task = capturedTask();
    assertThat(task.getIncludeSource()).isFalse();
    assertThat(task.getTotalCount()).isEqualTo(2);
    assertThat(task.getTriggerType()).isEqualTo("REFRESH");
    verify(items, times(2)).insert(any(ProductSyncTaskItemDO.class));
  }

  @Test
  void shouldNotCreateATask_whenAnUnfinishedTaskExists() {
    when(tasks.selectOne(any())).thenReturn(task("processing"));

    Optional<Long> id =
        book.createForRevision(product(), state(5, 4, 4), 5, ProductSyncTasks.SYSTEM_EDIT);

    assertThat(id).isEmpty();
    verify(tasks, never()).insert(any(ProductSyncTaskDO.class));
  }

  @Test
  void shouldNotCreateATask_whileTheProductIsInConflict() {
    ProductSyncStateDO state = state(5, 4, 4);
    state.setSyncStatus(ProductSyncTasks.CONFLICT);

    Optional<Long> id = book.createForRevision(product(), state, 5, ProductSyncTasks.SYSTEM_EDIT);

    assertThat(id).isEmpty();
    verify(tasks, never()).insert(any(ProductSyncTaskDO.class));
  }

  @Test
  void shouldAdvanceTheCopyRevisionWithoutATask_whenNoCopyExists() {
    ProductSyncStateDO state = state(5, 5, 4);

    Optional<Long> id = book.createForRevision(product(), state, 5, ProductSyncTasks.SYSTEM_EDIT);

    assertThat(id).isEmpty();
    assertThat(state.getCopySyncedRevision()).isEqualTo(5L);
    verify(tasks, never()).insert(any(ProductSyncTaskDO.class));
    verify(states).update(isNull(), any());
  }

  @Test
  void shouldRecordTheSyncedRevisions_whenTheTaskCompleted() {
    ProductSyncStateDO state = state(5, 4, 4);
    ProductSyncTaskDO task = task("processing");
    task.setBasedOnRevision(5L);
    List<ProductSyncTaskItemDO> details =
        List.of(item("SOURCE", "success", 5L, null), item("COPY", "success", 5L, 11L));

    book.finish(product(), state, task, details);

    LambdaUpdateWrapper<ProductSyncTaskDO> taskUpdate = capturedTaskUpdate();
    assertThat(taskUpdate.getSqlSet()).contains("status=");
    assertThat(taskUpdate.getParamNameValuePairs().values())
        .contains(ProductSyncTasks.TASK_COMPLETED, 2);
    assertThat(state.getSourceSyncedRevision()).isEqualTo(5L);
    assertThat(state.getCopySyncedRevision()).isEqualTo(5L);
    assertThat(state.getSyncStatus()).isEqualTo(ProductSyncTasks.SYNCED);
  }

  @Test
  void shouldUseTheTaskRevisionAsCopyRevision_whenTheTaskHasNoCopyDetail() {
    ProductSyncStateDO state = state(5, 4, 4);
    ProductSyncTaskDO task = task("processing");
    task.setBasedOnRevision(5L);

    book.finish(product(), state, task, List.of(item("SOURCE", "success", 5L, null)));

    assertThat(state.getCopySyncedRevision()).isEqualTo(5L);
  }

  @Test
  void shouldKeepTheCopyRevision_whenASourceOnlyRetryOfAProductWithCopiesSucceeds() {
    ProductSyncStateDO state = state(5, 4, 4);
    ProductSyncTaskDO task = task("processing");
    task.setBasedOnRevision(5L);
    when(kolItems.countCurrentByProduct(PRODUCT_ID)).thenReturn(2);
    when(kolItems.selectList(any()))
        .thenReturn(List.of(copy(11L, 21L, "7001"), copy(12L, 22L, "7002")));

    book.finish(product(), state, task, List.of(item("SOURCE", "success", 5L, null)));

    assertThat(state.getSourceSyncedRevision()).isEqualTo(5L);
    assertThat(state.getCopySyncedRevision()).isEqualTo(4L);
    // The copies still need the pushed value, so the next round targets them.
    ArgumentCaptor<ProductSyncTaskDO> inserted = ArgumentCaptor.forClass(ProductSyncTaskDO.class);
    verify(tasks).insert(inserted.capture());
    assertThat(inserted.getValue().getIncludeSource()).isFalse();
    assertThat(inserted.getValue().getTotalCount()).isEqualTo(2);
  }

  @Test
  void shouldKeepTheCopyRevisionAndReportPartialFailure_whenACopyFailed() {
    ProductSyncStateDO state = state(5, 4, 4);
    ProductSyncTaskDO task = task("processing");
    task.setBasedOnRevision(5L);

    book.finish(
        product(),
        state,
        task,
        List.of(
            item("SOURCE", "success", 5L, null),
            item("COPY", "success", 5L, 11L),
            item("COPY", "failed", null, 12L)));

    assertThat(state.getSourceSyncedRevision()).isEqualTo(5L);
    assertThat(state.getCopySyncedRevision()).isEqualTo(4L);
    assertThat(state.getSyncStatus()).isEqualTo(ProductSyncTasks.PARTIAL_FAILED);
    assertThat(capturedTaskUpdate().getParamNameValuePairs().values())
        .contains(ProductSyncTasks.TASK_PARTIAL_FAILED);
    // Only a fully successful round continues automatically; the operator retries the rest.
    verify(tasks, never()).insert(any(ProductSyncTaskDO.class));
  }

  @Test
  void shouldReportFailureAndKeepTheSourceRevision_whenTheSourceFailed() {
    ProductSyncStateDO state = state(5, 4, 4);
    ProductSyncTaskDO task = task("processing");
    task.setBasedOnRevision(5L);

    book.finish(
        product(),
        state,
        task,
        List.of(item("SOURCE", "failed", null, null), item("COPY", "skipped", null, 11L)));

    assertThat(state.getSourceSyncedRevision()).isEqualTo(4L);
    assertThat(state.getSyncStatus()).isEqualTo(ProductSyncTasks.FAILED);
  }

  @Test
  void shouldContinueAutomatically_whenTheRevisionMovedOnDuringTheTask() {
    ProductSyncStateDO state = state(6, 4, 4);
    ProductSyncTaskDO task = task("processing");
    task.setBasedOnRevision(5L);

    book.finish(
        product(),
        state,
        task,
        List.of(item("SOURCE", "success", 5L, null), item("COPY", "success", 5L, 11L)));

    assertThat(state.getSourceSyncedRevision()).isEqualTo(5L);
    assertThat(state.getCopySyncedRevision()).isEqualTo(5L);
    ArgumentCaptor<ProductSyncTaskDO> inserted = ArgumentCaptor.forClass(ProductSyncTaskDO.class);
    verify(tasks).insert(inserted.capture());
    assertThat(inserted.getValue().getBasedOnRevision()).isEqualTo(6L);
    assertThat(inserted.getValue().getIncludeSource()).isTrue();
    assertThat(inserted.getValue().getTriggerType()).isEqualTo("SYSTEM_EDIT");
  }

  @Test
  void shouldClearThePreviousErrorAndFailureCount_whenCreatingATask() {
    ProductSyncStateDO state = state(5, 4, 5);
    when(kolItems.countCurrentByProduct(PRODUCT_ID)).thenReturn(3);

    book.createForRevision(product(), state, 5, ProductSyncTasks.SYSTEM_EDIT);

    ArgumentCaptor<Wrapper<ProductSyncStateDO>> update = ArgumentCaptor.forClass(Wrapper.class);
    verify(states).update(isNull(), update.capture());
    assertThat(((LambdaUpdateWrapper<?>) update.getValue()).getSqlSet()).contains("last_error");
    assertThat(((LambdaUpdateWrapper<?>) update.getValue()).getParamNameValuePairs().values())
        .contains(0);
  }

  @Test
  void shouldMarkTheTaskConflict_andSkipEveryDetail() {
    ProductSyncStateDO state = state(5, 4, 4);
    ProductSyncTaskDO task = task("processing");
    ProductSyncTaskItemDO source = item("SOURCE", "processing", null, null);
    ProductSyncTaskItemDO copy = item("COPY", "pending", null, 11L);
    // The worker may hold the source detail from an earlier load; only its id identifies it.
    ProductSyncTaskItemDO stale = item("SOURCE", "processing", null, null);

    book.markConflict(
        product(),
        state,
        task,
        List.of(source, copy),
        stale,
        "{\"name\":\"微店名称\"}",
        "检测到双向冲突，等待运营处理");

    assertThat(state.getSyncStatus()).isEqualTo(ProductSyncTasks.CONFLICT);
    ArgumentCaptor<Wrapper<ProductSyncTaskItemDO>> updates = ArgumentCaptor.forClass(Wrapper.class);
    verify(items, times(2)).update(isNull(), updates.capture());
    assertThat(
            updates.getAllValues().stream()
                .map(row -> ((LambdaUpdateWrapper<?>) row).getParamNameValuePairs().values())
                .toList())
        .anySatisfy(values -> assertThat(values).contains("{\"name\":\"微店名称\"}"));
    assertThat(capturedTaskUpdate().getParamNameValuePairs().values())
        .contains(ProductSyncTasks.TASK_CONFLICT);
  }

  @Test
  void shouldCreateAConflictTaskWithOnlyTheSourceDetail() {
    ProductSyncStateDO state = state(5, 4, 5);

    Long taskId =
        book.createConflict(product(), state, 5, "{\"name\":\"t169_微店名\"}", "检测到双向冲突，等待运营处理");

    assertThat(taskId).isEqualTo(500L);
    ProductSyncTaskDO task = capturedTask();
    assertThat(task.getStatus()).isEqualTo(ProductSyncTasks.TASK_CONFLICT);
    assertThat(task.getTriggerType()).isEqualTo(ProductSyncTasks.WEIDIAN_CHANGE);
    assertThat(task.getIncludeSource()).isTrue();
    assertThat(task.getTotalCount()).isEqualTo(1);
    assertThat(task.getSkipCount()).isEqualTo(1);
    ProductSyncTaskItemDO source = capturedItem();
    assertThat(source.getTargetType()).isEqualTo(ProductSyncTasks.SOURCE);
    assertThat(source.getStatus()).isEqualTo(ProductSyncTasks.ITEM_SKIPPED);
    assertThat(source.getRemoteSnapshot()).isEqualTo("{\"name\":\"t169_微店名\"}");
    assertThat(state.getSyncStatus()).isEqualTo(ProductSyncTasks.CONFLICT);
    // Trigger 2 creates only the source detail; copies are not enumerated at all.
    verify(kolItems, never()).selectList(any());
  }

  @SuppressWarnings("unchecked")
  private ProductSyncTaskDO capturedTask() {
    ArgumentCaptor<ProductSyncTaskDO> captured = ArgumentCaptor.forClass(ProductSyncTaskDO.class);
    verify(tasks).insert(captured.capture());
    return captured.getValue();
  }

  @SuppressWarnings("unchecked")
  private ProductSyncTaskItemDO capturedItem() {
    ArgumentCaptor<ProductSyncTaskItemDO> captured =
        ArgumentCaptor.forClass(ProductSyncTaskItemDO.class);
    verify(items, times(1)).insert(captured.capture());
    return captured.getValue();
  }

  @SuppressWarnings("unchecked")
  private LambdaUpdateWrapper<ProductSyncTaskDO> capturedTaskUpdate() {
    ArgumentCaptor<Wrapper<ProductSyncTaskDO>> captured = ArgumentCaptor.forClass(Wrapper.class);
    verify(tasks).update(isNull(), captured.capture());
    return (LambdaUpdateWrapper<ProductSyncTaskDO>) captured.getValue();
  }

  private static ProductDO product() {
    ProductDO product = new ProductDO();
    product.setId(PRODUCT_ID);
    product.setTenantId(TENANT_ID);
    product.setShopId(3L);
    product.setWeidianItemId("9001");
    product.setName("t169_商品");
    return product;
  }

  private static ProductSyncStateDO state(long revision, long source, long copy) {
    ProductSyncStateDO state = new ProductSyncStateDO();
    state.setProductId(PRODUCT_ID);
    state.setRevision(revision);
    state.setSourceSyncedRevision(source);
    state.setCopySyncedRevision(copy);
    return state;
  }

  private static ProductSyncTaskDO task(String status) {
    ProductSyncTaskDO task = new ProductSyncTaskDO();
    task.setId(100L);
    task.setProductId(PRODUCT_ID);
    task.setStatus(status);
    task.setTriggerType("SYSTEM_EDIT");
    return task;
  }

  private static ProductSyncTaskItemDO item(
      String target, String status, Long pushedRevision, Long kolItemId) {
    ProductSyncTaskItemDO item = new ProductSyncTaskItemDO();
    item.setId(1000L + (kolItemId == null ? 0 : kolItemId));
    item.setTaskId(100L);
    item.setProductId(PRODUCT_ID);
    item.setTargetType(target);
    item.setStatus(status);
    item.setPushedRevision(pushedRevision);
    item.setKolItemId(kolItemId);
    return item;
  }

  private static KolItemDO copy(long kolItemId, long kolId, String weidianItemId) {
    KolItemDO copy = new KolItemDO();
    copy.setId(kolItemId);
    copy.setKolId(kolId);
    copy.setShopId(4L);
    copy.setWeidianItemId(weidianItemId);
    copy.setValidFrom(Instant.parse("2026-01-01T00:00:00Z"));
    return copy;
  }
}
