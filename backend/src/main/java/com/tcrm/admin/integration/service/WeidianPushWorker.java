package com.tcrm.admin.integration.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.tcrm.admin.integration.mapper.WeidianPushInboxMapper;
import com.tcrm.admin.integration.model.WeidianPushInboxDO;
import com.tcrm.admin.product.api.WeidianItemChangeApi;
import com.tcrm.admin.product.api.WeidianItemChangeApi.ChangeResult;
import com.tcrm.admin.shared.TenantScope;
import com.tcrm.admin.system.api.EnabledTenantApi;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Processes the Weidian push inbox (ADR-041 §5, task 171). A row is claimed with a conditional
 * {@code update_time} bump that doubles as the claim lease (the same rule as {@code
 * KolCleanupWorker}), older messages of the same shop item are marked {@code SUPERSEDED}, and the
 * product module does the locating, baseline comparison and task creation behind {@link
 * WeidianItemChangeApi}. Idle polls run every two seconds; a failed read backs off like {@code
 * LinkIndexSyncJob} and stays in the inbox for the next attempt. Disabled companies are skipped.
 */
@Component
public class WeidianPushWorker implements ApplicationRunner {
  private static final Logger LOG = LoggerFactory.getLogger(WeidianPushWorker.class);

  static final int POLL = 20;
  private static final int ERROR_MAX = 500;

  static final String RECEIVED = "received";
  static final String DEFERRED = "deferred";
  static final String PROCESSING = "processing";
  static final String DONE = "done";
  static final String IGNORED = "ignored";
  static final String FAILED = "failed";
  static final String SUPERSEDED = "SUPERSEDED";

  private static final List<String> PENDING_STATUSES =
      List.of(RECEIVED, DEFERRED, PROCESSING, FAILED);

  /** A deferred row (an unfinished task blocks it) is retried after this delay. */
  static final Duration DEFER_WINDOW = Duration.ofSeconds(30);

  private final WeidianPushInboxMapper inboxes;
  private final WeidianItemChangeApi changes;
  private final EnabledTenantApi tenants;
  private final Duration claimLease;
  private final ExecutorService executor;
  private final Set<Long> inFlight = ConcurrentHashMap.newKeySet();

  /** Background execution switch, initialized from {@code crm.weidian-push.enabled}. */
  private final AtomicBoolean scheduled;

  @Autowired
  public WeidianPushWorker(
      WeidianPushInboxMapper inboxes,
      WeidianItemChangeApi changes,
      EnabledTenantApi tenants,
      @Value("${crm.weidian-push.enabled:false}") boolean enabled,
      @Value("${crm.weidian-push.worker-threads:2}") int threads,
      @Value("${crm.weidian-push.worker-queue:200}") int queue,
      @Value("${crm.weidian-push.claim-lease-seconds:300}") int claimLeaseSeconds) {
    this(
        inboxes,
        changes,
        tenants,
        Duration.ofSeconds(Math.max(30, claimLeaseSeconds)),
        new ThreadPoolExecutor(
            Math.max(1, threads),
            Math.max(1, threads),
            0L,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(Math.max(1, queue)),
            namedThreads(),
            new ThreadPoolExecutor.CallerRunsPolicy()),
        enabled);
  }

  /** Test constructor with an injected executor. */
  WeidianPushWorker(
      WeidianPushInboxMapper inboxes,
      WeidianItemChangeApi changes,
      EnabledTenantApi tenants,
      Duration claimLease,
      ExecutorService executor,
      boolean enabled) {
    this.inboxes = inboxes;
    this.changes = changes;
    this.tenants = tenants;
    this.claimLease = claimLease;
    this.executor = executor;
    this.scheduled = new AtomicBoolean(enabled);
  }

  /**
   * False stops background execution: no two-second poll and no startup {@code poll()}; tests drive
   * {@link #processRow} themselves.
   */
  public void setScheduled(boolean enabled) {
    scheduled.set(enabled);
  }

  /** Two-second idle poll over due inbox rows. */
  @Scheduled(fixedDelay = 2_000)
  public void scheduled() {
    if (!scheduled.get()) {
      return;
    }
    poll();
  }

  /** Rows that were due before a restart are picked up immediately (claim leases still apply). */
  @Override
  public void run(ApplicationArguments args) {
    if (!scheduled.get()) {
      return;
    }
    poll();
  }

  @PreDestroy
  public void shutdown() {
    executor.shutdownNow();
  }

  /** One poll cycle; public so the integration tests can drive it instead of the scheduler. */
  public void poll() {
    // Filter in SQL, not after the batch: a disabled company's backlog must not fill the limit and
    // starve an enabled company (review, task 171).
    Set<Long> enabled = enabledTenants();
    if (enabled.isEmpty()) {
      return;
    }
    Instant now = Instant.now();
    Instant leaseExpired = now.minus(claimLease);
    List<WeidianPushInboxDO> due =
        TenantScope.callSystem(
            "find due Weidian push inbox rows",
            () -> inboxes.listDue(now, leaseExpired, enabled, POLL));
    for (WeidianPushInboxDO row : due) {
      submit(row.getId());
    }
  }

  /** Processes one inbox row synchronously in the calling thread; used by the integration tests. */
  public void processRow(long inboxId) {
    WeidianPushInboxDO row =
        TenantScope.callSystem(
            "load one Weidian push inbox row", () -> inboxes.selectById(inboxId));
    if (row == null || !enabledTenants().contains(row.getTenantId())) {
      return;
    }
    process(row);
  }

  void submit(long inboxId) {
    if (!inFlight.add(inboxId)) {
      return;
    }
    try {
      executor.execute(
          com.tcrm.admin.shared.TraceTask.capture(
              () -> {
                try {
                  processRow(inboxId);
                } finally {
                  inFlight.remove(inboxId);
                }
              }));
    } catch (RejectedExecutionException e) {
      inFlight.remove(inboxId);
    }
  }

  private void process(WeidianPushInboxDO row) {
    // Claim, supersede and write-back act by row id across companies, so they need system scope;
    // the product port below opens the row's company scope on top of it.
    TenantScope.runSystem("process one Weidian push inbox row", () -> processInSystem(row));
  }

  private void processInSystem(WeidianPushInboxDO row) {
    Instant claimedAt = tryClaim(row);
    if (claimedAt == null) {
      return;
    }
    if (row.getItemId() != null
        && !Integer.valueOf(WeidianItemChangeApi.CHANGE_DELETE).equals(row.getChangeType())
        && hasNewerPending(row)) {
      recordSuperseded(row, claimedAt);
      return;
    }
    ChangeResult result;
    try {
      result =
          TenantScope.callCompany(
              row.getTenantId(), () -> changes.handle(row.getId(), row.getTenantId()));
    } catch (RuntimeException e) {
      LOG.warn(
          "Weidian push row {} failed unexpectedly: {}", row.getId(), e.getClass().getSimpleName());
      result = ChangeResult.failed(errorText(e));
    }
    record(row, result, claimedAt);
  }

  /**
   * Claims a pending row by bumping {@code update_time}; wins only when it is still pending and
   * either matches the observed {@code update_time} or its lease expired. Returns the new {@code
   * update_time} (used as the guard when writing the result), or null when another worker owns the
   * row.
   */
  Instant tryClaim(WeidianPushInboxDO row) {
    // TIMESTAMPTZ(3) keeps milliseconds; truncate so the result guard compares equal.
    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    Instant leaseExpired = now.minus(claimLease);
    int updated =
        inboxes.update(
            null,
            new LambdaUpdateWrapper<WeidianPushInboxDO>()
                .eq(WeidianPushInboxDO::getId, row.getId())
                .in(WeidianPushInboxDO::getStatus, PENDING_STATUSES)
                .le(WeidianPushInboxDO::getNextAttemptAt, now)
                .and(
                    where ->
                        where
                            .eq(WeidianPushInboxDO::getUpdateTime, row.getUpdateTime())
                            .or()
                            .lt(WeidianPushInboxDO::getUpdateTime, leaseExpired))
                .set(WeidianPushInboxDO::getStatus, PROCESSING)
                .setSql("attempts = attempts + 1")
                .set(WeidianPushInboxDO::getUpdateTime, now));
    return updated == 1 ? now : null;
  }

  private boolean hasNewerPending(WeidianPushInboxDO row) {
    return inboxes.findNewerPending(
            row.getTenantId(), row.getWeidianShopId(), row.getItemId(), row.getId())
        != null;
  }

  private void recordSuperseded(WeidianPushInboxDO row, Instant claimedAt) {
    Instant now = Instant.now();
    inboxes.update(
        null,
        guard(row, claimedAt)
            .set(WeidianPushInboxDO::getStatus, IGNORED)
            .set(WeidianPushInboxDO::getResultReason, SUPERSEDED)
            .set(WeidianPushInboxDO::getProcessedAt, now)
            .set(WeidianPushInboxDO::getErrorMessage, null)
            .set(WeidianPushInboxDO::getUpdateTime, now));
  }

  private void record(WeidianPushInboxDO row, ChangeResult result, Instant claimedAt) {
    Instant now = Instant.now();
    LambdaUpdateWrapper<WeidianPushInboxDO> update = guard(row, claimedAt);
    switch (result.status()) {
      case DONE -> {
        update
            .set(WeidianPushInboxDO::getStatus, DONE)
            .set(WeidianPushInboxDO::getResultReason, result.reason())
            .set(WeidianPushInboxDO::getTaskId, result.taskId())
            .set(WeidianPushInboxDO::getProcessedAt, now)
            .set(WeidianPushInboxDO::getErrorMessage, null)
            .set(WeidianPushInboxDO::getNextAttemptAt, now);
      }
      case IGNORED -> {
        update
            .set(WeidianPushInboxDO::getStatus, IGNORED)
            .set(WeidianPushInboxDO::getResultReason, result.reason())
            .set(WeidianPushInboxDO::getTaskId, result.taskId())
            .set(WeidianPushInboxDO::getProcessedAt, now)
            .set(WeidianPushInboxDO::getErrorMessage, null)
            .set(WeidianPushInboxDO::getNextAttemptAt, now);
      }
      case DEFERRED -> {
        update
            .set(WeidianPushInboxDO::getStatus, DEFERRED)
            .set(WeidianPushInboxDO::getResultReason, null)
            .set(WeidianPushInboxDO::getTaskId, null)
            .set(WeidianPushInboxDO::getProcessedAt, null)
            .set(WeidianPushInboxDO::getErrorMessage, null)
            .set(WeidianPushInboxDO::getNextAttemptAt, now.plus(DEFER_WINDOW));
      }
      case FAILED -> {
        update
            .set(WeidianPushInboxDO::getStatus, FAILED)
            .set(WeidianPushInboxDO::getResultReason, null)
            .set(WeidianPushInboxDO::getTaskId, null)
            .set(WeidianPushInboxDO::getProcessedAt, null)
            .set(WeidianPushInboxDO::getErrorMessage, truncate(result.error(), ERROR_MAX))
            .set(WeidianPushInboxDO::getNextAttemptAt, now.plus(backoff(attempts(row))));
      }
      default -> throw new IllegalStateException("unknown change result: " + result.status());
    }
    update.set(WeidianPushInboxDO::getUpdateTime, now);
    inboxes.update(null, update);
  }

  private LambdaUpdateWrapper<WeidianPushInboxDO> guard(WeidianPushInboxDO row, Instant claimedAt) {
    return new LambdaUpdateWrapper<WeidianPushInboxDO>()
        .eq(WeidianPushInboxDO::getId, row.getId())
        .eq(WeidianPushInboxDO::getStatus, PROCESSING)
        .eq(WeidianPushInboxDO::getUpdateTime, claimedAt);
  }

  private static int attempts(WeidianPushInboxDO row) {
    return (row.getAttempts() == null ? 0 : row.getAttempts()) + 1;
  }

  /** Delay before the next try after {@code attempts} failures (the value already incremented). */
  static Duration backoff(int attempts) {
    return switch (attempts) {
      case 1 -> Duration.ofSeconds(10);
      case 2 -> Duration.ofSeconds(30);
      case 3 -> Duration.ofMinutes(1);
      case 4 -> Duration.ofMinutes(5);
      default -> Duration.ofMinutes(10);
    };
  }

  private static String errorText(Throwable error) {
    String text = error.getMessage();
    if (text == null || text.isBlank()) {
      text = error.getClass().getSimpleName();
    }
    String lower = text.toLowerCase();
    if (lower.contains("token") || lower.contains("secret")) {
      return "处理失败，请稍后重试";
    }
    return truncate(text.replaceAll("\\s+", " ").strip(), ERROR_MAX);
  }

  private static String truncate(String value, int max) {
    if (value == null) {
      return null;
    }
    return value.length() <= max ? value : value.substring(0, max);
  }

  private Set<Long> enabledTenants() {
    return TenantScope.callSystem(
        "Weidian push worker reads enabled companies",
        () -> Set.copyOf(tenants.enabledTenantIds()));
  }

  private static ThreadFactory namedThreads() {
    AtomicInteger sequence = new AtomicInteger();
    return work -> {
      Thread thread = new Thread(work, "weidian-push-" + sequence.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    };
  }
}
