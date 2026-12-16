package com.tcrm.admin.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tcrm.admin.CompanySessions;
import com.tcrm.admin.FakeWeidian;
import com.tcrm.admin.TestWait;
import com.tcrm.admin.WeidianTestProperties;
import com.tcrm.admin.integration.mapper.WeidianPushInboxMapper;
import com.tcrm.admin.integration.model.WeidianPushInboxDO;
import com.tcrm.admin.integration.service.WeidianPushInboxRetentionJob;
import com.tcrm.admin.integration.service.WeidianPushWorker;
import com.tcrm.admin.order.service.OrderSyncCoordinator;
import com.tcrm.admin.product.service.ProductSyncRetentionJob;
import com.tcrm.admin.product.service.ProductSyncWorker;
import com.tcrm.admin.shared.TenantScope;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Task 171: processing Weidian item-change pushes against {@link FakeWeidian}. The worker never
 * writes to Weidian; the fake only serves {@code vdian.item.get}.
 */
@Tag("docker")
@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
class WeidianPushProcessingIT {
  private static final String PASSWORD = UUID.randomUUID().toString();
  private static final String TOKEN = "X-Admin-Token";
  private static final String WEIDIAN_SHOP_ID = "171001";
  private static final String ITEM_ID = "1719001";

  private static final FakeWeidian WEIDIAN = FakeWeidian.start();

  @Container
  static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer("postgres:17.11")
          .withDatabaseName("tcrm")
          .withUsername("tcrm")
          .withPassword(UUID.randomUUID().toString());

  @Container
  static final GenericContainer<?> REDIS =
      new GenericContainer<>("redis:7.4.5").withExposedPorts(6379);

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry r) {
    r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    r.add("spring.datasource.username", POSTGRES::getUsername);
    r.add("spring.datasource.password", POSTGRES::getPassword);
    r.add("spring.data.redis.host", REDIS::getHost);
    r.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    r.add("spring.data.redis.password", () -> "");
    r.add("crm.bootstrap.username", () -> "bootstrap");
    r.add("crm.bootstrap.password", () -> PASSWORD);
    r.add("crm.link.base-url", () -> "https://t.example.com");
    r.add("crm.kol-portal.base-url", () -> "https://kol.example.com");
    r.add("crm.link.click-consumer.enabled", () -> "false");
    r.add("crm.product-sync.enabled", () -> "true");
    r.add("crm.weidian-push.enabled", () -> "true");
    r.add("crm.weidian.qps", () -> "50");
    WeidianTestProperties.register(r, WEIDIAN.baseUrl() + "/api", WEIDIAN.baseUrl());
  }

  private final MockMvc mvc;
  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  private final WeidianPushWorker worker;
  private final ProductSyncWorker productSyncWorker;
  private final OrderSyncCoordinator orderSync;
  private final ProductSyncRetentionJob taskRetention;
  private final WeidianPushInboxRetentionJob inboxRetention;
  private final WeidianPushInboxMapper inboxes;

  @Autowired
  WeidianPushProcessingIT(
      MockMvc mvc,
      JdbcTemplate jdbc,
      ObjectMapper json,
      WeidianPushWorker worker,
      ProductSyncWorker productSyncWorker,
      OrderSyncCoordinator orderSync,
      ProductSyncRetentionJob taskRetention,
      WeidianPushInboxRetentionJob inboxRetention,
      WeidianPushInboxMapper inboxes) {
    this.mvc = mvc;
    this.jdbc = jdbc;
    this.json = json;
    this.worker = worker;
    this.productSyncWorker = productSyncWorker;
    this.orderSync = orderSync;
    this.taskRetention = taskRetention;
    this.inboxRetention = inboxRetention;
    this.inboxes = inboxes;
  }

  private String adminToken;

  @BeforeEach
  void setUp() throws Exception {
    worker.setScheduled(false);
    productSyncWorker.setScheduled(false);
    orderSync.setScheduled(false);
    jdbc.update("DELETE FROM crm_weidian_push_inbox");
    jdbc.update("DELETE FROM crm_product_update_log");
    jdbc.update("DELETE FROM crm_product_sync_task_item");
    jdbc.update("DELETE FROM crm_product_sync_task");
    jdbc.update("DELETE FROM crm_product_sync_state");
    jdbc.update("DELETE FROM crm_product_sku");
    jdbc.update("DELETE FROM crm_kol_item");
    jdbc.update("DELETE FROM crm_product");
    jdbc.update("DELETE FROM crm_weidian_shop_auth");
    jdbc.update("DELETE FROM crm_weidian_app");
    jdbc.update("DELETE FROM crm_shop");
    jdbc.update("DELETE FROM sys_user WHERE username <> 'bootstrap'");
    jdbc.update("DELETE FROM sys_user_tenant WHERE user_id NOT IN (SELECT id FROM sys_user)");
    jdbc.update("DELETE FROM sys_tenant WHERE id = 1710002");
    WEIDIAN.reset();
    adminToken = CompanySessions.companyAdmin(mvc, json, PASSWORD);
  }

  @AfterEach
  void tearDown() {
    jdbc.update("DELETE FROM crm_weidian_push_inbox");
    jdbc.update("DELETE FROM crm_product_sync_task_item");
    jdbc.update("DELETE FROM crm_product_sync_task");
    worker.setScheduled(true);
    productSyncWorker.setScheduled(true);
    orderSync.setScheduled(true);
    WEIDIAN.assertProtocol();
  }

  @Test
  void shouldWriteTheWeidianChangeAndCreateACopyTask() throws Exception {
    createTrackedProduct();
    ObjectNode item = WEIDIAN.simpleItem(ITEM_ID, WEIDIAN_SHOP_ID, "t171_商品", "10.00", 3, true);
    item.putArray("skus");
    refresh(productId);

    item.put("item_name", "t171_微店改名");
    long inboxId = insertInbox(1710001L, "t171_change_1", 2, "received", -1);

    worker.processRow(inboxId);

    Map<String, Object> row = inbox(inboxId);
    assertThat(row.get("status")).isEqualTo("done");
    assertThat(row.get("task_id")).isNotNull();
    assertThat(row.get("processed_at")).isNotNull();
    assertThat(productName()).isEqualTo("t171_微店改名");
    assertThat(stateLong("revision")).isEqualTo(2L);
    assertThat(stateLong("source_synced_revision")).isEqualTo(2L);
    assertThat(stateLong("copy_synced_revision")).isEqualTo(1L);
    assertThat(stateString("sync_status")).isEqualTo("SYNCING");

    long taskId = ((Number) row.get("task_id")).longValue();
    Map<String, Object> task =
        jdbc.queryForMap(
            "SELECT trigger_type, include_source, total_count FROM crm_product_sync_task"
                + " WHERE id = ?",
            taskId);
    assertThat(task.get("trigger_type")).isEqualTo("WEIDIAN_CHANGE");
    assertThat(task.get("include_source")).isEqualTo(false);
    assertThat(task.get("total_count")).isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT target_type FROM crm_product_sync_task_item WHERE task_id = ?",
                String.class,
                taskId))
        .isEqualTo("COPY");
    assertThat(WEIDIAN.count("vdian.item.update")).isZero();
    assertThat(WEIDIAN.count("vdian.item.stock.update")).isZero();
  }

  @Test
  void shouldIgnoreAStockOnlyChangeAndCreateNoTask() throws Exception {
    createTrackedProduct();
    ObjectNode item = WEIDIAN.simpleItem(ITEM_ID, WEIDIAN_SHOP_ID, "t171_商品", "10.00", 3, true);
    item.putArray("skus");
    refresh(productId);

    item.put("stock", 1);
    long inboxId = insertInbox(1710002L, "t171_stock_1", 2, "received", -1);

    worker.processRow(inboxId);

    Map<String, Object> row = inbox(inboxId);
    assertThat(row.get("status")).isEqualTo("ignored");
    assertThat(row.get("result_reason")).isEqualTo("NO_RELEVANT_CHANGE");
    assertThat(productStock()).isEqualTo(3);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_product_sync_task", Integer.class))
        .isZero();
  }

  @Test
  void shouldDeferWhileAnUnfinishedTaskExists() throws Exception {
    createTrackedProduct();
    WEIDIAN.simpleItem(ITEM_ID, WEIDIAN_SHOP_ID, "t171_商品", "10.00", 3, true).putArray("skus");
    refresh(productId);
    jdbc.update(
        "INSERT INTO crm_product_sync_task(id, tenant_id, product_id, trigger_type,"
            + " based_on_revision, include_source, status, total_count, success_count, fail_count,"
            + " skip_count, create_time, update_time)"
            + " VALUES (1715001, 1, ?, 'SYSTEM_EDIT', 1, TRUE, 'pending', 1, 0, 0, 0, now(), now())",
        productId);
    long inboxId = insertInbox(1710003L, "t171_defer_1", 2, "received", -1);

    worker.processRow(inboxId);

    Map<String, Object> row = inbox(inboxId);
    assertThat(row.get("status")).isEqualTo("deferred");
    assertThat(row.get("processed_at")).isNull();
    Double seconds =
        jdbc.queryForObject(
            "SELECT EXTRACT(EPOCH FROM (next_attempt_at - now())) FROM crm_weidian_push_inbox"
                + " WHERE id = ?",
            Double.class,
            inboxId);
    assertThat(seconds).isGreaterThan(20.0);
  }

  @Test
  void shouldCreateAConflictTaskWithOnlyTheSourceDetail() throws Exception {
    createTrackedProduct();
    ObjectNode conflictItem =
        WEIDIAN.simpleItem(ITEM_ID, WEIDIAN_SHOP_ID, "t171_商品", "10.00", 3, true);
    conflictItem.putArray("skus");
    refresh(productId);
    // An operator edit that has not been pushed yet: revision ahead of source_synced_revision.
    jdbc.update(
        "UPDATE crm_product_sync_state SET revision = 2, source_synced_revision = 1,"
            + " sync_status = 'PENDING' WHERE product_id = ?",
        productId);
    conflictItem.put("item_name", "t171_微店改名");
    long inboxId = insertInbox(1710004L, "t171_conflict_1", 2, "received", -1);

    worker.processRow(inboxId);

    Map<String, Object> row = inbox(inboxId);
    assertThat(row.get("status")).isEqualTo("done");
    long taskId = ((Number) row.get("task_id")).longValue();
    Map<String, Object> task =
        jdbc.queryForMap(
            "SELECT status, total_count, skip_count FROM crm_product_sync_task WHERE id = ?",
            taskId);
    assertThat(task.get("status")).isEqualTo("conflict");
    assertThat(task.get("total_count")).isEqualTo(1);
    assertThat(task.get("skip_count")).isEqualTo(1);
    Map<String, Object> detail =
        jdbc.queryForMap(
            "SELECT target_type, status, remote_snapshot->>'name' AS name"
                + " FROM crm_product_sync_task_item WHERE task_id = ?",
            taskId);
    assertThat(detail.get("target_type")).isEqualTo("SOURCE");
    assertThat(detail.get("status")).isEqualTo("skipped");
    assertThat(detail.get("name")).isEqualTo("t171_微店改名");
    assertThat(productName()).isEqualTo("t171_商品");
    assertThat(stateString("sync_status")).isEqualTo("CONFLICT");
  }

  @Test
  void shouldSupersedeAnOlderMessageOfTheSameItem() throws Exception {
    createTrackedProduct();
    ObjectNode item = WEIDIAN.simpleItem(ITEM_ID, WEIDIAN_SHOP_ID, "t171_商品", "10.00", 3, true);
    item.putArray("skus");
    refresh(productId);
    item.put("item_name", "t171_微店改名");
    long older = insertInbox(1710005L, "t171_seq_old", 2, "received", -1);
    long newer = insertInbox(1710006L, "t171_seq_new", 2, "received", -1);

    worker.processRow(older);
    worker.processRow(newer);

    assertThat(inbox(older).get("status")).isEqualTo("ignored");
    assertThat(inbox(older).get("result_reason")).isEqualTo("SUPERSEDED");
    assertThat(inbox(newer).get("status")).isEqualTo("done");
  }

  @Test
  void shouldNotLetADisabledCompanyBacklogFillTheBatch() throws Exception {
    jdbc.update(
        "INSERT INTO sys_tenant(id, tenant_code, name, status, edition, create_time, update_time)"
            + " VALUES (1710002, 't171-disabled', 't171 停用公司', 0, 'DISTRIBUTION', now(), now())");
    for (int i = 1; i <= 25; i++) {
      insertInbox(
          1719030000L + i,
          "t171_off_" + i,
          1710002L,
          "1719900001",
          "1710009" + i,
          2,
          "received",
          -1);
    }
    long enabled =
        insertInbox(1719030099L, "t171_on", 1L, "171001", "171000999", 3, "received", -1);
    Instant now = Instant.now();
    List<WeidianPushInboxDO> due = dueRows(now, now.minusSeconds(300), Set.of(1L));

    assertThat(due).extracting(WeidianPushInboxDO::getId).containsExactly(enabled);

    worker.poll();
    TestWait.until(
        Duration.ofSeconds(10),
        () -> "ignored".equals(inbox(enabled).get("status")),
        "the enabled company's row was not processed");
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM crm_weidian_push_inbox"
                    + " WHERE tenant_id = 1710002 AND status = 'received'",
                Integer.class))
        .isEqualTo(25);
  }

  @Test
  void shouldSurfaceTheNewestMessageAfterOlderRowsAreRetired() {
    for (int i = 1; i <= 25; i++) {
      insertInbox(1719040000L + i, "t171_batch_" + i, 1L, "171001", "171000777", 2, "received", -1);
    }
    long newest =
        insertInbox(1719040026L, "t171_batch_new", 1L, "171001", "171000777", 2, "received", -1);
    Instant now = Instant.now();
    Instant lease = now.minusSeconds(300);

    List<WeidianPushInboxDO> first = dueRows(now, lease, Set.of(1L));
    assertThat(first).hasSize(20);
    assertThat(first).extracting(WeidianPushInboxDO::getId).doesNotContain(newest);
    // The worker retires each older message of the item as superseded when it claims it.
    for (WeidianPushInboxDO row : first) {
      jdbc.update(
          "UPDATE crm_weidian_push_inbox SET status = 'ignored', result_reason = 'SUPERSEDED',"
              + " processed_at = now(), update_time = now() WHERE id = ?",
          row.getId());
    }

    List<WeidianPushInboxDO> second = dueRows(now, lease, Set.of(1L));
    assertThat(second).hasSize(6);
    assertThat(second.getLast().getId()).isEqualTo(newest);
  }

  @Test
  void shouldDeleteOnlyRecordsOlderThanTheRetention() throws Exception {
    jdbc.update(
        "INSERT INTO crm_weidian_push_inbox(id, tenant_id, seq, source, msg_type, weidian_shop_id,"
            + " item_id, change_type, payload, status, attempts, next_attempt_at, received_at,"
            + " create_time, update_time)"
            + " VALUES (1719010001, 1, 't171_ret_old', 'PUSH', 'weidian.item.change', '171001',"
            + " '171000001', 2, '{}', 'ignored', 1, now(), now() - interval '31 days',"
            + " now() - interval '31 days', now() - interval '31 days')");
    jdbc.update(
        "INSERT INTO crm_weidian_push_inbox(id, tenant_id, seq, source, msg_type, weidian_shop_id,"
            + " item_id, change_type, payload, status, attempts, next_attempt_at, received_at,"
            + " create_time, update_time)"
            + " VALUES (1719010002, 1, 't171_ret_new', 'PUSH', 'weidian.item.change', '171001',"
            + " '171000002', 2, '{}', 'ignored', 1, now(), now(), now(), now())");
    jdbc.update(
        "INSERT INTO crm_product_sync_task(id, tenant_id, product_id, trigger_type,"
            + " based_on_revision, include_source, status, total_count, success_count, fail_count,"
            + " skip_count, create_time, update_time, finished_at)"
            + " VALUES (1719510001, 1, 1711001, 'SYSTEM_EDIT', 1, TRUE, 'completed', 1, 1, 0, 0,"
            + " now() - interval '181 days', now() - interval '181 days',"
            + " now() - interval '181 days')");
    jdbc.update(
        "INSERT INTO crm_product_sync_task_item(id, tenant_id, task_id, product_id, target_type,"
            + " shop_id, weidian_item_id, status, attempts, next_attempt_at, create_time, update_time)"
            + " VALUES (1719510002, 1, 1719510001, 1711001, 'SOURCE', 1, '1711001', 'success', 1,"
            + " now(), now() - interval '181 days', now() - interval '181 days')");
    jdbc.update(
        "INSERT INTO crm_product_sync_task(id, tenant_id, product_id, trigger_type,"
            + " based_on_revision, include_source, status, total_count, success_count, fail_count,"
            + " skip_count, create_time, update_time, finished_at)"
            + " VALUES (1719510003, 1, 1711001, 'SYSTEM_EDIT', 1, TRUE, 'completed', 1, 1, 0, 0,"
            + " now(), now(), now())");
    jdbc.update(
        "INSERT INTO crm_product_sync_task_item(id, tenant_id, task_id, product_id, target_type,"
            + " shop_id, weidian_item_id, status, attempts, next_attempt_at, create_time, update_time)"
            + " VALUES (1719510004, 1, 1719510003, 1711001, 'SOURCE', 1, '1711002', 'success', 1,"
            + " now(), now(), now())");

    taskRetention.run();
    inboxRetention.run();

    assertThat(count("crm_weidian_push_inbox", 1719010001L)).isZero();
    assertThat(count("crm_weidian_push_inbox", 1719010002L)).isOne();
    assertThat(count("crm_product_sync_task", 1719510001L)).isZero();
    assertThat(count("crm_product_sync_task_item", 1719510002L)).isZero();
    assertThat(count("crm_product_sync_task", 1719510003L)).isOne();
    assertThat(count("crm_product_sync_task_item", 1719510004L)).isOne();
  }

  private long productId;

  private void createTrackedProduct() throws Exception {
    long shopId = createShop("t171_店铺");
    authorize(shopId);
    productId = 1711001L;
    jdbc.update(
        "INSERT INTO crm_product(id, tenant_id, product_code, shop_id, weidian_item_id, name,"
            + " image_url, images, price, price_currency, status, stock, create_time, update_time)"
            + " VALUES (?, 1, ?, ?, ?, 't171_商品', ?, '[]'::jsonb, 10.00, 'CNY', 1, 3, now(),"
            + " now())",
        productId,
        "P" + productId,
        shopId,
        ITEM_ID,
        "https://wd-test.geilicdn.com/" + ITEM_ID + "-a.jpg");
    jdbc.update(
        "INSERT INTO crm_kol_item(id, tenant_id, kol_id, product_id, shop_id, weidian_item_id,"
            + " link_code, source, valid_from, create_time, update_time)"
            + " VALUES (1711002, 1, 1717001, ?, ?, '1717001', 'KPL-000171000001', 'IMPORT', now(),"
            + " now(), now())",
        productId,
        shopId);
  }

  private long createShop(String name) throws Exception {
    MvcResult result =
        mvc.perform(
                post("/admin-api/product/shops")
                    .header(TOKEN, adminToken)
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .content(
                        "{\"shopName\":\""
                            + name
                            + "\",\"channel\":\"WEIDIAN\",\"weidianShopId\":\""
                            + WEIDIAN_SHOP_ID
                            + "\"}"))
            .andExpect(status().isOk())
            .andReturn();
    return Long.parseLong(
        json.readTree(result.getResponse().getContentAsString()).path("data").path("id").asText());
  }

  private void authorize(long shopId) throws Exception {
    WEIDIAN.stubItemList(WEIDIAN_SHOP_ID);
    mvc.perform(
            put("/admin-api/integration/weidian/shops/" + shopId + "/self-use")
                .header(TOKEN, adminToken)
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"appKey\":\"t171-app\",\"appSecret\":\"t171-secret\"}"))
        .andExpect(status().isOk());
  }

  private void refresh(long id) throws Exception {
    mvc.perform(
            post("/admin-api/product/products/" + id + "/remote-refreshes")
                .header(TOKEN, adminToken))
        .andExpect(status().isOk());
  }

  /** {@code listDue} reads across companies, so it runs in the same system scope as the worker. */
  private List<WeidianPushInboxDO> dueRows(Instant now, Instant leaseExpired, Set<Long> tenantIds) {
    return TenantScope.callSystem(
        "find due Weidian push inbox rows",
        () -> inboxes.listDue(now, leaseExpired, tenantIds, 20));
  }

  private long insertInbox(long id, String seq, int changeType, String status, int secondsFromNow) {
    return insertInbox(id, seq, 1L, WEIDIAN_SHOP_ID, ITEM_ID, changeType, status, secondsFromNow);
  }

  private long insertInbox(
      long id,
      String seq,
      long tenantId,
      String weidianShopId,
      String itemId,
      int changeType,
      String status,
      int secondsFromNow) {
    jdbc.update(
        "INSERT INTO crm_weidian_push_inbox(id, tenant_id, seq, source, msg_type, weidian_shop_id,"
            + " item_id, change_type, payload, status, attempts, next_attempt_at, received_at,"
            + " create_time, update_time)"
            + " VALUES (?, ?, ?, 'PUSH', 'weidian.item.change', ?, ?, ?, '{}', ?, 0,"
            + " now() + (? * interval '1 second'), now(), now(), now())",
        id,
        tenantId,
        seq,
        weidianShopId,
        itemId,
        changeType,
        status,
        secondsFromNow);
    return id;
  }

  private int count(String table, long id) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM " + table + " WHERE id = ?", Integer.class, id);
  }

  private Map<String, Object> inbox(long id) {
    return jdbc.queryForMap(
        "SELECT status, result_reason, task_id, processed_at, next_attempt_at"
            + " FROM crm_weidian_push_inbox WHERE id = ?",
        id);
  }

  private String productName() {
    return jdbc.queryForObject(
        "SELECT name FROM crm_product WHERE id = ?", String.class, productId);
  }

  private Integer productStock() {
    return jdbc.queryForObject(
        "SELECT stock FROM crm_product WHERE id = ?", Integer.class, productId);
  }

  private long stateLong(String column) {
    return jdbc.queryForObject(
        "SELECT " + column + " FROM crm_product_sync_state WHERE product_id = ?",
        Long.class,
        productId);
  }

  private String stateString(String column) {
    return jdbc.queryForObject(
        "SELECT " + column + " FROM crm_product_sync_state WHERE product_id = ?",
        String.class,
        productId);
  }
}
