package com.tcrm.admin.product;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tcrm.admin.ChainScheduler;
import com.tcrm.admin.CompanySessions;
import com.tcrm.admin.FakeWeidian;
import com.tcrm.admin.WeidianTestProperties;
import com.tcrm.admin.product.service.ProductSyncWorker;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Task 168: refresh from Weidian against {@link FakeWeidian}, plus the list {@code syncStatus}
 * filter and the new detail fields. Every Weidian call goes to the fake; no real shop is used.
 */
@Tag("docker")
@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
@Import(ChainScheduler.class)
class ProductSyncIT {
  private static final String PASSWORD = UUID.randomUUID().toString();
  private static final String TOKEN = "X-Admin-Token";
  private static final String BASE = "/admin-api/product/products";
  private static final String SHOP_WEIDIAN_ID = "168001";
  private static final String ITEM_NOT_FOUND =
      "{\"status\":{\"status_code\":21001,\"status_reason\":\"item not found\"}}";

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
    r.add("crm.weidian.qps", () -> "50");
    WeidianTestProperties.register(r, WEIDIAN.baseUrl() + "/api", WEIDIAN.baseUrl());
  }

  private final MockMvc mvc;
  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  private final ProductSyncWorker worker;

  @Autowired
  ProductSyncIT(MockMvc mvc, JdbcTemplate jdbc, ObjectMapper json, ProductSyncWorker worker) {
    this.mvc = mvc;
    this.jdbc = jdbc;
    this.json = json;
    this.worker = worker;
  }

  private String adminToken;

  @BeforeEach
  void resetData() throws Exception {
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
    WEIDIAN.reset();
    adminToken = CompanySessions.companyAdmin(mvc, json, PASSWORD);
  }

  @AfterEach
  void assertNoUnexpectedWeidianCall() {
    jdbc.update("DELETE FROM crm_product_sync_task_item");
    jdbc.update("DELETE FROM crm_product_sync_task");
    WEIDIAN.assertProtocol();
  }

  @Test
  void shouldWriteNoSkuItemAndBaseline_whenRefreshed() throws Exception {
    long shopId = createShop("t168_无型号店");
    authorize(shopId);
    long productId = insertProduct(shopId, "910001", "t168_旧名称", "https://img.test/old.jpg");
    // An item explicitly without SKUs; a missing skus field is the unreadable case.
    WEIDIAN.simpleItem("910001", SHOP_WEIDIAN_ID, "t168_新名称", "20.00", 7, false).putArray("skus");

    JsonNode data = refresh(productId);

    assertThat(data.path("name").asText()).isEqualTo("t168_新名称");
    assertThat(data.path("price").asText()).isEqualTo("20.00");
    assertThat(data.path("status").asInt()).isZero();
    assertThat(data.path("stock").asInt()).isEqualTo(7);
    assertThat(data.path("images").get(0).asText())
        .isEqualTo("https://wd-test.geilicdn.com/910001-a.jpg");
    assertThat(data.path("imageUrl").asText())
        .isEqualTo("https://wd-test.geilicdn.com/910001-a.jpg");
    assertThat(data.path("syncStatus").asText()).isEqualTo("SYNCED");
    assertThat(data.path("remoteLoaded").asBoolean()).isTrue();
    assertThat(data.path("revision").asText()).isEqualTo("1");
    assertThat(data.path("copyTotal").asInt()).isZero();
    assertThat(data.path("skus")).isEmpty();

    assertThat(
            jdbc.queryForObject(
                "SELECT revision FROM crm_product_sync_state WHERE product_id = ?",
                Long.class,
                productId))
        .isEqualTo(1L);
    assertThat(
            jdbc.queryForObject(
                "SELECT source_synced_revision FROM crm_product_sync_state WHERE product_id = ?",
                Long.class,
                productId))
        .isEqualTo(1L);
    assertThat(
            jdbc.queryForObject(
                "SELECT copy_synced_revision FROM crm_product_sync_state WHERE product_id = ?",
                Long.class,
                productId))
        .isEqualTo(1L);
    assertThat(
            jdbc.queryForObject(
                "SELECT remote_snapshot->>'name' FROM crm_product_sync_state WHERE product_id = ?",
                String.class,
                productId))
        .isEqualTo("t168_新名称");
    assertThat(
            jdbc.queryForObject(
                "SELECT jsonb_array_length(images) FROM crm_product WHERE id = ?",
                Integer.class,
                productId))
        .isEqualTo(1);
    // The list query reads the JSONB image array through the custom page SQL.
    JsonNode row = listOne("SYNCED");
    assertThat(row.path("images").get(0).asText())
        .isEqualTo("https://wd-test.geilicdn.com/910001-a.jpg");
    assertThat(row.path("stock").asInt()).isEqualTo(7);
  }

  @Test
  void shouldTreatAResponseWithoutSkusFieldAsNoModelComplete() throws Exception {
    long shopId = createShop("t1217_无型号店");
    authorize(shopId);
    long productId = insertProduct(shopId, "948001", "t1217_旧名称", "https://img.test/old.jpg");
    WEIDIAN.simpleItem("948001", SHOP_WEIDIAN_ID, "t1217_无型号新名", "20.00", 7, true);

    JsonNode data = refresh(productId);

    assertThat(data.path("name").asText()).isEqualTo("t1217_无型号新名");
    assertThat(data.path("syncStatus").asText()).isEqualTo("SYNCED");
    assertThat(data.path("remoteLoaded").asBoolean()).isTrue();
    assertThat(data.path("lastError").isNull()).isTrue();
    assertThat(
            jdbc.queryForObject(
                "SELECT remote_snapshot->>'skusAbsent' FROM crm_product_sync_state"
                    + " WHERE product_id = ?",
                String.class,
                productId))
        .isEqualTo("true");
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM crm_product_sync_task WHERE product_id = ?",
                Integer.class,
                productId))
        .isZero();
  }

  @Test
  void shouldMarkFirstAccessMissingAttrListFailed_andAllowOnlyStatusChange() throws Exception {
    long shopId = createShop("t1217_缺属性店");
    authorize(shopId);
    long productId = insertProduct(shopId, "948002", "t1217_缺属性", "https://img.test/old.jpg");
    ObjectNode item = WEIDIAN.simpleItem("948002", SHOP_WEIDIAN_ID, "t1217_缺属性", "20.00", 0, true);
    var skus = item.putArray("skus");
    for (int index = 0; index < 24; index++) {
      skus.addObject()
          .put("id", Integer.toString(8001 + index))
          .put("attr_ids", Integer.toString(7001 + index))
          .put("price", "20.00")
          .put("stock", 5);
    }

    JsonNode data = refresh(productId);

    assertThat(data.path("syncStatus").asText()).isEqualTo("FAILED");
    assertThat(data.path("remoteLoaded").asBoolean()).isFalse();
    assertThat(data.path("lastError").asText())
        .contains("attrList", "重新保存型号")
        .doesNotContainIgnoringCase("token")
        .doesNotContainIgnoringCase("secret");
    assertThat(data.path("lastError").asText().length()).isLessThanOrEqualTo(500);
    assertThat(
            jdbc.queryForObject(
                "SELECT remote_snapshot->>'incompleteModels' FROM crm_product_sync_state"
                    + " WHERE product_id = ?",
                String.class,
                productId))
        .isEqualTo("true");
    assertThat(
            jdbc.queryForObject(
                "SELECT remote_snapshot->>'readCount' FROM crm_product_sync_state"
                    + " WHERE product_id = ?",
                String.class,
                productId))
        .isEqualTo("24");
    assertThat(
            jdbc.queryForObject(
                "SELECT remote_snapshot->>'readStock' FROM crm_product_sync_state"
                    + " WHERE product_id = ?",
                String.class,
                productId))
        .isEqualTo("120");
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM crm_product_sync_task WHERE product_id = ?",
                Integer.class,
                productId))
        .isZero();
    assertThat(WEIDIAN.count("vdian.item.update")).isZero();

    editRequest(productId, 1, "t1217_改动", List.of("https://img.test/old.jpg"), "20.00", 1, null)
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.errorCode").value("PRODUCT_REMOTE_NOT_LOADED"));
    // Status alone goes through weidian.item.onSale, so an incomplete model baseline no longer
    // blocks it (issue #370); editing and full sync stay refused.
    mvc.perform(
            put(BASE + "/" + productId + "/status")
                .header(TOKEN, adminToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":0}"))
        .andExpect(status().isOk());
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM crm_product_sync_task WHERE product_id = ?",
                Integer.class,
                productId))
        .isEqualTo(1);
    mvc.perform(
            post("/admin-api/product/products/" + productId + "/syncs").header(TOKEN, adminToken))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.errorCode").value("PRODUCT_REMOTE_NOT_LOADED"));
    assertThat(WEIDIAN.count("vdian.item.update")).isZero();
    assertThat(WEIDIAN.count("vdian.item.stock.update")).isZero();
  }

  @Test
  void shouldPushStatusOnlyThroughOnSale_whenTheBaselineModelsAreIncomplete() throws Exception {
    long shopId = createShop("t370_缺属性上下架店", "370001");
    authorize(shopId, "370001");
    WEIDIAN.allowWrite("weidian.item.onSale");
    ObjectNode item = WEIDIAN.simpleItem("937001", "370001", "t370_缺属性", "20.00", 5, true);
    item.putArray("skus")
        .addObject()
        .put("id", "8001")
        .put("attr_ids", "7001")
        .put("price", "20.00")
        .put("stock", 5);
    long productId = insertProduct(shopId, "937001", "t370_缺属性", "https://img.test/old.jpg");
    long revision = refresh(productId).path("revision").asLong();
    assertThat(stateString(productId, "sync_status")).isEqualTo("FAILED");

    mvc.perform(
            put(BASE + "/" + productId + "/status")
                .header(TOKEN, adminToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":0}"))
        .andExpect(status().isOk());
    long taskId = pendingTaskId(productId);
    worker.processTask(taskId);

    assertThat(taskStatus(taskId)).isEqualTo("completed");
    assertThat(WEIDIAN.count("weidian.item.onSale")).isEqualTo(1);
    assertThat(WEIDIAN.count("vdian.item.update")).isZero();
    assertThat(item.path("status").asText()).isEqualTo("instock");
    assertThat(
            jdbc.queryForObject(
                "SELECT remote_snapshot->>'status' FROM crm_product_sync_state"
                    + " WHERE product_id = ?",
                String.class,
                productId))
        .isEqualTo("0");
    assertThat(
            jdbc.queryForObject(
                "SELECT remote_snapshot->>'incompleteModels' FROM crm_product_sync_state"
                    + " WHERE product_id = ?",
                String.class,
                productId))
        .isEqualTo("true");
    assertThat(stateLong(productId, "source_synced_revision")).isEqualTo(revision + 1);
    assertThat(stateString(productId, "sync_status")).isEqualTo("SYNCED");
  }

  @Test
  void shouldKeepTheImageList_whenOnlySystemFieldsChange() throws Exception {
    long shopId = createShop("t168_图片店", SHOP_WEIDIAN_ID);
    authorize(shopId, SHOP_WEIDIAN_ID);
    long productId = insertProduct(shopId, "910008", "t168_图片商品", "https://img.test/old.jpg");
    WEIDIAN.simpleItem("910008", SHOP_WEIDIAN_ID, "t168_图片商品", "20.00", 7, false).putArray("skus");
    mvc.perform(post(BASE + "/" + productId + "/remote-refreshes").header(TOKEN, adminToken))
        .andExpect(status().isOk());

    JsonNode refreshed = detail(productId);
    assertThat(refreshed.path("imageUrl").asText())
        .isEqualTo("https://wd-test.geilicdn.com/910008-a.jpg");

    // Same synchronised values, new category: no revision bump, no task, the list is kept.
    editRequest(
            productId,
            refreshed.path("revision").asLong(),
            "t168_图片商品",
            List.of("https://wd-test.geilicdn.com/910008-a.jpg"),
            "20.00",
            7,
            "上装")
        .andExpect(status().isOk());
    JsonNode kept = detail(productId);
    assertThat(kept.path("images").get(0).asText())
        .isEqualTo("https://wd-test.geilicdn.com/910008-a.jpg");
    assertThat(kept.path("revision").asText()).isEqualTo(refreshed.path("revision").asText());
    assertThat(kept.path("syncStatus").asText()).isEqualTo("SYNCED");
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM crm_product_sync_task WHERE product_id = ?",
                Integer.class,
                productId))
        .isZero();

    // A new image list is a synchronised change: the cover follows the first element.
    editRequest(
            productId,
            kept.path("revision").asLong(),
            "t168_图片商品",
            List.of("https://img.test/new.jpg"),
            "20.00",
            7,
            null)
        .andExpect(status().isOk());
    JsonNode edited = detail(productId);
    assertThat(edited.path("imageUrl").asText()).isEqualTo("https://img.test/new.jpg");
    assertThat(edited.path("images")).hasSize(1);
    assertThat(edited.path("images").get(0).asText()).isEqualTo("https://img.test/new.jpg");
    assertThat(
            jdbc.queryForObject(
                "SELECT images::text FROM crm_product WHERE id = ?", String.class, productId))
        .isEqualTo("[\"https://img.test/new.jpg\"]");
    assertThat(edited.path("revision").asText())
        .isEqualTo(Long.toString(kept.path("revision").asLong() + 1));
    assertThat(edited.path("syncStatus").asText()).isEqualTo("SYNCING");
  }

  @Test
  void shouldUseLowestSkuPriceAndReplaceSkus_whenRefreshedTwice() throws Exception {
    long shopId = createShop("t168_型号店");
    authorize(shopId);
    long productId = insertProduct(shopId, "910002", "t168_带型号商品", "https://img.test/old.jpg");
    ObjectNode item = WEIDIAN.skuItem("910002", SHOP_WEIDIAN_ID);
    item.remove("price");

    JsonNode first = refresh(productId);

    assertThat(first.path("price").asText()).isEqualTo("20.00");
    assertThat(first.path("stock").isNull()).isTrue();
    assertThat(first.path("skus")).hasSize(2);
    JsonNode red = first.path("skus").get(0);
    assertThat(red.path("attrValues").get(0).path("attrTitle").asText()).isEqualTo("颜色");
    assertThat(red.path("attrValues").get(0).path("attrValue").asText()).isEqualTo("红色");
    assertThat(red.path("price").asText()).isEqualTo("20.00");
    assertThat(red.path("stock").asInt()).isEqualTo(3);
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM crm_product_sku WHERE product_id = ? AND NOT is_deleted",
                Integer.class,
                productId))
        .isEqualTo(2);

    // The second refresh removes a SKU in Weidian: the local row must go, with no leftovers.
    ArrayNode skus = (ArrayNode) item.get("skus");
    skus.remove(1);
    item.put("item_name", "t168_带型号商品改名");

    JsonNode second = refresh(productId);

    assertThat(second.path("revision").asText()).isEqualTo("2");
    assertThat(second.path("name").asText()).isEqualTo("t168_带型号商品改名");
    assertThat(second.path("skus")).hasSize(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM crm_product_sku WHERE product_id = ? AND NOT is_deleted",
                Integer.class,
                productId))
        .isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM crm_product_sku WHERE product_id = ? AND is_deleted",
                Integer.class,
                productId))
        .isEqualTo(1);
  }

  @Test
  void shouldReturnNotFound_whenWeidianDoesNotHaveTheItem() throws Exception {
    long shopId = createShop("t168_缺货店");
    authorize(shopId);
    long productId = insertProduct(shopId, "910003", "t168_缺失商品", "https://img.test/a.jpg");
    WEIDIAN.stub("vdian.item.get", ITEM_NOT_FOUND);

    mvc.perform(post(BASE + "/" + productId + "/remote-refreshes").header(TOKEN, adminToken))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.errorCode").value("PRODUCT_REMOTE_NOT_FOUND"));

    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM crm_product_sync_state WHERE product_id = ?",
                Integer.class,
                productId))
        .isZero();
  }

  @Test
  void shouldReturnWeidianFailed_whenWeidianRejectsTheRead() throws Exception {
    long shopId = createShop("t168_接口失败店");
    authorize(shopId);
    long productId = insertProduct(shopId, "910007", "t168_接口失败商品", "https://img.test/a.jpg");
    WEIDIAN.stub(
        "vdian.item.get", "{\"status\":{\"status_code\":200056,\"status_reason\":\"rejected\"}}");

    mvc.perform(post(BASE + "/" + productId + "/remote-refreshes").header(TOKEN, adminToken))
        .andExpect(status().isBadGateway())
        .andExpect(jsonPath("$.errorCode").value("WEIDIAN_API_FAILED"));
  }

  @Test
  void shouldRejectDisabledAndUnauthorizedShops_whenRefreshed() throws Exception {
    long shopId = createShop("t168_停用店");
    authorize(shopId);
    long productId = insertProduct(shopId, "910004", "t168_停用商品", "https://img.test/a.jpg");
    WEIDIAN.simpleItem("910004", SHOP_WEIDIAN_ID, "t168_改名", "20.00", 1, true);

    jdbc.update("UPDATE crm_shop SET status = 0 WHERE id = ?", shopId);
    mvc.perform(post(BASE + "/" + productId + "/remote-refreshes").header(TOKEN, adminToken))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.errorCode").value("SHOP_DISABLED"));

    jdbc.update("UPDATE crm_shop SET status = 1 WHERE id = ?", shopId);
    jdbc.update("DELETE FROM crm_weidian_shop_auth WHERE shop_id = ?", shopId);
    mvc.perform(post(BASE + "/" + productId + "/remote-refreshes").header(TOKEN, adminToken))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.errorCode").value("WEIDIAN_SHOP_NOT_AUTHORIZED"));
  }

  @Test
  void shouldHideOtherCompanysProduct_whenRefreshed() throws Exception {
    long shopId = createShop("t168_本公司店");
    authorize(shopId);
    long productId = insertProduct(shopId, "910005", "t168_本公司商品", "https://img.test/a.jpg");
    WEIDIAN.simpleItem("910005", SHOP_WEIDIAN_ID, "t168_改名", "20.00", 1, true);
    var other =
        CompanySessions.openCompany(
            mvc,
            json,
            PASSWORD,
            "t168-" + UUID.randomUUID().toString().substring(0, 8),
            "t168-admin-" + UUID.randomUUID().toString().substring(0, 8));

    mvc.perform(post(BASE + "/" + productId + "/remote-refreshes").header(TOKEN, other.token()))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.errorCode").value("PRODUCT_NOT_FOUND"));
  }

  @Test
  void shouldReturn403_whenStaffLacksProductEditForRefresh() throws Exception {
    long shopId = createShop("t168_权限店");
    authorize(shopId);
    long productId = insertProduct(shopId, "910006", "t168_权限商品", "https://img.test/a.jpg");
    String username = "t168-viewer-" + UUID.randomUUID().toString().substring(0, 8);
    CompanySessions.createStaff(
        mvc, json, adminToken, PASSWORD, username, "OPERATOR", "ALL", List.of("product:view"));
    String token = CompanySessions.login(mvc, json, username, PASSWORD);

    mvc.perform(post(BASE + "/" + productId + "/remote-refreshes").header(TOKEN, token))
        .andExpect(status().isForbidden());

    assertThat(WEIDIAN.count("vdian.item.get")).isZero();
  }

  @Test
  void shouldFilterBySyncStatus_whenListing() throws Exception {
    long shopId = createShop("t168_筛选店");
    long untracked = insertProduct(shopId, "920001", "t168_未跟踪", "https://img.test/a.jpg");
    String[] statuses = {"SYNCED", "PENDING", "SYNCING", "PARTIAL_FAILED", "FAILED", "CONFLICT"};
    long[] ids = new long[statuses.length];
    for (int i = 0; i < statuses.length; i++) {
      ids[i] = insertProduct(shopId, "92001" + (i + 1), "t168_" + statuses[i], null);
      insertState(ids[i], statuses[i]);
    }
    insertCopy(ids[0], 1689001L, "KPL-000000000001", null);
    insertCopy(ids[0], 1689002L, "KPL-000000000002", null);
    insertCopy(ids[0], 1689003L, "KPL-000000000003", "now()");

    for (int i = 0; i < statuses.length; i++) {
      assertListOnly(statuses[i], ids[i]);
    }
    assertListOnly("NOT_TRACKED", untracked);

    JsonNode untrackedRow = listOne("NOT_TRACKED");
    assertThat(untrackedRow.path("revision").isNull()).isTrue();
    assertThat(untrackedRow.path("images").get(0).asText()).isEqualTo("https://img.test/a.jpg");

    JsonNode syncedRow = listOne("SYNCED");
    assertThat(syncedRow.path("copyTotal").asInt()).isEqualTo(2);
    assertThat(syncedRow.path("copyFailed").asInt()).isZero();
    assertThat(syncedRow.path("revision").asText()).isEqualTo("1");

    mvc.perform(get(BASE).param("syncStatus", "BROKEN").header(TOKEN, adminToken))
        .andExpect(status().isBadRequest());
    mvc.perform(get(BASE).param("syncStatus", "").header(TOKEN, adminToken))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.total").value("7"));
  }

  @Test
  void shouldReturnDetailFields_whenProductIsNotTracked() throws Exception {
    long shopId = createShop("t168_详情店");
    long productId = insertProduct(shopId, "930001", "t168_详情商品", "https://img.test/a.jpg");

    mvc.perform(get(BASE + "/" + productId).header(TOKEN, adminToken))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.syncStatus").value("NOT_TRACKED"))
        .andExpect(jsonPath("$.data.revision").value(nullValue()))
        .andExpect(jsonPath("$.data.remoteLoaded").value(false))
        .andExpect(jsonPath("$.data.images[0]").value("https://img.test/a.jpg"))
        .andExpect(jsonPath("$.data.copyTotal").value(0))
        .andExpect(jsonPath("$.data.skus").isEmpty());
  }

  @Test
  void shouldPushTheEditToTheSourceAndEveryCopy_whenTheWorkerRuns() throws Exception {
    long sourceShop = createShop("t169_源店", "169001");
    authorize(sourceShop, "169001");
    WEIDIAN.allowWrite("vdian.item.update", "vdian.item.stock.update");
    ObjectNode sourceItem = WEIDIAN.simpleItem("9001", "169001", "t169_旧名称", "10.00", 3, true);
    sourceItem.putArray("skus");
    long productId = insertProduct(sourceShop, "9001", "t169_旧名称", "https://img.test/old.jpg");
    long revision = refresh(productId).path("revision").asLong();

    long copyShop = createShop("t169_副本店", "169002");
    authorize(copyShop, "169002");
    ObjectNode copyItem = WEIDIAN.simpleItem("7001", "169002", "t169_旧名称", "10.00", 3, true);
    copyItem.putArray("skus");
    insertCopy(productId, copyShop, "7001", 1690001L);

    editRequest(
            productId, revision, "t169_新名称", List.of("https://img.test/new.jpg"), "12.50", 8, null)
        .andExpect(status().isOk());

    long taskId = pendingTaskId(productId);
    assertThat(taskId).isPositive();
    worker.processTask(taskId);

    assertThat(WEIDIAN.count("vdian.item.update")).isEqualTo(2);
    assertThat(WEIDIAN.count("vdian.item.stock.update")).isEqualTo(2);
    assertThat(taskStatus(taskId)).isEqualTo("completed");
    assertThat(stateLong(productId, "source_synced_revision")).isEqualTo(revision + 1);
    assertThat(stateLong(productId, "copy_synced_revision")).isEqualTo(revision + 1);
    assertThat(stateString(productId, "sync_status")).isEqualTo("SYNCED");
    assertThat(sourceItem.path("item_name").asText()).isEqualTo("t169_新名称");
    assertThat(sourceItem.path("stock").asInt()).isEqualTo(8);
    assertThat(copyItem.path("item_name").asText()).isEqualTo("t169_新名称");
    assertThat(copyItem.path("stock").asInt()).isEqualTo(8);
    assertThat(
            jdbc.queryForObject(
                "SELECT remote_snapshot->>'name' FROM crm_product_sync_state WHERE product_id = ?",
                String.class,
                productId))
        .isEqualTo("t169_新名称");
    assertThat(
            jdbc.queryForObject(
                "SELECT pushed_revision FROM crm_product_sync_task_item"
                    + " WHERE task_id = ? AND target_type = 'SOURCE'",
                Long.class,
                taskId))
        .isEqualTo(revision + 1);

    MvcResult itemsResult =
        mvc.perform(
                get("/admin-api/product/sync-tasks/" + taskId + "/items").header(TOKEN, adminToken))
            .andExpect(status().isOk())
            .andReturn();
    JsonNode items =
        json.readTree(itemsResult.getResponse().getContentAsString()).path("data").path("items");
    assertThat(items).hasSize(2);
    assertThat(items.get(0).path("targetType").asText()).isEqualTo("SOURCE");
    assertThat(items.get(1).path("targetType").asText()).isEqualTo("COPY");
    assertThat(items.get(1).path("status").asText()).isEqualTo("success");

    // The creator-item list filtered by source item shows the last result of each copy.
    MvcResult listing =
        mvc.perform(
                get("/admin-api/product/kol-items")
                    .param("sourceItemId", "9001")
                    .header(TOKEN, adminToken))
            .andExpect(status().isOk())
            .andReturn();
    JsonNode row =
        json.readTree(listing.getResponse().getContentAsString()).path("data").path("items").get(0);
    assertThat(row.path("syncStatus").asText()).isEqualTo("success");
    assertThat(row.path("syncedAt").isNull()).isFalse();
  }

  @Test
  void shouldPushModelPricesAndStocksToTheSourceAndEveryCopy() throws Exception {
    long sourceShop = createShop("t170_型号源店", "170001");
    authorize(sourceShop, "170001");
    WEIDIAN.allowWrite("vdian.item.update");
    ObjectNode sourceItem =
        skuItem(
            "171001",
            "170001",
            "t170_带型号",
            new long[] {101, 102},
            new String[] {"红色", "蓝色"},
            new long[] {201, 202},
            new String[] {"S", "M"},
            new String[] {"9001", "9002"},
            new String[] {"101-201", "102-202"},
            new String[] {"20.00", "25.00"},
            new int[] {3, 4});
    long productId = insertProduct(sourceShop, "171001", "t170_带型号", "https://img.test/old.jpg");
    JsonNode refreshed = refresh(productId);
    assertThat(refreshed.path("price").asText()).isEqualTo("20.00");
    long redId = refreshed.path("skus").get(0).path("id").asLong();
    long blueId = refreshed.path("skus").get(1).path("id").asLong();

    long copyShop = createShop("t170_型号副本店", "170002");
    authorize(copyShop, "170002");
    ObjectNode copyItem =
        skuItem(
            "7001",
            "170002",
            "t170_带型号",
            new long[] {301, 302},
            new String[] {"红色", "蓝色"},
            new long[] {401, 402},
            new String[] {"S", "M"},
            // Attribute order differs from the source; matching is by name and value.
            new String[] {"8001", "8002"},
            new String[] {"401-301", "402-302"},
            new String[] {"20.00", "25.00"},
            new int[] {3, 4});
    insertCopy(productId, copyShop, "7001", 1700001L);

    editSkuRequest(
            productId,
            refreshed.path("revision").asLong(),
            "t170_带型号",
            List.of("https://wd-test.geilicdn.com/171001-a.jpg"),
            "1.00",
            List.of(skuEdit(redId, "18.00", 9), skuEdit(blueId, "30.00", 0)))
        .andExpect(status().isOk());

    JsonNode edited = detail(productId);
    assertThat(edited.path("price").asText()).isEqualTo("18.00");
    assertThat(edited.path("skus").get(0).path("price").asText()).isEqualTo("18.00");
    assertThat(edited.path("skus").get(0).path("stock").asInt()).isEqualTo(9);
    assertThat(edited.path("skus").get(1).path("price").asText()).isEqualTo("30.00");

    long taskId = pendingTaskId(productId);
    worker.processTask(taskId);

    assertThat(taskStatus(taskId)).isEqualTo("completed");
    assertThat(WEIDIAN.count("vdian.item.update")).isEqualTo(2);
    assertThat(WEIDIAN.count("vdian.item.sku.add")).isZero();
    assertThat(WEIDIAN.count("vdian.item.sku.delete")).isZero();
    assertThat(skuPrices(sourceItem)).containsExactly("18.00", "30.00");
    assertThat(skuStocks(sourceItem)).containsExactly(9, 0);
    assertThat(skuPrices(copyItem)).containsExactly("18.00", "30.00");
    assertThat(skuStocks(copyItem)).containsExactly(9, 0);
    // The item-level price follows the system's lowest model, not the read value.
    assertThat(sourceItem.path("price").asText()).isEqualTo("18.00");
    assertThat(copyItem.path("price").asText()).isEqualTo("18.00");
    assertThat(stateString(productId, "sync_status")).isEqualTo("SYNCED");
  }

  @Test
  void shouldNotReconcileCopyModels_whenTheCopyReadHasNoSkuList() throws Exception {
    long sourceShop = createShop("t170_缺型号源店", "170031");
    authorize(sourceShop, "170031");
    WEIDIAN.allowWrite("vdian.item.update", "vdian.item.sku.add", "vdian.item.sku.delete");
    skuItem(
        "174001",
        "170031",
        "t170_缺型号回查",
        new long[] {101, 102},
        new String[] {"红色", "蓝色"},
        new long[] {201, 202},
        new String[] {"S", "M"},
        new String[] {"9001", "9002"},
        new String[] {"101-201", "102-202"},
        new String[] {"20.00", "25.00"},
        new int[] {3, 4});
    long productId = insertProduct(sourceShop, "174001", "t170_缺型号回查", "https://img.test/old.jpg");
    JsonNode refreshed = refresh(productId);
    long redId = refreshed.path("skus").get(0).path("id").asLong();
    long blueId = refreshed.path("skus").get(1).path("id").asLong();

    long copyShop = createShop("t170_缺型号副本店", "170032");
    authorize(copyShop, "170032");
    ObjectNode copyItem =
        skuItem(
            "7005",
            "170032",
            "t170_缺型号回查",
            new long[] {301, 302},
            new String[] {"红色", "蓝色"},
            new long[] {401, 402},
            new String[] {"S", "M"},
            new String[] {"8001", "8002"},
            new String[] {"301-401", "302-402"},
            new String[] {"20.00", "25.00"},
            new int[] {3, 4});
    // A read that does not carry the SKU list: null, not an empty list.
    copyItem.remove("skus");
    insertCopy(productId, copyShop, "7005", 1700005L);

    editSkuRequest(
            productId,
            refreshed.path("revision").asLong(),
            "t170_缺型号回查",
            List.of("https://wd-test.geilicdn.com/174001-a.jpg"),
            "20.00",
            List.of(skuEdit(redId, "18.00", 9), skuEdit(blueId, "30.00", 0)))
        .andExpect(status().isOk());

    long taskId = pendingTaskId(productId);
    worker.processTask(taskId);

    assertThat(taskStatus(taskId)).isEqualTo("completed");
    assertThat(WEIDIAN.count("vdian.item.update")).isEqualTo(2);
    assertThat(WEIDIAN.count("vdian.item.sku.add")).isZero();
    assertThat(WEIDIAN.count("vdian.item.sku.delete")).isZero();
    assertThat(copyItem.has("skus")).isFalse();
    assertThat(taskItems(taskId).get(1).path("status").asText()).isEqualTo("success");
  }

  @Test
  void shouldAddAndDeleteModelsOnTheCopy_usingItsOwnAttributeIds() throws Exception {
    long sourceShop = createShop("t170_增减源店", "170011");
    authorize(sourceShop, "170011");
    WEIDIAN.allowWrite("vdian.item.update", "vdian.item.sku.add", "vdian.item.sku.delete");
    skuItem(
        "172001",
        "170011",
        "t170_增减型号",
        new long[] {101, 102},
        new String[] {"红色", "蓝色"},
        new long[] {201, 202},
        new String[] {"S", "M"},
        new String[] {"9001", "9002"},
        new String[] {"101-201", "102-202"},
        new String[] {"20.00", "25.00"},
        new int[] {3, 4});
    long productId = insertProduct(sourceShop, "172001", "t170_增减型号", "https://img.test/old.jpg");
    JsonNode refreshed = refresh(productId);
    long redId = refreshed.path("skus").get(0).path("id").asLong();
    long blueId = refreshed.path("skus").get(1).path("id").asLong();

    long copyShop = createShop("t170_增减副本店", "170012");
    authorize(copyShop, "170012");
    ObjectNode copyItem =
        skuItem(
            "7002",
            "170012",
            "t170_增减型号",
            new long[] {301, 302, 303},
            new String[] {"红色", "蓝色", "绿色"},
            new long[] {401, 402, 403},
            new String[] {"S", "M", "L"},
            new String[] {"8001", "8003"},
            new String[] {"401-301", "403-303"},
            new String[] {"20.00", "12.00"},
            new int[] {3, 6});
    insertCopy(productId, copyShop, "7002", 1700002L);

    editSkuRequest(
            productId,
            refreshed.path("revision").asLong(),
            "t170_增减型号",
            List.of("https://wd-test.geilicdn.com/172001-a.jpg"),
            "20.00",
            List.of(skuEdit(redId, "15.00", 5), skuEdit(blueId, "26.00", 2)))
        .andExpect(status().isOk());

    long taskId = pendingTaskId(productId);
    worker.processTask(taskId);

    assertThat(taskStatus(taskId)).isEqualTo("completed");
    assertThat(WEIDIAN.count("vdian.item.update")).isEqualTo(2);
    assertThat(WEIDIAN.count("vdian.item.sku.add")).isEqualTo(1);
    assertThat(WEIDIAN.count("vdian.item.sku.delete")).isEqualTo(1);

    FakeWeidian.Call add =
        WEIDIAN.calls().stream()
            .filter(call -> "vdian.item.sku.add".equals(call.method()))
            .findFirst()
            .orElseThrow();
    JsonNode added = add.param().path("skus").get(0);
    // The copy's own ids: 蓝色=302, M=402, not the source's 102/202.
    assertThat(added.path("attr_ids").get(0).asLong()).isEqualTo(302L);
    assertThat(added.path("attr_ids").get(1).asLong()).isEqualTo(402L);
    assertThat(added.path("price").asText()).isEqualTo("26.00");
    assertThat(added.path("stock").asInt()).isEqualTo(2);

    JsonNode copySkus = copyItem.path("skus");
    assertThat(copySkus).hasSize(2);
    List<String> attrIds = new ArrayList<>();
    copySkus.forEach(sku -> attrIds.add(sku.path("attr_ids").asText()));
    assertThat(attrIds).containsExactly("401-301", "302-402");
    assertThat(skuPrices(copyItem)).containsExactly("15.00", "26.00");
    assertThat(skuStocks(copyItem)).containsExactly(5, 2);

    JsonNode items = taskItems(taskId);
    assertThat(items.get(1).path("status").asText()).isEqualTo("success");
    assertThat(items.get(1).path("remark").isNull()).isTrue();
  }

  @Test
  void shouldRecordAnUnmatchableCopyModelInTheRemark_andKeepTheDetailSuccessful() throws Exception {
    long sourceShop = createShop("t170_备注源店", "170021");
    authorize(sourceShop, "170021");
    WEIDIAN.allowWrite("vdian.item.update");
    skuItem(
        "173001",
        "170021",
        "t170_备注型号",
        new long[] {101},
        new String[] {"红色"},
        new long[] {201},
        new String[] {"S"},
        new String[] {"9001"},
        new String[] {"101-201"},
        new String[] {"20.00"},
        new int[] {3});
    long productId = insertProduct(sourceShop, "173001", "t170_备注型号", "https://img.test/old.jpg");
    JsonNode refreshed = refresh(productId);
    long redId = refreshed.path("skus").get(0).path("id").asLong();

    long copyShop = createShop("t170_备注副本店", "170022");
    authorize(copyShop, "170022");
    // The second SKU names attribute 999, which the item's attrList does not resolve.
    ObjectNode copyItem =
        skuItem(
            "7003",
            "170022",
            "t170_备注型号",
            new long[] {301},
            new String[] {"红色"},
            new long[] {401},
            new String[] {"S"},
            new String[] {"8001", "8002"},
            new String[] {"401-301", "401-999"},
            new String[] {"20.00", "10.00"},
            new int[] {3, 1});
    insertCopy(productId, copyShop, "7003", 1700003L);

    editSkuRequest(
            productId,
            refreshed.path("revision").asLong(),
            "t170_备注型号",
            List.of("https://wd-test.geilicdn.com/173001-a.jpg"),
            "20.00",
            List.of(skuEdit(redId, "18.00", 4)))
        .andExpect(status().isOk());

    long taskId = pendingTaskId(productId);
    worker.processTask(taskId);

    assertThat(taskStatus(taskId)).isEqualTo("completed");
    assertThat(WEIDIAN.count("vdian.item.sku.delete")).isZero();
    JsonNode copy = taskItems(taskId).get(1);
    assertThat(copy.path("status").asText()).isEqualTo("success");
    assertThat(copy.path("remark").asText()).contains("无法对应的型号");
    assertThat(copyItem.path("skus")).hasSize(2);
  }

  @Test
  void shouldFailTheCopyDetail_whenWeidianRefusesTheModelAdd() throws Exception {
    long sourceShop = createShop("t170_拒绝源店", "170031");
    authorize(sourceShop, "170031");
    WEIDIAN.allowWrite("vdian.item.update", "vdian.item.sku.add");
    WEIDIAN.stub(
        "vdian.item.sku.add",
        "{\"status\":{\"status_code\":200056,\"status_reason\":\"rejected\"}}");
    skuItem(
        "174001",
        "170031",
        "t170_拒绝型号",
        new long[] {101, 102},
        new String[] {"红色", "蓝色"},
        new long[] {201, 202},
        new String[] {"S", "M"},
        new String[] {"9001", "9002"},
        new String[] {"101-201", "102-202"},
        new String[] {"20.00", "25.00"},
        new int[] {3, 4});
    long productId = insertProduct(sourceShop, "174001", "t170_拒绝型号", "https://img.test/old.jpg");
    JsonNode refreshed = refresh(productId);
    long redId = refreshed.path("skus").get(0).path("id").asLong();
    long blueId = refreshed.path("skus").get(1).path("id").asLong();

    long copyShop = createShop("t170_拒绝副本店", "170032");
    authorize(copyShop, "170032");
    skuItem(
        "7004",
        "170032",
        "t170_拒绝型号",
        new long[] {301, 302},
        new String[] {"红色", "蓝色"},
        new long[] {401, 402},
        new String[] {"S", "M"},
        new String[] {"8001"},
        new String[] {"401-301"},
        new String[] {"20.00"},
        new int[] {3});
    insertCopy(productId, copyShop, "7004", 1700004L);

    editSkuRequest(
            productId,
            refreshed.path("revision").asLong(),
            "t170_拒绝型号",
            List.of("https://wd-test.geilicdn.com/174001-a.jpg"),
            "20.00",
            List.of(skuEdit(redId, "15.00", 5), skuEdit(blueId, "26.00", 2)))
        .andExpect(status().isOk());

    long taskId = pendingTaskId(productId);
    worker.processTask(taskId);

    assertThat(taskStatus(taskId)).isEqualTo("partial_failed");
    JsonNode copy = taskItems(taskId).get(1);
    assertThat(copy.path("status").asText()).isEqualTo("failed");
    assertThat(copy.path("errorMessage").asText()).contains("型号结构不一致，需要人工处理");
    assertThat(WEIDIAN.count("vdian.item.sku.add")).isEqualTo(1);
  }

  @Test
  void shouldStopOnAConflict_whenTheSourceModelStructureChangedInWeidian() throws Exception {
    long shopId = createShop("t170_型号冲突店", "170041");
    authorize(shopId, "170041");
    WEIDIAN.allowWrite("vdian.item.update");
    ObjectNode item =
        skuItem(
            "175001",
            "170041",
            "t170_型号冲突",
            new long[] {101, 102},
            new String[] {"红色", "蓝色"},
            new long[] {201, 202},
            new String[] {"S", "M"},
            new String[] {"9001", "9002"},
            new String[] {"101-201", "102-202"},
            new String[] {"20.00", "25.00"},
            new int[] {3, 4});
    long productId = insertProduct(shopId, "175001", "t170_型号冲突", "https://img.test/old.jpg");
    JsonNode refreshed = refresh(productId);
    long redId = refreshed.path("skus").get(0).path("id").asLong();
    long blueId = refreshed.path("skus").get(1).path("id").asLong();

    // The operator deletes a model in Weidian after the system refresh; the system still has both,
    // so the edit must submit both and the worker then sees the baseline mismatch.
    ((ArrayNode) item.get("skus")).remove(1);
    editSkuRequest(
            productId,
            refreshed.path("revision").asLong(),
            "t170_型号冲突",
            List.of("https://wd-test.geilicdn.com/175001-a.jpg"),
            "20.00",
            List.of(skuEdit(redId, "18.00", 5), skuEdit(blueId, "25.00", 4)))
        .andExpect(status().isOk());

    long taskId = pendingTaskId(productId);
    worker.processTask(taskId);

    assertThat(taskStatus(taskId)).isEqualTo("conflict");
    assertThat(WEIDIAN.count("vdian.item.update")).isZero();
    assertThat(stateString(productId, "sync_status")).isEqualTo("CONFLICT");
  }

  @Test
  void shouldRejectInvalidModelEdits() throws Exception {
    long shopId = createShop("t170_校验店", "170051");
    authorize(shopId, "170051");
    skuItem(
        "176001",
        "170051",
        "t170_校验型号",
        new long[] {101, 102},
        new String[] {"红色", "蓝色"},
        new long[] {201, 202},
        new String[] {"S", "M"},
        new String[] {"9001", "9002"},
        new String[] {"101-201", "102-202"},
        new String[] {"20.00", "25.00"},
        new int[] {3, 4});
    WEIDIAN.simpleItem("176002", "170051", "t170_无型号", "10.00", 3, true).putArray("skus");
    long productId = insertProduct(shopId, "176001", "t170_校验型号", "https://img.test/old.jpg");
    long plainId = insertProduct(shopId, "176002", "t170_无型号", "https://img.test/old.jpg");
    JsonNode refreshed = refresh(productId);
    long revision = refreshed.path("revision").asLong();
    long redId = refreshed.path("skus").get(0).path("id").asLong();
    long blueId = refreshed.path("skus").get(1).path("id").asLong();
    long plainRevision = refresh(plainId).path("revision").asLong();

    // Omitting a model now deletes it (task 180), but deleting every model stays invalid.
    editSkuRequest(
            productId,
            revision,
            "t170_校验型号",
            List.of("https://wd-test.geilicdn.com/176001-a.jpg"),
            "20.00",
            List.of())
        .andExpect(status().isBadRequest());

    editSkuRequest(
            productId,
            revision,
            "t170_校验型号",
            List.of("https://wd-test.geilicdn.com/176001-a.jpg"),
            "20.00",
            List.of(
                skuEdit(redId, "18.00", 5),
                skuEdit(blueId, "26.00", 2),
                skuEdit(99999999L, "1.00", 1)))
        .andExpect(status().isBadRequest());

    editSkuRequest(
            productId,
            revision,
            "t170_校验型号",
            List.of("https://wd-test.geilicdn.com/176001-a.jpg"),
            "20.00",
            List.of(skuEdit(redId, "-1.00", 5), skuEdit(blueId, "26.00", 2)))
        .andExpect(status().isBadRequest());

    editSkuRequest(
            productId,
            revision,
            "t170_校验型号",
            List.of("https://wd-test.geilicdn.com/176001-a.jpg"),
            "20.00",
            List.of(skuEdit(redId, "18.00", -1), skuEdit(blueId, "26.00", 2)))
        .andExpect(status().isBadRequest());

    editSkuRequest(
            plainId,
            plainRevision,
            "t170_无型号",
            List.of("https://wd-test.geilicdn.com/176002-a.jpg"),
            "10.00",
            List.of(skuEdit(redId, "18.00", 5)))
        .andExpect(status().isBadRequest());

    assertThat(detail(productId).path("revision").asLong()).isEqualTo(revision);
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM crm_product_sync_task WHERE product_id IN (?, ?)",
                Integer.class,
                productId,
                plainId))
        .isZero();
  }

  @Test
  void shouldStopOnAConflict_andResolveWithTheSystemDecision() throws Exception {
    long shopId = createShop("t169_冲突店", "169003");
    authorize(shopId, "169003");
    WEIDIAN.allowWrite("vdian.item.update", "vdian.item.stock.update");
    ObjectNode item = WEIDIAN.simpleItem("9201", "169003", "t169_旧名称", "10.00", 3, true);
    item.putArray("skus");
    long productId = insertProduct(shopId, "9201", "t169_旧名称", "https://img.test/old.jpg");
    long revision = refresh(productId).path("revision").asLong();

    // Weidian changed after the refresh, so the system edit cannot be pushed without a decision.
    item.put("item_name", "t169_微店改名");
    editRequest(
            productId,
            revision,
            "t169_系统改名",
            List.of("https://wd-test.geilicdn.com/9201-a.jpg"),
            "10.00",
            3,
            null)
        .andExpect(status().isOk());
    long taskId = pendingTaskId(productId);
    worker.processTask(taskId);

    assertThat(taskStatus(taskId)).isEqualTo("conflict");
    assertThat(stateString(productId, "sync_status")).isEqualTo("CONFLICT");
    assertThat(WEIDIAN.count("vdian.item.update")).isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT remote_snapshot->>'name' FROM crm_product_sync_task_item"
                    + " WHERE task_id = ? AND target_type = 'SOURCE'",
                String.class,
                taskId))
        .isEqualTo("t169_微店改名");

    MvcResult detailResult =
        mvc.perform(get("/admin-api/product/sync-tasks/" + taskId).header(TOKEN, adminToken))
            .andExpect(status().isOk())
            .andReturn();
    JsonNode detail = json.readTree(detailResult.getResponse().getContentAsString()).path("data");
    assertThat(detail.path("conflict").path("system").path("name").asText()).isEqualTo("t169_系统改名");
    assertThat(detail.path("conflict").path("weidian").path("name").asText())
        .isEqualTo("t169_微店改名");

    mvc.perform(
            post(BASE + "/" + productId + "/sync-conflict/resolutions")
                .header(TOKEN, adminToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"SYSTEM\"}"))
        .andExpect(status().isOk());
    long next = pendingTaskId(productId);
    assertThat(next).isPositive().isNotEqualTo(taskId);

    mvc.perform(
            post(BASE + "/" + productId + "/sync-conflict/resolutions")
                .header(TOKEN, adminToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"SYSTEM\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.errorCode").value("PRODUCT_SYNC_NOT_IN_CONFLICT"));

    worker.processTask(next);

    assertThat(taskStatus(next)).isEqualTo("completed");
    assertThat(item.path("item_name").asText()).isEqualTo("t169_系统改名");
  }

  @Test
  void shouldRejectTheWeidianDecision_whenTheProductHasNoConflict() throws Exception {
    long shopId = createShop("t169_无冲突店", "169007");
    authorize(shopId, "169007");
    WEIDIAN.simpleItem("9601", "169007", "t169_无冲突", "10.00", 1, true).putArray("skus");
    long productId = insertProduct(shopId, "9601", "t169_无冲突", "https://img.test/a.jpg");
    refresh(productId);
    long probes = WEIDIAN.count("vdian.item.get");

    mvc.perform(
            post(BASE + "/" + productId + "/sync-conflict/resolutions")
                .header(TOKEN, adminToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"WEIDIAN\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.errorCode").value("PRODUCT_SYNC_NOT_IN_CONFLICT"));

    assertThat(WEIDIAN.count("vdian.item.get")).isEqualTo(probes);
  }

  @Test
  void shouldRecordTheOldRevisionAndContinue_whenEditedDuringThePush() throws Exception {
    long sourceShop = createShop("t169_推送编辑源店", "169008");
    authorize(sourceShop, "169008");
    WEIDIAN.allowWrite("vdian.item.update", "vdian.item.stock.update");
    WEIDIAN.simpleItem("9701", "169008", "t169_推送编辑", "10.00", 1, true).putArray("skus");
    long productId = insertProduct(sourceShop, "9701", "t169_推送编辑", "https://img.test/a.jpg");
    long revision = refresh(productId).path("revision").asLong();
    long copyShop = createShop("t169_推送编辑副本店", "169009");
    authorize(copyShop, "169009");
    WEIDIAN.simpleItem("7701", "169009", "t169_推送编辑", "10.00", 1, true).putArray("skus");
    insertCopy(productId, copyShop, "7701", 1700001L);

    editRequest(
            productId, revision, "t169_推送编辑二", List.of("https://img.test/a.jpg"), "10.00", 1, null)
        .andExpect(status().isOk());
    long taskId = pendingTaskId(productId);
    long editedRevision = stateLong(productId, "revision");

    // The operator edits again while the source push is running: the revision moves on mid-push.
    boolean[] bumped = {false};
    WEIDIAN.onUpdate(
        () -> {
          if (!bumped[0]) {
            bumped[0] = true;
            jdbc.update(
                "UPDATE crm_product_sync_state SET revision = revision + 1 WHERE product_id = ?",
                productId);
          }
        });
    worker.processTask(taskId);

    assertThat(
            jdbc.queryForObject(
                "SELECT pushed_revision FROM crm_product_sync_task_item"
                    + " WHERE task_id = ? AND target_type = 'SOURCE'",
                Long.class,
                taskId))
        .isEqualTo(editedRevision);
    assertThat(stateLong(productId, "revision")).isEqualTo(editedRevision + 1);
    assertThat(pendingTaskId(productId)).isPositive().isNotEqualTo(taskId);
  }

  @Test
  void shouldRejectEditsWithoutABaselineOrWithAStaleRevision() throws Exception {
    long shopId = createShop("t169_基线店", "169004");
    authorize(shopId, "169004");
    WEIDIAN.simpleItem("9301", "169004", "t169_无基线", "10.00", 1, true).putArray("skus");
    long productId = insertProduct(shopId, "9301", "t169_无基线", "https://img.test/a.jpg");

    editRequest(productId, 1, "t169_改名", List.of("https://img.test/a.jpg"), "10.00", 1, null)
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.errorCode").value("PRODUCT_REMOTE_NOT_LOADED"));

    refresh(productId);
    editRequest(productId, 99, "t169_改名", List.of("https://img.test/a.jpg"), "10.00", 1, null)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.errorCode").value("PRODUCT_REVISION_CONFLICT"));
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM crm_product_sync_task WHERE product_id = ?",
                Integer.class,
                productId))
        .isZero();
  }

  @Test
  void shouldReturn409_whenARefreshOrManualSyncRunsDuringATask() throws Exception {
    long shopId = createShop("t169_进行中店", "169005");
    authorize(shopId, "169005");
    WEIDIAN.simpleItem("9401", "169005", "t169_进行中", "10.00", 1, true).putArray("skus");
    long productId = insertProduct(shopId, "9401", "t169_进行中", "https://img.test/a.jpg");
    long revision = refresh(productId).path("revision").asLong();
    editRequest(
            productId, revision, "t169_进行中二", List.of("https://img.test/a.jpg"), "10.00", 1, null)
        .andExpect(status().isOk());

    mvc.perform(post(BASE + "/" + productId + "/remote-refreshes").header(TOKEN, adminToken))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.errorCode").value("PRODUCT_SYNC_RUNNING"));
    mvc.perform(post(BASE + "/" + productId + "/syncs").header(TOKEN, adminToken))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.errorCode").value("PRODUCT_SYNC_RUNNING"))
        .andExpect(jsonPath("$.data").doesNotExist());
  }

  @Test
  void shouldAcceptManualSyncAndRetry() throws Exception {
    long shopId = createShop("t169_手动店", "169006");
    authorize(shopId, "169006");
    WEIDIAN.allowWrite("vdian.item.update", "vdian.item.stock.update");
    WEIDIAN.simpleItem("9501", "169006", "t169_手动", "10.00", 1, true).putArray("skus");
    long productId = insertProduct(shopId, "9501", "t169_手动", "https://img.test/a.jpg");
    long revision = refresh(productId).path("revision").asLong();

    mvc.perform(post(BASE + "/" + productId + "/syncs").header(TOKEN, adminToken))
        .andExpect(status().isAccepted());
    long manual = pendingTaskId(productId);
    assertThat(
            jdbc.queryForObject(
                "SELECT trigger_type FROM crm_product_sync_task WHERE id = ?",
                String.class,
                manual))
        .isEqualTo("MANUAL");
    worker.processTask(manual);
    assertThat(taskStatus(manual)).isEqualTo("completed");

    jdbc.update(
        "INSERT INTO crm_product_sync_task(id, tenant_id, product_id, trigger_type,"
            + " based_on_revision, include_source, status, total_count, success_count,"
            + " fail_count, skip_count, create_time, update_time, finished_at, error_message)"
            + " VALUES (169999001, 1, ?, 'MANUAL', ?, TRUE, 'failed', 1, 0, 1, 0, now(), now(),"
            + " now(), '微店接口调用失败')",
        productId,
        revision);
    jdbc.update(
        "INSERT INTO crm_product_sync_task_item(id, tenant_id, task_id, product_id, target_type,"
            + " shop_id, weidian_item_id, status, attempts, next_attempt_at, error_message,"
            + " finished_at, create_time, update_time)"
            + " VALUES (169999002, 1, 169999001, ?, 'SOURCE', ?, '9501', 'failed', 1, now(),"
            + " '微店接口调用失败', now(), now(), now())",
        productId,
        shopId);

    mvc.perform(post("/admin-api/product/sync-tasks/169999001/retries").header(TOKEN, adminToken))
        .andExpect(status().isAccepted());
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM crm_product_sync_task WHERE product_id = ?"
                    + " AND status = 'pending' AND include_source = TRUE",
                Integer.class,
                productId))
        .isEqualTo(1);
  }

  @Test
  void shouldHideAnotherCompanysSyncTask() throws Exception {
    long shopId = createShop("t169_隔离店", "169007");
    authorize(shopId, "169007");
    WEIDIAN.simpleItem("9601", "169007", "t169_隔离", "10.00", 1, true).putArray("skus");
    long productId = insertProduct(shopId, "9601", "t169_隔离", "https://img.test/a.jpg");
    long revision = refresh(productId).path("revision").asLong();
    editRequest(
            productId, revision, "t169_隔离二", List.of("https://img.test/a.jpg"), "10.00", 1, null)
        .andExpect(status().isOk());
    long taskId = pendingTaskId(productId);
    var other =
        CompanySessions.openCompany(
            mvc,
            json,
            PASSWORD,
            "t169-" + UUID.randomUUID().toString().substring(0, 8),
            "t169-admin-" + UUID.randomUUID().toString().substring(0, 8));

    mvc.perform(get("/admin-api/product/sync-tasks/" + taskId).header(TOKEN, other.token()))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.errorCode").value("COMMON_NOT_FOUND"));
    mvc.perform(get(BASE + "/" + productId + "/sync-tasks").header(TOKEN, other.token()))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.errorCode").value("PRODUCT_NOT_FOUND"));
  }

  private long pendingTaskId(long productId) {
    Long id =
        jdbc.queryForObject(
            "SELECT id FROM crm_product_sync_task WHERE product_id = ?"
                + " AND status IN ('pending', 'processing') ORDER BY id DESC LIMIT 1",
            Long.class,
            productId);
    return id == null ? -1L : id;
  }

  private String taskStatus(long taskId) {
    return jdbc.queryForObject(
        "SELECT status FROM crm_product_sync_task WHERE id = ?", String.class, taskId);
  }

  private long stateLong(long productId, String column) {
    return jdbc.queryForObject(
        "SELECT " + column + " FROM crm_product_sync_state WHERE product_id = ?",
        Long.class,
        productId);
  }

  private String stateString(long productId, String column) {
    return jdbc.queryForObject(
        "SELECT " + column + " FROM crm_product_sync_state WHERE product_id = ?",
        String.class,
        productId);
  }

  private void insertCopy(long productId, long shopId, String weidianItemId, long kolId) {
    jdbc.update(
        "INSERT INTO crm_kol_item(id, tenant_id, kol_id, product_id, shop_id, weidian_item_id,"
            + " link_code, source, valid_from, create_time, update_time)"
            + " VALUES (?, 1, ?, ?, ?, ?, ?, 'IMPORT', now(), now(), now())",
        productId + 700000L + kolId % 1000,
        kolId,
        productId,
        shopId,
        weidianItemId,
        String.format("KPL-%012X", kolId));
  }

  private JsonNode refresh(long productId) throws Exception {
    MvcResult result =
        mvc.perform(post(BASE + "/" + productId + "/remote-refreshes").header(TOKEN, adminToken))
            .andExpect(status().isOk())
            .andReturn();
    return json.readTree(result.getResponse().getContentAsString()).path("data");
  }

  private void assertListOnly(String syncStatus, long productId) throws Exception {
    MvcResult result =
        mvc.perform(get(BASE).param("syncStatus", syncStatus).header(TOKEN, adminToken))
            .andExpect(status().isOk())
            .andReturn();
    JsonNode data = json.readTree(result.getResponse().getContentAsString()).path("data");
    assertThat(data.path("total").asInt()).as(syncStatus).isEqualTo(1);
    assertThat(data.path("items").get(0).path("id").asText())
        .as(syncStatus)
        .isEqualTo(Long.toString(productId));
    assertThat(data.path("items").get(0).path("syncStatus").asText()).isEqualTo(syncStatus);
  }

  private JsonNode listOne(String syncStatus) throws Exception {
    MvcResult result =
        mvc.perform(get(BASE).param("syncStatus", syncStatus).header(TOKEN, adminToken))
            .andExpect(status().isOk())
            .andReturn();
    return json.readTree(result.getResponse().getContentAsString())
        .path("data")
        .path("items")
        .get(0);
  }

  private ResultActions editRequest(
      long productId,
      long revision,
      String name,
      List<String> images,
      String price,
      Integer stock,
      String category)
      throws Exception {
    var body = json.createObjectNode();
    body.put("name", name);
    body.put("price", price);
    body.put("expectedRevision", revision);
    if (stock != null) {
      body.put("stock", stock);
    }
    if (category != null) {
      body.put("category", category);
    }
    var list = body.putArray("images");
    images.forEach(list::add);
    return mvc.perform(
        put(BASE + "/" + productId)
            .header(TOKEN, adminToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content(body.toString()));
  }

  private ResultActions editSkuRequest(
      long productId,
      long revision,
      String name,
      List<String> images,
      String price,
      List<JsonNode> skus)
      throws Exception {
    var body = json.createObjectNode();
    body.put("name", name);
    body.put("price", price);
    body.put("expectedRevision", revision);
    var list = body.putArray("images");
    images.forEach(list::add);
    var models = body.putArray("skus");
    skus.forEach(models::add);
    return mvc.perform(
        put(BASE + "/" + productId)
            .header(TOKEN, adminToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content(body.toString()));
  }

  private ObjectNode skuEdit(long id, String price, int stock) {
    ObjectNode sku = json.createObjectNode();
    sku.put("id", id);
    sku.put("price", price);
    sku.put("stock", stock);
    return sku;
  }

  private static List<String> skuPrices(ObjectNode item) {
    List<String> prices = new ArrayList<>();
    item.path("skus").forEach(sku -> prices.add(sku.path("price").asText()));
    return prices;
  }

  private static List<Integer> skuStocks(ObjectNode item) {
    List<Integer> stocks = new ArrayList<>();
    item.path("skus").forEach(sku -> stocks.add(sku.path("stock").asInt()));
    return stocks;
  }

  private JsonNode taskItems(long taskId) throws Exception {
    MvcResult result =
        mvc.perform(
                get("/admin-api/product/sync-tasks/" + taskId + "/items").header(TOKEN, adminToken))
            .andExpect(status().isOk())
            .andReturn();
    return json.readTree(result.getResponse().getContentAsString()).path("data").path("items");
  }

  /**
   * Registers a two-group item with the given attribute ids and models, the shape task 170 needs to
   * build items whose attribute ids differ between the source and the copy.
   */
  private ObjectNode skuItem(
      String itemId,
      String sellerId,
      String name,
      long[] colorIds,
      String[] colors,
      long[] sizeIds,
      String[] sizes,
      String[] skuIds,
      String[] attrIds,
      String[] prices,
      int[] stocks) {
    ObjectNode item = json.createObjectNode();
    item.put("itemid", itemId);
    item.put("item_name", name);
    item.put("seller_id", sellerId);
    item.put("stock", 0);
    item.put("status", "onsale");
    item.putArray("imgs").add("https://wd-test.geilicdn.com/" + itemId + "-a.jpg");
    item.putArray("itemDeliveryDTOs").addObject().put("deliveryId", 4).put("deliveryName", "快递发货");
    item.putObject("itemTemplateInfo").put("template_id", 0).put("template_name", "默认运费模版");
    ArrayNode attrList = item.putArray("attrList");
    ArrayNode colorValues = attrList.addObject().put("attrTitle", "颜色").putArray("attrValues");
    for (int i = 0; i < colorIds.length; i++) {
      colorValues.addObject().put("attrId", colorIds[i]).put("attrValue", colors[i]).put("img", "");
    }
    ArrayNode sizeValues = attrList.addObject().put("attrTitle", "尺寸").putArray("attrValues");
    for (int i = 0; i < sizeIds.length; i++) {
      sizeValues.addObject().put("attrId", sizeIds[i]).put("attrValue", sizes[i]).put("img", "");
    }
    ArrayNode skus = item.putArray("skus");
    for (int i = 0; i < skuIds.length; i++) {
      skus.addObject()
          .put("id", skuIds[i])
          .put("attr_ids", attrIds[i])
          .put("price", prices[i])
          .put("stock", stocks[i]);
    }
    return WEIDIAN.item(itemId, item.toString());
  }

  private JsonNode detail(long productId) throws Exception {
    MvcResult result =
        mvc.perform(get(BASE + "/" + productId).header(TOKEN, adminToken))
            .andExpect(status().isOk())
            .andReturn();
    return json.readTree(result.getResponse().getContentAsString()).path("data");
  }

  private long createShop(String name) throws Exception {
    return createShop(name, SHOP_WEIDIAN_ID);
  }

  private long createShop(String name, String weidianShopId) throws Exception {
    MvcResult result =
        mvc.perform(
                post("/admin-api/product/shops")
                    .header(TOKEN, adminToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        "{\"shopName\":\""
                            + name
                            + "\",\"channel\":\"WEIDIAN\",\"weidianShopId\":\""
                            + weidianShopId
                            + "\"}"))
            .andExpect(status().isOk())
            .andReturn();
    return Long.parseLong(
        json.readTree(result.getResponse().getContentAsString()).path("data").path("id").asText());
  }

  private void authorize(long shopId) throws Exception {
    authorize(shopId, SHOP_WEIDIAN_ID);
  }

  /** Self-use credentials make the fake the token endpoint; no OAuth browser round trip. */
  private void authorize(long shopId, String weidianShopId) throws Exception {
    WEIDIAN.stubItemList(weidianShopId);
    mvc.perform(
            put("/admin-api/integration/weidian/shops/" + shopId + "/self-use")
                .header(TOKEN, adminToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"appKey\":\"t168-app\",\"appSecret\":\"t168-secret\"}"))
        .andExpect(status().isOk());
  }

  private long insertProduct(long shopId, String itemId, String name, String imageUrl) {
    long id = 1680000L + Long.parseLong(itemId.substring(itemId.length() - 3)) * 10;
    jdbc.update(
        "INSERT INTO crm_product(id, tenant_id, product_code, shop_id, weidian_item_id, name,"
            + " image_url, price, price_currency, status, images, create_time, update_time)"
            + " VALUES (?, 1, ?, ?, ?, ?, ?, 10.00, 'CNY', 1, '[]'::jsonb, now(), now())",
        id,
        "P" + id,
        shopId,
        itemId,
        name,
        imageUrl);
    return id;
  }

  private void insertState(long productId, String syncStatus) {
    jdbc.update(
        "INSERT INTO crm_product_sync_state(id, tenant_id, product_id, revision,"
            + " source_synced_revision, copy_synced_revision, remote_snapshot, sync_status,"
            + " copy_total, copy_failed, create_time, update_time)"
            + " VALUES (?, 1, ?, 1, 1, 1, '{}'::jsonb, ?, 0, 0, now(), now())",
        productId + 500000,
        productId,
        syncStatus);
  }

  private void insertCopy(long productId, long kolId, String linkCode, String validTo) {
    jdbc.update(
        "INSERT INTO crm_kol_item(id, tenant_id, kol_id, product_id, shop_id, weidian_item_id,"
            + " link_code, source, valid_from, valid_to, create_time, update_time)"
            + " VALUES (?, 1, ?, ?, (SELECT id FROM crm_shop LIMIT 1), ?, ?, 'IMPORT', now(), "
            + (validTo == null ? "NULL" : "now()")
            + ", now(), now())",
        productId + 700000 + kolId % 1000,
        kolId,
        productId,
        "99" + kolId,
        linkCode);
  }
}
