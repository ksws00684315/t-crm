package com.tcrm.admin.product;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tcrm.admin.PostgresTestMigrations;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Schema of task 175 (ADR-041 §2/§3/§5): the two new {@code crm_product} columns, the three tables
 * for sync state and tasks, the push inbox, and the constraints the design relies on.
 */
@Tag("docker")
@Testcontainers
class ProductSyncSchemaMigrationIT {
  @Container
  static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer("postgres:17.11")
          .withDatabaseName("tcrm")
          .withUsername("tcrm")
          .withPassword(UUID.randomUUID().toString());

  private static JdbcTemplate jdbc;

  @BeforeAll
  static void migrate() {
    jdbc =
        new JdbcTemplate(
            new SimpleDriverDataSource(
                new org.postgresql.Driver(),
                POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(),
                POSTGRES.getPassword()));
    Flyway flyway =
        PostgresTestMigrations.configure()
            .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
            .load();
    flyway.migrate();
  }

  @Test
  void addsProductImagesAndStock() {
    assertColumn("crm_product", "images", "jsonb", "NO", "'[]'::jsonb");
    assertColumn("crm_product", "stock", "integer", "YES", null);

    insertProduct(17501, "T175-01", null);
    assertThat(
            jdbc.queryForObject(
                "SELECT images::text FROM crm_product WHERE id = 17501", String.class))
        .isEqualTo("[]");
    assertThat(jdbc.queryForObject("SELECT stock FROM crm_product WHERE id = 17501", Integer.class))
        .isNull();

    assertViolation(() -> insertProduct(17502, "T175-02", -1), "ck_crm_product_stock");
  }

  @Test
  void createsProductSkuTableWithPartialUniqueKey() {
    assertTable("crm_product_sku");
    assertColumns(
        "crm_product_sku",
        "id",
        "tenant_id",
        "product_id",
        "attr_key",
        "attr_values",
        "price",
        "stock",
        "image_url",
        "merchant_code",
        "sort",
        "create_by",
        "create_time",
        "update_by",
        "update_time",
        "is_deleted");
    assertColumn("crm_product_sku", "attr_key", "character varying", "NO", null);
    assertColumn("crm_product_sku", "attr_values", "jsonb", "NO", null);
    assertColumn("crm_product_sku", "price", "numeric", "NO", null);
    assertColumn("crm_product_sku", "stock", "integer", "NO", null);
    assertColumn("crm_product_sku", "image_url", "character varying", "YES", null);
    assertColumn("crm_product_sku", "merchant_code", "character varying", "YES", null);
    assertColumn("crm_product_sku", "sort", "integer", "NO", "0");
    assertColumn("crm_product_sku", "is_deleted", "boolean", "NO", "false");
    assertLength("crm_product_sku", "attr_key", 200);
    assertLength("crm_product_sku", "image_url", 512);
    assertLength("crm_product_sku", "merchant_code", 64);
    assertPrecision("crm_product_sku", "price", 14, 2);

    insertSku(17511, 17501, "颜色:黑色", 10, false);
    assertViolation(
        () -> insertSku(17512, 17501, "颜色:黑色", 10, false), "uk_crm_product_sku_product_key");
    insertSku(17513, 17501, "颜色:黑色", 10, true);
    insertSku(17515, 17501, "颜色:白色", 1, false);
    assertViolation(() -> insertSku(17514, 17501, "颜色:红色", -1, false), "ck_crm_product_sku_stock");
  }

  @Test
  void createsProductSyncStateTable() {
    assertTable("crm_product_sync_state");
    assertColumns(
        "crm_product_sync_state",
        "id",
        "tenant_id",
        "product_id",
        "revision",
        "source_synced_revision",
        "copy_synced_revision",
        "remote_snapshot",
        "sync_status",
        "copy_total",
        "copy_failed",
        "last_task_id",
        "last_synced_at",
        "last_error",
        "create_by",
        "create_time",
        "update_by",
        "update_time",
        "is_deleted",
        "detail_snapshot");
    assertColumn("crm_product_sync_state", "revision", "bigint", "NO", null);
    assertColumn("crm_product_sync_state", "source_synced_revision", "bigint", "NO", null);
    assertColumn("crm_product_sync_state", "copy_synced_revision", "bigint", "NO", null);
    assertColumn("crm_product_sync_state", "remote_snapshot", "jsonb", "YES", null);
    assertColumn("crm_product_sync_state", "sync_status", "character varying", "NO", null);
    assertColumn("crm_product_sync_state", "copy_total", "integer", "NO", "0");
    assertColumn("crm_product_sync_state", "copy_failed", "integer", "NO", "0");
    assertColumn("crm_product_sync_state", "is_deleted", "boolean", "NO", "false");
    assertColumn("crm_product_sync_state", "detail_snapshot", "jsonb", "YES", null);
    assertLength("crm_product_sync_state", "last_error", 500);

    insertState(17521, 17501, "SYNCED");
    assertViolation(() -> insertState(17522, 17501, "SYNCED"), "uk_crm_product_sync_state_product");
    assertViolation(() -> insertState(17523, 17502, "DONE"), "ck_crm_product_sync_state_status");
    insertStateWithCounts(17524, 17503, "PARTIAL_FAILED", 0, 1);
    assertThat(
            jdbc.queryForMap(
                "SELECT copy_total, copy_failed FROM crm_product_sync_state WHERE id = 17524"))
        .containsEntry("copy_total", 0)
        .containsEntry("copy_failed", 1);
    assertViolation(
        () -> insertStateWithCounts(17525, 17504, "FAILED", 0, -1),
        "ck_crm_product_sync_state_copy_failed");
  }

  @Test
  void keepsOneUnfinishedTaskPerProductAndChecksTaskValues() {
    assertTable("crm_product_sync_task");
    assertColumns(
        "crm_product_sync_task",
        "id",
        "tenant_id",
        "product_id",
        "trigger_type",
        "based_on_revision",
        "include_source",
        "status",
        "total_count",
        "success_count",
        "fail_count",
        "skip_count",
        "create_by",
        "create_time",
        "update_time",
        "started_at",
        "finished_at",
        "error_message");
    assertColumn("crm_product_sync_task", "trigger_type", "character varying", "NO", null);
    assertColumn("crm_product_sync_task", "include_source", "boolean", "NO", "false");
    assertColumn("crm_product_sync_task", "success_count", "integer", "NO", "0");
    assertColumn("crm_product_sync_task", "fail_count", "integer", "NO", "0");
    assertColumn("crm_product_sync_task", "skip_count", "integer", "NO", "0");
    assertColumn("crm_product_sync_task", "started_at", "timestamp with time zone", "YES", null);
    assertColumn("crm_product_sync_task", "finished_at", "timestamp with time zone", "YES", null);
    assertLength("crm_product_sync_task", "error_message", 500);

    insertTask(17531, 17501, "SYSTEM_EDIT", "pending");
    assertViolation(
        () -> insertTask(17532, 17501, "MANUAL", "processing"), "uk_crm_product_sync_task_active");
    insertTask(17533, 17501, "REFRESH", "completed");
    insertTask(17534, 17502, "MANUAL", "pending");
    assertViolation(
        () -> insertTask(17535, 17503, "IMPORT", "pending"), "ck_crm_product_sync_task_trigger");
    assertViolation(
        () -> insertTask(17536, 17503, "MANUAL", "done"), "ck_crm_product_sync_task_status");

    assertTable("crm_product_sync_task_item");
    assertColumns(
        "crm_product_sync_task_item",
        "id",
        "tenant_id",
        "task_id",
        "product_id",
        "target_type",
        "kol_item_id",
        "kol_id",
        "shop_id",
        "weidian_item_id",
        "status",
        "attempts",
        "next_attempt_at",
        "pushed_revision",
        "remote_snapshot",
        "error_message",
        "remark",
        "started_at",
        "finished_at",
        "create_time",
        "update_time");
    assertColumn("crm_product_sync_task_item", "status", "character varying", "NO", "'pending'");
    assertColumn("crm_product_sync_task_item", "attempts", "integer", "NO", "0");
    assertColumn(
        "crm_product_sync_task_item", "next_attempt_at", "timestamp with time zone", "NO", null);
    assertColumn("crm_product_sync_task_item", "remark", "character varying", "YES", null);
    assertLength("crm_product_sync_task_item", "weidian_item_id", 32);
    assertLength("crm_product_sync_task_item", "error_message", 500);
    assertLength("crm_product_sync_task_item", "remark", 500);

    insertItem(17541, 17531, "SOURCE", null, null, "1001");
    assertViolation(
        () -> insertItem(17542, 17531, "COPY", null, null, "1002"),
        "ck_crm_product_sync_task_item_target");
    insertItem(17543, 17531, "COPY", 17543L, 17544L, "1002");
    assertViolation(
        () -> insertItem(17544, 17531, "COPY", 17544L, 17545L, "1002"),
        "uk_crm_product_sync_task_item_target");
    assertViolation(
        () -> insertItem(17545, 17531, "SOURCE", null, null, "x1003"),
        "ck_crm_product_sync_task_item_weidian_id");
  }

  @Test
  void createsWeidianPushInboxWithGloballyUniqueSeq() {
    assertTable("crm_weidian_push_inbox");
    assertColumns(
        "crm_weidian_push_inbox",
        "id",
        "tenant_id",
        "seq",
        "source",
        "msg_type",
        "weidian_shop_id",
        "item_id",
        "change_type",
        "payload",
        "status",
        "attempts",
        "next_attempt_at",
        "result_reason",
        "task_id",
        "error_message",
        "received_at",
        "processed_at",
        "create_time",
        "update_time");
    assertColumn("crm_weidian_push_inbox", "seq", "character varying", "NO", null);
    assertColumn("crm_weidian_push_inbox", "source", "character varying", "NO", "'PUSH'");
    assertColumn("crm_weidian_push_inbox", "payload", "character varying", "NO", null);
    assertColumn("crm_weidian_push_inbox", "status", "character varying", "NO", "'received'");
    assertColumn("crm_weidian_push_inbox", "attempts", "integer", "NO", "0");
    assertColumn("crm_weidian_push_inbox", "change_type", "smallint", "YES", null);
    assertColumn("crm_weidian_push_inbox", "result_reason", "character varying", "YES", null);
    assertLength("crm_weidian_push_inbox", "seq", 64);
    assertLength("crm_weidian_push_inbox", "msg_type", 64);
    assertLength("crm_weidian_push_inbox", "weidian_shop_id", 32);
    assertLength("crm_weidian_push_inbox", "item_id", 32);
    assertLength("crm_weidian_push_inbox", "payload", 4000);
    assertLength("crm_weidian_push_inbox", "result_reason", 32);
    assertLength("crm_weidian_push_inbox", "error_message", 500);

    insertInbox(17551, 1, "t175-seq-1");
    assertViolation(() -> insertInbox(17552, 2, "t175-seq-1"), "uk_crm_weidian_push_inbox_seq");
    assertViolation(
        () -> insertInboxWith(17553, 1, "t175-seq-2", "new", null, null),
        "ck_crm_weidian_push_inbox_status");
    assertViolation(
        () -> insertInboxWith(17554, 1, "t175-seq-3", "received", "DONE", null),
        "ck_crm_weidian_push_inbox_result_reason");
    assertViolation(
        () -> insertInboxWith(17555, 1, "t175-seq-4", "received", null, 4),
        "ck_crm_weidian_push_inbox_change_type");
  }

  private static void assertTable(String table) {
    assertThat(
            jdbc.queryForObject("SELECT to_regclass('public." + table + "')::text", String.class))
        .isEqualTo(table);
  }

  private static void assertColumns(String table, String... columns) {
    List<String> actual =
        jdbc.queryForList(
            "SELECT column_name FROM information_schema.columns"
                + " WHERE table_schema = 'public' AND table_name = ? ORDER BY ordinal_position",
            String.class,
            table);
    assertThat(actual).containsExactly(columns);
  }

  private static void assertColumn(
      String table, String column, String dataType, String nullable, String defaultFragment) {
    var row =
        jdbc.queryForMap(
            "SELECT data_type, is_nullable, column_default FROM information_schema.columns"
                + " WHERE table_schema = 'public' AND table_name = ? AND column_name = ?",
            table,
            column);
    assertThat(row.get("data_type")).isEqualTo(dataType);
    assertThat(row.get("is_nullable")).isEqualTo(nullable);
    if (defaultFragment == null) {
      assertThat(row.get("column_default")).isNull();
    } else {
      assertThat((String) row.get("column_default")).contains(defaultFragment);
    }
  }

  private static void assertLength(String table, String column, int length) {
    assertThat(
            jdbc.queryForObject(
                "SELECT character_maximum_length FROM information_schema.columns"
                    + " WHERE table_schema = 'public' AND table_name = ? AND column_name = ?",
                Integer.class,
                table,
                column))
        .isEqualTo(length);
  }

  private static void assertPrecision(String table, String column, int precision, int scale) {
    var row =
        jdbc.queryForMap(
            "SELECT numeric_precision, numeric_scale FROM information_schema.columns"
                + " WHERE table_schema = 'public' AND table_name = ? AND column_name = ?",
            table,
            column);
    assertThat(row.get("numeric_precision")).isEqualTo(precision);
    assertThat(row.get("numeric_scale")).isEqualTo(scale);
  }

  private static void assertViolation(Runnable action, String constraint) {
    assertThatThrownBy(action::run)
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining(constraint);
  }

  private static void insertProduct(long id, String code, Integer stock) {
    jdbc.update(
        "INSERT INTO crm_product"
            + " (id, tenant_id, product_code, shop_id, weidian_item_id, name, price, stock,"
            + " create_time, update_time)"
            + " VALUES (?, 1, ?, 1, ?, 't175_product', 1, ?, now(), now())",
        id,
        code,
        Long.toString(id),
        stock);
  }

  private static void insertSku(
      long id, long productId, String attrKey, int stock, boolean deleted) {
    jdbc.update(
        "INSERT INTO crm_product_sku"
            + " (id, tenant_id, product_id, attr_key, attr_values, price, stock, is_deleted,"
            + " create_time, update_time)"
            + " VALUES (?, 1, ?, ?, '[{\"attrTitle\":\"颜色\",\"attrValue\":\"黑色\"}]'::jsonb,"
            + " 1, ?, ?, now(), now())",
        id,
        productId,
        attrKey,
        stock,
        deleted);
  }

  private static void insertState(long id, long productId, String status) {
    insertStateWithCounts(id, productId, status, 0, 0);
  }

  private static void insertStateWithCounts(
      long id, long productId, String status, int copyTotal, int copyFailed) {
    jdbc.update(
        "INSERT INTO crm_product_sync_state"
            + " (id, tenant_id, product_id, revision, source_synced_revision,"
            + " copy_synced_revision, sync_status, copy_total, copy_failed, create_time, update_time)"
            + " VALUES (?, 1, ?, 1, 1, 1, ?, ?, ?, now(), now())",
        id,
        productId,
        status,
        copyTotal,
        copyFailed);
  }

  private static void insertTask(long id, long productId, String trigger, String status) {
    jdbc.update(
        "INSERT INTO crm_product_sync_task"
            + " (id, tenant_id, product_id, trigger_type, based_on_revision, status, total_count,"
            + " create_time, update_time)"
            + " VALUES (?, 1, ?, ?, 1, ?, 1, now(), now())",
        id,
        productId,
        trigger,
        status);
  }

  private static void insertItem(
      long id, long taskId, String targetType, Long kolItemId, Long kolId, String weidianItemId) {
    jdbc.update(
        "INSERT INTO crm_product_sync_task_item"
            + " (id, tenant_id, task_id, product_id, target_type, kol_item_id, kol_id, shop_id,"
            + " weidian_item_id, next_attempt_at, create_time, update_time)"
            + " VALUES (?, 1, ?, 1, ?, ?, ?, 1, ?, now(), now(), now())",
        id,
        taskId,
        targetType,
        kolItemId,
        kolId,
        weidianItemId);
  }

  private static void insertInbox(long id, long tenantId, String seq) {
    insertInboxWith(id, tenantId, seq, "received", null, null);
  }

  private static void insertInboxWith(
      long id, long tenantId, String seq, String status, String resultReason, Integer changeType) {
    jdbc.update(
        "INSERT INTO crm_weidian_push_inbox"
            + " (id, tenant_id, seq, msg_type, weidian_shop_id, change_type, payload, status,"
            + " result_reason, next_attempt_at, received_at, create_time, update_time)"
            + " VALUES (?, ?, ?, 'weidian.item.change', '1', ?, '{}', ?, ?, now(), now(), now(),"
            + " now())",
        id,
        tenantId,
        seq,
        changeType,
        status,
        resultReason);
  }
}
