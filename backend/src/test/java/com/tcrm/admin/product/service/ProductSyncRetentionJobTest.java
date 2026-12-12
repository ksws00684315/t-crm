package com.tcrm.admin.product.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.tcrm.admin.product.mapper.ProductSyncTaskItemMapper;
import com.tcrm.admin.product.mapper.ProductSyncTaskMapper;
import com.tcrm.admin.shared.DistributedLocks;
import com.tcrm.admin.shared.TestTransactions;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Retention of finished sync tasks and their details (task 171). */
class ProductSyncRetentionJobTest {
  private final ProductSyncTaskMapper tasks = mock(ProductSyncTaskMapper.class);
  private final ProductSyncTaskItemMapper items = mock(ProductSyncTaskItemMapper.class);
  private final DistributedLocks locks = mock(DistributedLocks.class);

  private ProductSyncRetentionJob job;

  @BeforeEach
  void setUp() {
    job = new ProductSyncRetentionJob(tasks, items, TestTransactions.manager(), locks, true);
  }

  @Test
  void shouldNotCleanUp_whenTheSwitchIsOff() throws InterruptedException {
    ProductSyncRetentionJob disabled =
        new ProductSyncRetentionJob(tasks, items, TestTransactions.manager(), locks, false);

    disabled.run();

    verify(locks, never()).run(any(), anyLong(), anyLong(), any());
    verify(tasks, never()).listExpiredIds(any(), anyInt());
    verify(items, never()).deleteByTaskIds(any());
  }

  @Test
  void shouldDeleteDetailsBeforeTheExpiredTasks() {
    Instant now = Instant.parse("2026-12-12T03:35:00Z");
    when(tasks.listExpiredIds(any(), anyInt())).thenReturn(List.of(1L, 2L));
    when(items.deleteByTaskIds(any())).thenReturn(2);

    job.cleanup(now);

    ArgumentCaptor<Instant> cutoff = ArgumentCaptor.forClass(Instant.class);
    verify(tasks).listExpiredIds(cutoff.capture(), anyInt());
    assertThat(Duration.between(cutoff.getValue(), now)).isEqualTo(Duration.ofDays(180));
    verify(items).deleteByTaskIds(List.of(1L, 2L));
    verify(tasks).deleteTasksByIds(List.of(1L, 2L));
  }

  @Test
  void shouldKeepDeletingBatchesUntilTheListIsEmpty() {
    Instant now = Instant.parse("2026-12-12T03:35:00Z");
    List<Long> fullBatch =
        LongStream.rangeClosed(1, ProductSyncRetentionJob.BATCH_SIZE).boxed().toList();
    when(tasks.listExpiredIds(any(), anyInt())).thenReturn(fullBatch, List.of());
    when(items.deleteByTaskIds(any())).thenReturn(fullBatch.size());

    job.cleanup(now);

    verify(tasks, times(2)).listExpiredIds(any(), anyInt());
    verify(items).deleteByTaskIds(fullBatch);
    verify(tasks).deleteTasksByIds(fullBatch);
  }
}
