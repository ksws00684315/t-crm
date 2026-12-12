package com.tcrm.admin.product;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tcrm.admin.CompanySessions;
import com.tcrm.admin.FakeWeidian;
import com.tcrm.admin.WeidianTestProperties;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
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

  @Autowired
  ProductSyncIT(MockMvc mvc, JdbcTemplate jdbc, ObjectMapper json) {
    this.mvc = mvc;
    this.jdbc = jdbc;
    this.json = json;
  }

  private String adminToken;

  @BeforeEach
  void resetData() throws Exception {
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
  void shouldFollowTheEditedCover_whenTheImageChanges() throws Exception {
    long shopId = createShop("t168_图片店");
    authorize(shopId);
    long productId = insertProduct(shopId, "910008", "t168_图片商品", "https://img.test/old.jpg");
    WEIDIAN.simpleItem("910008", SHOP_WEIDIAN_ID, "t168_图片商品", "20.00", 7, false).putArray("skus");
    mvc.perform(post(BASE + "/" + productId + "/remote-refreshes").header(TOKEN, adminToken))
        .andExpect(status().isOk());

    JsonNode refreshed = detail(productId);
    assertThat(refreshed.path("imageUrl").asText())
        .isEqualTo("https://wd-test.geilicdn.com/910008-a.jpg");

    // A name-only edit (same cover) keeps the refreshed image list.
    mvc.perform(editBody(productId, refreshed.path("imageUrl").asText()))
        .andExpect(status().isOk());
    JsonNode kept = detail(productId);
    assertThat(kept.path("images").get(0).asText())
        .isEqualTo("https://wd-test.geilicdn.com/910008-a.jpg");

    // Changing the cover clears the refreshed list so list and detail show the edited image.
    mvc.perform(editBody(productId, "https://img.test/new.jpg")).andExpect(status().isOk());
    JsonNode edited = detail(productId);
    assertThat(edited.path("imageUrl").asText()).isEqualTo("https://img.test/new.jpg");
    assertThat(edited.path("images")).hasSize(1);
    assertThat(edited.path("images").get(0).asText()).isEqualTo("https://img.test/new.jpg");
    assertThat(
            jdbc.queryForObject(
                "SELECT images::text FROM crm_product WHERE id = ?", String.class, productId))
        .isEqualTo("[]");

    // Clearing the cover leaves no image at all: the fallback list is empty too.
    mvc.perform(editBody(productId, "")).andExpect(status().isOk());
    JsonNode cleared = detail(productId);
    assertThat(cleared.path("imageUrl").isNull()).isTrue();
    assertThat(cleared.path("images")).hasSize(0);
    assertThat(
            jdbc.queryForObject(
                "SELECT image_url FROM crm_product WHERE id = ?", String.class, productId))
        .isNull();
    assertThat(
            jdbc.queryForObject(
                "SELECT images::text FROM crm_product WHERE id = ?", String.class, productId))
        .isEqualTo("[]");
    assertThat(listOne("SYNCED").path("images")).hasSize(0);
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

  private MockHttpServletRequestBuilder editBody(long productId, String imageUrl) {
    return put(BASE + "/" + productId)
        .header(TOKEN, adminToken)
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"name\":\"t168_改名\",\"imageUrl\":\"" + imageUrl + "\",\"price\":\"20.00\"}");
  }

  private JsonNode detail(long productId) throws Exception {
    MvcResult result =
        mvc.perform(get(BASE + "/" + productId).header(TOKEN, adminToken))
            .andExpect(status().isOk())
            .andReturn();
    return json.readTree(result.getResponse().getContentAsString()).path("data");
  }

  private long createShop(String name) throws Exception {
    MvcResult result =
        mvc.perform(
                post("/admin-api/product/shops")
                    .header(TOKEN, adminToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        "{\"shopName\":\""
                            + name
                            + "\",\"channel\":\"WEIDIAN\",\"weidianShopId\":\""
                            + SHOP_WEIDIAN_ID
                            + "\"}"))
            .andExpect(status().isOk())
            .andReturn();
    return Long.parseLong(
        json.readTree(result.getResponse().getContentAsString()).path("data").path("id").asText());
  }

  /** Self-use credentials make the fake the token endpoint; no OAuth browser round trip. */
  private void authorize(long shopId) throws Exception {
    WEIDIAN.stubItemList(SHOP_WEIDIAN_ID);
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
