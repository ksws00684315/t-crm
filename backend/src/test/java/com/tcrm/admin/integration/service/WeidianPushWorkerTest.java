package com.tcrm.admin.integration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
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
import com.tcrm.admin.integration.mapper.WeidianPushInboxMapper;
import com.tcrm.admin.integration.model.WeidianPushInboxDO;
import com.tcrm.admin.product.api.WeidianItemChangeApi;
import com.tcrm.admin.product.api.WeidianItemChangeApi.ChangeResult;
import com.tcrm.admin.system.api.EnabledTenantApi;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Claiming, superseding and bookkeeping of the Weidian push inbox worker (task 171). */
class WeidianPushWorkerTest {
  private static final long INBOX_ID = 41L;
  private static final long TENANT_ID = 1L;
  private static final Instant UPDATED_AT = Instant.parse("2026-12-12T10:00:00Z");

  private final WeidianPushInboxMapper inboxes = mock(WeidianPushInboxMapper.class);
  private final WeidianItemChangeApi changes = mock(WeidianItemChangeApi.class);
  private final EnabledTenantApi tenants = mock(EnabledTenantApi.class);

  private WeidianPushWorker worker;

  @BeforeAll
  static void initMybatisPlus() {
    var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
    TableInfoHelper.initTableInfo(assistant, WeidianPushInboxDO.class);
  }

  @BeforeEach
  void setUp() {
    worker =
        new WeidianPushWorker(
            inboxes, changes, tenants, Duration.ofMinutes(5), new DirectExecutor(), true);
    when(inboxes.selectById(INBOX_ID)).thenReturn(row(0));
    when(inboxes.update(isNull(), any())).thenReturn(1);
    when(inboxes.findNewerPending(any(), any(), any(), any())).thenReturn(null);
    when(tenants.enabledTenantIds()).thenReturn(List.of(TENANT_ID));
  }

  @Test
  void shouldNotQueryTheDatabase_whenTheWorkerIsDisabled() {
    WeidianPushWorker disabled =
        new WeidianPushWorker(
            inboxes, changes, tenants, Duration.ofMinutes(5), new DirectExecutor(), false);

    disabled.scheduled();
    disabled.run(null);

    verify(inboxes, never()).listDue(any(), any(), any(), anyInt());
    verify(tenants, never()).enabledTenantIds();
  }

  @Test
  void shouldMarkTheRowDoneWithTheTaskId() {
    when(changes.handle(INBOX_ID, TENANT_ID)).thenReturn(ChangeResult.done(500L));

    worker.processRow(INBOX_ID);

    verify(changes).handle(INBOX_ID, TENANT_ID);
    LambdaUpdateWrapper<WeidianPushInboxDO> result = recordedUpdate(1);
    assertThat(result.getParamNameValuePairs().values()).contains("done", 500L);
    assertThat(result.getSqlSet()).contains("processed_at");
  }

  @Test
  void shouldSupersedeAnOlderMessageOfTheSameItem() {
    when(inboxes.findNewerPending(TENANT_ID, "100", "9001", INBOX_ID)).thenReturn(99L);

    worker.processRow(INBOX_ID);

    verify(changes, never()).handle(anyLong(), anyLong());
    LambdaUpdateWrapper<WeidianPushInboxDO> result = recordedUpdate(1);
    assertThat(result.getParamNameValuePairs().values()).contains("ignored", "SUPERSEDED");
  }

  @Test
  void shouldSkipARowOfADisabledCompany() {
    when(tenants.enabledTenantIds()).thenReturn(List.of());

    worker.processRow(INBOX_ID);

    verify(inboxes, never()).update(isNull(), any());
    verify(changes, never()).handle(anyLong(), anyLong());
  }

  @Test
  void shouldSkipARowOfADisabledCompanyEvenWhenTheListReturnedIt() {
    when(inboxes.selectById(INBOX_ID)).thenReturn(row(0, 2L));
    when(tenants.enabledTenantIds()).thenReturn(List.of(TENANT_ID));

    worker.processRow(INBOX_ID);

    verify(inboxes, never()).update(isNull(), any());
    verify(changes, never()).handle(anyLong(), anyLong());
  }

  @Test
  void shouldDeferForThirtySeconds() {
    when(changes.handle(INBOX_ID, TENANT_ID)).thenReturn(ChangeResult.deferred());
    Instant before = Instant.now();

    worker.processRow(INBOX_ID);

    LambdaUpdateWrapper<WeidianPushInboxDO> result = recordedUpdate(1);
    assertThat(result.getParamNameValuePairs().values()).contains("deferred");
    Instant next = nextAttempt(result);
    assertThat(Duration.between(before, next))
        .isBetween(Duration.ofSeconds(29), Duration.ofSeconds(31));
  }

  @Test
  void shouldBackOffAFailedRow() {
    when(changes.handle(INBOX_ID, TENANT_ID)).thenReturn(ChangeResult.failed("微店接口调用失败"));
    Instant before = Instant.now();

    worker.processRow(INBOX_ID);

    LambdaUpdateWrapper<WeidianPushInboxDO> result = recordedUpdate(1);
    assertThat(result.getParamNameValuePairs().values()).contains("failed", "微店接口调用失败");
    Instant next = nextAttempt(result);
    assertThat(Duration.between(before, next))
        .isBetween(Duration.ofSeconds(9), Duration.ofSeconds(11));
  }

  @Test
  void shouldNotWriteBackWhenTheClaimWasLost() {
    when(inboxes.update(isNull(), any())).thenReturn(0);

    worker.processRow(INBOX_ID);

    verify(changes, never()).handle(anyLong(), anyLong());
    verify(inboxes, times(1)).update(isNull(), any());
  }

  @Test
  void shouldPassTheExpiredLeaseAndEnabledCompaniesWhenListingDueRows() {
    when(inboxes.listDue(any(), any(), any(), eq(WeidianPushWorker.POLL))).thenReturn(List.of());

    worker.poll();

    ArgumentCaptor<Instant> now = ArgumentCaptor.forClass(Instant.class);
    ArgumentCaptor<Instant> lease = ArgumentCaptor.forClass(Instant.class);
    ArgumentCaptor<java.util.Collection<Long>> companies =
        ArgumentCaptor.forClass(java.util.Collection.class);
    verify(inboxes)
        .listDue(now.capture(), lease.capture(), companies.capture(), eq(WeidianPushWorker.POLL));
    assertThat(Duration.between(lease.getValue(), now.getValue())).isEqualTo(Duration.ofMinutes(5));
    assertThat(companies.getValue()).containsExactly(TENANT_ID);
  }

  @Test
  void shouldNotQueryAtAllWhenNoCompanyIsEnabled() {
    when(tenants.enabledTenantIds()).thenReturn(List.of());

    worker.poll();

    verify(inboxes, never()).listDue(any(), any(), any(), anyInt());
  }

  @Test
  void shouldBackOffInTheSameStepsAsTheLinkIndexJob() {
    assertThat(WeidianPushWorker.backoff(1)).isEqualTo(Duration.ofSeconds(10));
    assertThat(WeidianPushWorker.backoff(2)).isEqualTo(Duration.ofSeconds(30));
    assertThat(WeidianPushWorker.backoff(3)).isEqualTo(Duration.ofMinutes(1));
    assertThat(WeidianPushWorker.backoff(4)).isEqualTo(Duration.ofMinutes(5));
    assertThat(WeidianPushWorker.backoff(5)).isEqualTo(Duration.ofMinutes(10));
  }

  @SuppressWarnings("unchecked")
  private LambdaUpdateWrapper<WeidianPushInboxDO> recordedUpdate(int index) {
    ArgumentCaptor<Wrapper<WeidianPushInboxDO>> captured = ArgumentCaptor.forClass(Wrapper.class);
    verify(inboxes, times(index + 1)).update(isNull(), captured.capture());
    return (LambdaUpdateWrapper<WeidianPushInboxDO>) captured.getAllValues().get(index);
  }

  private static Instant nextAttempt(LambdaUpdateWrapper<WeidianPushInboxDO> update) {
    return update.getParamNameValuePairs().values().stream()
        .filter(Instant.class::isInstance)
        .map(Instant.class::cast)
        .max(Instant::compareTo)
        .orElseThrow();
  }

  private static WeidianPushInboxDO row(int attempts) {
    return row(attempts, TENANT_ID);
  }

  private static WeidianPushInboxDO row(int attempts, long tenantId) {
    WeidianPushInboxDO row = new WeidianPushInboxDO();
    row.setId(INBOX_ID);
    row.setTenantId(tenantId);
    row.setSeq("t171_1");
    row.setSource("PUSH");
    row.setMsgType("weidian.item.change");
    row.setWeidianShopId("100");
    row.setItemId("9001");
    row.setChangeType(2);
    row.setPayload("{}");
    row.setStatus(WeidianPushWorker.RECEIVED);
    row.setAttempts(attempts);
    row.setNextAttemptAt(Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.MILLIS));
    row.setReceivedAt(Instant.now().minusSeconds(90));
    row.setCreateTime(Instant.now().minusSeconds(90));
    row.setUpdateTime(UPDATED_AT);
    return row;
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
}
