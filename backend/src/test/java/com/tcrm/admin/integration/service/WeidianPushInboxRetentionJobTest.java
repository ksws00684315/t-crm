package com.tcrm.admin.integration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.tcrm.admin.integration.mapper.WeidianPushInboxMapper;
import com.tcrm.admin.shared.DistributedLocks;
import com.tcrm.admin.shared.TestTransactions;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Retention of the Weidian push inbox (task 171). */
class WeidianPushInboxRetentionJobTest {
  private final WeidianPushInboxMapper inboxes = mock(WeidianPushInboxMapper.class);
  private final DistributedLocks locks = mock(DistributedLocks.class);

  private WeidianPushInboxRetentionJob job;

  @BeforeEach
  void setUp() {
    job = new WeidianPushInboxRetentionJob(inboxes, TestTransactions.manager(), locks, true);
  }

  @Test
  void shouldNotCleanUp_whenTheSwitchIsOff() throws InterruptedException {
    WeidianPushInboxRetentionJob disabled =
        new WeidianPushInboxRetentionJob(inboxes, TestTransactions.manager(), locks, false);

    disabled.run();

    verify(locks, never()).run(any(), anyLong(), anyLong(), any());
    verify(inboxes, never()).deleteReceivedBefore(any(), anyInt());
  }

  @Test
  void shouldDeleteOnlyRowsOlderThanTheRetention() {
    Instant now = Instant.parse("2026-12-12T03:35:00Z");
    when(inboxes.deleteReceivedBefore(any(), anyInt())).thenReturn(3);

    job.cleanup(now);

    ArgumentCaptor<Instant> cutoff = ArgumentCaptor.forClass(Instant.class);
    verify(inboxes).deleteReceivedBefore(cutoff.capture(), anyInt());
    assertThat(Duration.between(cutoff.getValue(), now)).isEqualTo(Duration.ofDays(30));
  }

  @Test
  void shouldKeepDeletingBatchesUntilTheBatchIsNotFull() {
    Instant now = Instant.parse("2026-12-12T03:35:00Z");
    when(inboxes.deleteReceivedBefore(any(), anyInt()))
        .thenReturn(WeidianPushInboxRetentionJob.BATCH_SIZE, 5);

    job.cleanup(now);

    verify(inboxes, times(2)).deleteReceivedBefore(any(), anyInt());
  }
}
