package com.tcrm.admin.product;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import cn.idev.excel.FastExcel;
import com.tcrm.admin.CompanySessions;
import com.tcrm.admin.TestWait;
import com.tcrm.admin.WeidianTestProperties;
import com.tcrm.admin.product.service.MappingImportColumn;
import com.tcrm.admin.product.service.ProductImportColumn;
import com.tcrm.admin.task.api.ImportTaskApi;
import java.io.ByteArrayOutputStream;
import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Task 05 against real PostgreSQL and Redis: migrations, mapping replace, concurrent exclusive
 * occupancy, partial mapping import, and task-file retention expiry.
 */
@Tag("docker")
@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
class ProductIT {
  private static final String PASSWORD = UUID.randomUUID().toString();
  private static final String TOKEN = "X-Admin-Token";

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
    WeidianTestProperties.register(r);
  }

  private final MockMvc mvc;
  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  private final DataSource dataSource;

  @Autowired
  ProductIT(MockMvc mvc, JdbcTemplate jdbc, ObjectMapper json, DataSource dataSource) {
    this.mvc = mvc;
    this.jdbc = jdbc;
    this.json = json;
    this.dataSource = dataSource;
  }

  private String adminToken;

  @BeforeEach
  void prepareIndependentData() throws Exception {
    jdbc.update("DELETE FROM crm_link_index_outbox");
    jdbc.update("DELETE FROM crm_kol_item");
    jdbc.update("DELETE FROM crm_product");
    jdbc.update("DELETE FROM crm_shop");
    jdbc.update("DELETE FROM crm_kol_bd_history");
    jdbc.update("DELETE FROM crm_kol");
    jdbc.update("DELETE FROM crm_task_file");
    jdbc.update("DELETE FROM crm_task");
    jdbc.update("DELETE FROM sys_user WHERE username <> 'bootstrap'");
    jdbc.update("DELETE FROM sys_user_tenant WHERE user_id NOT IN (SELECT id FROM sys_user)");
    adminToken = CompanySessions.companyAdmin(mvc, json, PASSWORD);
  }

  @Test
  void shouldApplyMigration_whenStarting() {
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_name = 'crm_shop'",
                Integer.class))
        .isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_name = 'crm_product'",
                Integer.class))
        .isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_name = 'crm_kol_item'",
                Integer.class))
        .isEqualTo(1);
  }

  @Test
  void shouldCreateWithinTwentyShopLimit_whenCreatedConcurrently() throws Exception {
    int attempts = 12;
    ExecutorService pool = Executors.newFixedThreadPool(attempts);
    try {
      List<Future<Integer>> results = new java.util.ArrayList<>();
      for (int i = 0; i < attempts; i++) {
        String weidianId = Integer.toString(5000 + i);
        Callable<Integer> create =
            () ->
                mvc.perform(
                        post("/admin-api/product/shops")
                            .header(TOKEN, adminToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(
                                "{\"shopName\":\"并发\",\"channel\":\"WEIDIAN\",\"weidianShopId\":\""
                                    + weidianId
                                    + "\"}"))
                    .andReturn()
                    .getResponse()
                    .getStatus();
        results.add(pool.submit(create));
      }
      int created = 0;
      for (Future<Integer> result : results) {
        int code = result.get();
        assertThat(code).isIn(200, 422);
        created += code == 200 ? 1 : 0;
      }
      assertThat(created).isEqualTo(attempts);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_shop", Integer.class))
          .isEqualTo(attempts);
      assertThat(
              jdbc.queryForObject("SELECT COUNT(DISTINCT shop_code) FROM crm_shop", Integer.class))
          .isEqualTo(attempts);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void shouldGenerateSequentialCompanyShopCodesAndDefaultCapacity() throws Exception {
    long first = createShop("店A", "6001");
    long second = createShop("店B", "6002");

    assertThat(
            jdbc.queryForObject("SELECT shop_code FROM crm_shop WHERE id = ?", String.class, first))
        .isEqualTo("SHOP-100000");
    assertThat(
            jdbc.queryForObject(
                "SELECT shop_code FROM crm_shop WHERE id = ?", String.class, second))
        .isEqualTo("SHOP-100001");
    assertThat(
            jdbc.queryForObject(
                "SELECT max_items FROM crm_shop WHERE id = ?", Integer.class, first))
        .isEqualTo(20000);
  }

  @Test
  void shouldStartShopCodesIndependentlyForEachCompany() throws Exception {
    createShop("t37_first_company", "370001");
    String unique = UUID.randomUUID().toString().substring(0, 8);
    var company =
        CompanySessions.openCompany(mvc, json, PASSWORD, "t37-" + unique, "t37_" + unique);
    mvc.perform(
            post("/admin-api/product/shops")
                .header(TOKEN, company.token())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"shopName\":\"t37_second_company\",\"channel\":\"WEIDIAN\",\"weidianShopId\":\"370002\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.shopCode").value("SHOP-100000"));
    assertThat(
            jdbc.queryForList(
                "SELECT shop_code FROM crm_shop WHERE weidian_shop_id IN ('370001','370002')",
                String.class))
        .containsExactly("SHOP-100000", "SHOP-100000");
  }

  @Test
  void shouldReplaceExclusiveItem_keepingSingleCurrentMapping() throws Exception {
    long shopId = createShop("店A", "1001");
    String kolCode = createKol("Alice", "alice@example.com");
    String productCode = importProduct(shopId, "2001", "鞋");
    Long kolId =
        jdbc.queryForObject("SELECT id FROM crm_kol WHERE kol_code = ?", Long.class, kolCode);
    Long productId =
        jdbc.queryForObject(
            "SELECT id FROM crm_product WHERE product_code = ?", Long.class, productCode);

    importMapping("1001", "9001", kolCode, productCode);
    importMapping("1001", "9002", kolCode, productCode);

    Integer current =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM crm_kol_item WHERE kol_id = ? AND product_id = ? AND valid_to IS NULL",
            Integer.class,
            kolId,
            productId);
    assertThat(current).isEqualTo(1);
    String activeItem =
        jdbc.queryForObject(
            "SELECT weidian_item_id FROM crm_kol_item WHERE kol_id = ? AND product_id = ? AND valid_to IS NULL",
            String.class,
            kolId,
            productId);
    assertThat(activeItem).isEqualTo("9002");
    Instant closed =
        jdbc.queryForObject(
            "SELECT valid_to FROM crm_kol_item WHERE weidian_item_id = '9001'", Instant.class);
    assertThat(closed).isNotNull();
  }

  @Test
  void shouldAllowOnlyOneWinner_whenTwoTransactionsClaimSameExclusiveItem() throws Exception {
    long shopId = createShop("店B", "1002");
    String kol1 = createKol("Bob", "bob@example.com");
    String kol2 = createKol("Carol", "carol@example.com");
    String productCode = importProduct(shopId, "2002", "包");

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Callable<Boolean> one = () -> tryImport("1002", "9100", kol1, productCode);
      Callable<Boolean> two = () -> tryImport("1002", "9100", kol2, productCode);
      Future<Boolean> a = pool.submit(one);
      Future<Boolean> b = pool.submit(two);
      boolean first = a.get();
      boolean second = b.get();
      assertThat(first || second).isTrue();
      assertThat(first && second).isFalse();
      Integer current =
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM crm_kol_item WHERE shop_id = ? AND weidian_item_id = '9100' AND valid_to IS NULL",
              Integer.class,
              shopId);
      assertThat(current).isEqualTo(1);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void shouldProducePartialErrorFile_whenMappingImportHasBadRows() throws Exception {
    long shopId = createShop("店C", "1003");
    String kolCode = createKol("Dave", "dave@example.com");
    String productCode = importProduct(shopId, "2003", "帽");
    byte[] workbook =
        mappingWorkbook(
            List.of(
                List.of("1003", "9201", kolCode, productCode),
                List.of("1003", "9201", kolCode, productCode), // duplicate exclusive in file
                List.of("1003", "9999", "KOL-ZZZ999", productCode))); // missing kol
    MvcResult submit =
        mvc.perform(
                multipart("/admin-api/product/kol-item-imports")
                    .file(
                        new MockMultipartFile(
                            "file", "m.xlsx", ImportTaskApi.XLSX_CONTENT_TYPE, workbook))
                    .header(TOKEN, adminToken))
            .andExpect(status().isAccepted())
            .andReturn();
    String taskId =
        json.readTree(submit.getResponse().getContentAsString())
            .path("data")
            .path("taskId")
            .asText();
    awaitTask(taskId);
    mvc.perform(get("/admin-api/task/tasks/" + taskId).header(TOKEN, adminToken))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.status").value("PARTIAL"))
        .andExpect(jsonPath("$.data.hasErrorFile").value(true));
  }

  /**
   * An original-product import and a mapping import of the same shop item overlap. SHARE locks hold
   * both inserts until they are both waiting, then exactly one claim may remain.
   */
  @Test
  void shouldRejectOneClaim_whenOriginalAndExclusiveImportsOverlap() throws Exception {
    long shopId = createShop("店E", "1005");
    String kolCode = createKol("Fay", "fay-product@example.com");
    String productCode = importProduct(shopId, "2005", "扣");
    try (Connection hold = dataSource.getConnection()) {
      hold.setAutoCommit(false);
      try (var statement = hold.createStatement()) {
        statement.execute("LOCK TABLE crm_product IN SHARE MODE");
        statement.execute("LOCK TABLE crm_kol_item IN SHARE MODE");
      }
      String productTask = submitProduct("1005", "9001", "争");
      String mappingTask = submitMapping("1005", "9001", kolCode, productCode);
      awaitLockWaiters(2);
      hold.commit();
      JsonNode product = awaitTask(productTask);
      JsonNode mapping = awaitTask(mappingTask);
      assertThat(List.of(product.path("status").asText(), mapping.path("status").asText()))
          .containsExactlyInAnyOrder("SUCCESS", "FAILED");
    }
    int products =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM crm_product WHERE weidian_item_id = '9001' AND is_deleted = FALSE",
            Integer.class);
    int exclusives =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM crm_kol_item WHERE weidian_item_id = '9001' AND valid_to IS NULL",
            Integer.class);
    assertThat(products + exclusives).isEqualTo(1);
  }

  @Test
  void shouldReturnTaskFileExpired_afterRetentionCleanup() throws Exception {
    long shopId = createShop("店D", "1004");
    String kolCode = createKol("Eve", "eve@example.com");
    String productCode = importProduct(shopId, "2004", "袜");
    byte[] workbook = mappingWorkbook(List.of(List.of("1004", "9301", "KOL-ZZZ999", productCode)));
    MvcResult submit =
        mvc.perform(
                multipart("/admin-api/product/kol-item-imports")
                    .file(
                        new MockMultipartFile(
                            "file", "m.xlsx", ImportTaskApi.XLSX_CONTENT_TYPE, workbook))
                    .header(TOKEN, adminToken))
            .andExpect(status().isAccepted())
            .andReturn();
    String taskId =
        json.readTree(submit.getResponse().getContentAsString())
            .path("data")
            .path("taskId")
            .asText();
    awaitTask(taskId);
    // Simulate 30-day retention cleanup: remove the ERROR file row (same as TaskFileRetentionJob).
    jdbc.update(
        "DELETE FROM crm_task_file WHERE task_id = ? AND kind = 'ERROR'", Long.valueOf(taskId));
    mvc.perform(get("/admin-api/task/tasks/" + taskId + "/error-file").header(TOKEN, adminToken))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.errorCode").value("TASK_FILE_EXPIRED"));
  }

  @Test
  void shouldOrderByAdjustedTimeWithNullsLastTiesAndStablePages_whenAdjustedOrderGiven()
      throws Exception {
    var fixture = seedAdjustedProducts();
    try {
      assertThat(orderedProductIds(adminToken, fixture.shopId(), "asc", 1, 20))
          .containsExactly("950001", "950004", "950002", "950003", "950005");
      assertThat(orderedProductIds(adminToken, fixture.shopId(), "desc", 1, 20))
          .containsExactly("950003", "950004", "950002", "950001", "950005");

      List<String> paged = new ArrayList<>();
      for (int page = 1; page <= 3; page++) {
        var root = listProducts(adminToken, fixture.shopId(), "asc", page, 2);
        assertThat(root.path("data").path("total").asLong()).isEqualTo(5);
        root.path("data").path("items").forEach(item -> paged.add(item.path("id").asText()));
      }
      assertThat(paged)
          .containsExactly("950001", "950004", "950002", "950003", "950005")
          .doesNotHaveDuplicates();

      // Explicit empty parameter falls back to default sorting without failing validation.
      var defaultPage = listProducts(adminToken, fixture.shopId(), "", 1, 20);
      assertThat(defaultPage.path("data").path("total").asLong()).isEqualTo(5);
      assertThat(defaultPage.path("data").path("items").size()).isEqualTo(5);
    } finally {
      cleanupAdjustedProducts(fixture.shopId(), fixture.otherShopId());
    }
  }

  @Test
  void shouldIsolateProductsAndSortLogsByTenant_whenOtherCompanyHasNewerLogs() throws Exception {
    var fixture = seedAdjustedProducts();
    try {
      assertThat(orderedProductIds(adminToken, null, "desc", 1, 50))
          .containsExactly("950003", "950004", "950002", "950001", "950005");

      var other = listProducts(fixture.otherToken(), fixture.otherShopId(), "asc", 1, 20);
      assertThat(other.path("data").path("total").asLong()).isEqualTo(1);
      assertThat(other.path("data").path("items").size()).isEqualTo(1);
      var otherRow = other.path("data").path("items").get(0);
      assertThat(otherRow.path("id").asText()).isEqualTo("960001");
      assertThat(Instant.parse(otherRow.path("adjustedAt").asText()))
          .isEqualTo(Instant.parse("2026-12-26T10:00:00Z"));

      JsonNode first = null;
      JsonNode withoutLog = null;
      for (JsonNode row :
          listProducts(adminToken, fixture.shopId(), "asc", 1, 20).path("data").path("items")) {
        if ("950001".equals(row.path("id").asText())) {
          first = row;
        } else if ("950005".equals(row.path("id").asText())) {
          withoutLog = row;
        }
      }
      assertThat(first).isNotNull();
      assertThat(Instant.parse(first.path("adjustedAt").asText()))
          .isEqualTo(Instant.parse("2026-12-20T10:00:00Z"));
      assertThat(withoutLog).isNotNull();
      assertThat(withoutLog.path("adjustedAt").isNull()).isTrue();
    } finally {
      cleanupAdjustedProducts(fixture.shopId(), fixture.otherShopId());
    }
  }

  private record AdjustedFixture(long shopId, long otherShopId, String otherToken) {}

  private AdjustedFixture seedAdjustedProducts() throws Exception {
    long shopId = createShop("t_adj_main", "963001");
    long tenantId =
        jdbc.queryForObject("SELECT tenant_id FROM crm_shop WHERE id = ?", Long.class, shopId);
    String unique = UUID.randomUUID().toString().substring(0, 8);
    var company =
        CompanySessions.openCompany(mvc, json, PASSWORD, "tadj-" + unique, "tadj_" + unique);
    MvcResult otherShop =
        mvc.perform(
                post("/admin-api/product/shops")
                    .header(TOKEN, company.token())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        "{\"shopName\":\"t_adj_other\",\"channel\":\"WEIDIAN\","
                            + "\"weidianShopId\":\"963002\"}"))
            .andExpect(status().isOk())
            .andReturn();
    long otherShopId =
        Long.parseLong(
            json.readTree(otherShop.getResponse().getContentAsString())
                .path("data")
                .path("id")
                .asText());

    jdbc.update(
        """
        INSERT INTO crm_product (id, product_code, shop_id, tenant_id, weidian_item_id, name,
          price, status, create_time, update_time)
        VALUES (950001, 'PADJ001', ?, ?, '963101', 't_adj_p1', 10, 1, now(), now()),
               (950002, 'PADJ002', ?, ?, '963102', 't_adj_p2', 10, 1, now(), now()),
               (950003, 'PADJ003', ?, ?, '963103', 't_adj_p3', 10, 1, now(), now()),
               (950004, 'PADJ004', ?, ?, '963104', 't_adj_p4', 10, 1, now(), now()),
               (950005, 'PADJ005', ?, ?, '963105', 't_adj_p5', 10, 1, now(), now()),
               (960001, 'PADJ006', ?, ?, '963106', 't_adj_p6', 10, 1, now(), now())
        """,
        shopId,
        tenantId,
        shopId,
        tenantId,
        shopId,
        tenantId,
        shopId,
        tenantId,
        shopId,
        tenantId,
        otherShopId,
        company.tenantId());
    jdbc.update(
        """
        INSERT INTO crm_product_update_log
          (tenant_id, product_id, revision, origin, changed_fields, update_time)
        VALUES (?, 950001, 1, 'MANUAL', 'price', '2026-12-19T10:00:00Z'),
               (?, 950001, 2, 'MANUAL', 'price', '2026-12-20T10:00:00Z'),
               (?, 950002, 1, 'MANUAL', 'price', '2026-12-21T10:00:00Z'),
               (?, 950003, 1, 'MANUAL', 'price', '2026-12-22T10:00:00Z'),
               (?, 950004, 1, 'MANUAL', 'price', '2026-12-21T10:00:00Z'),
               (?, 950002, 1, 'MANUAL', 'price', '2026-12-25T10:00:00Z'),
               (?, 960001, 1, 'MANUAL', 'price', '2026-12-26T10:00:00Z')
        """,
        tenantId,
        tenantId,
        tenantId,
        tenantId,
        tenantId,
        company.tenantId(),
        company.tenantId());
    return new AdjustedFixture(shopId, otherShopId, company.token());
  }

  private void cleanupAdjustedProducts(long shopId, long otherShopId) {
    jdbc.update(
        "DELETE FROM crm_product_update_log WHERE product_id IN"
            + " (950001, 950002, 950003, 950004, 950005, 960001)");
    jdbc.update(
        "DELETE FROM crm_product WHERE id IN (950001, 950002, 950003, 950004, 950005, 960001)");
    jdbc.update("DELETE FROM crm_shop WHERE id IN (?, ?)", shopId, otherShopId);
  }

  private JsonNode listProducts(String token, Long shopId, String adjustedOrder, int page, int size)
      throws Exception {
    var request =
        get("/admin-api/product/products")
            .param("page", String.valueOf(page))
            .param("size", String.valueOf(size))
            .header(TOKEN, token);
    if (shopId != null) {
      request.param("shopId", String.valueOf(shopId));
    }
    if (adjustedOrder != null) {
      request.param("adjustedOrder", adjustedOrder);
    }
    MvcResult result = mvc.perform(request).andExpect(status().isOk()).andReturn();
    return json.readTree(result.getResponse().getContentAsString());
  }

  private List<String> orderedProductIds(
      String token, Long shopId, String adjustedOrder, int page, int size) throws Exception {
    List<String> ids = new ArrayList<>();
    for (JsonNode item :
        listProducts(token, shopId, adjustedOrder, page, size).path("data").path("items")) {
      ids.add(item.path("id").asText());
    }
    return ids;
  }

  private long createShop(String name, String weidianId) throws Exception {
    MvcResult result =
        mvc.perform(
                post("/admin-api/product/shops")
                    .header(TOKEN, adminToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        "{\"shopName\":\""
                            + name
                            + "\",\"channel\":\"WEIDIAN\",\"weidianShopId\":\""
                            + weidianId
                            + "\"}"))
            .andExpect(status().isOk())
            .andReturn();
    return Long.parseLong(
        json.readTree(result.getResponse().getContentAsString()).path("data").path("id").asText());
  }

  private String createKol(String name, String email) throws Exception {
    MvcResult result =
        mvc.perform(
                post("/admin-api/kol/kols")
                    .header(TOKEN, adminToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        "{\"name\":\""
                            + name
                            + "\",\"email\":\""
                            + email
                            + "\",\"country\":\"US\",\"socialAccounts\":[]}"))
            .andExpect(status().isOk())
            .andReturn();
    return json.readTree(result.getResponse().getContentAsString())
        .path("data")
        .path("kolCode")
        .asText();
  }

  private String importProduct(long shopId, String itemId, String name) throws Exception {
    String weidianShopId = weidianShop(shopId);
    byte[] workbook =
        productWorkbook(List.of(List.of("", weidianShopId, itemId, name, "", "", "10.00", "")));
    MvcResult submit =
        mvc.perform(
                multipart("/admin-api/product/product-imports")
                    .file(
                        new MockMultipartFile(
                            "file", "p.xlsx", ImportTaskApi.XLSX_CONTENT_TYPE, workbook))
                    .header(TOKEN, adminToken))
            .andExpect(status().isAccepted())
            .andReturn();
    String taskId =
        json.readTree(submit.getResponse().getContentAsString())
            .path("data")
            .path("taskId")
            .asText();
    awaitTask(taskId);
    return jdbc.queryForObject(
        "SELECT product_code FROM crm_product WHERE weidian_item_id = ?", String.class, itemId);
  }

  private void importMapping(String shop, String item, String kol, String product)
      throws Exception {
    assertThat(tryImport(shop, item, kol, product)).isTrue();
  }

  private boolean tryImport(String shop, String item, String kol, String product) throws Exception {
    byte[] workbook = mappingWorkbook(List.of(List.of(shop, item, kol, product)));
    MvcResult submit =
        mvc.perform(
                multipart("/admin-api/product/kol-item-imports")
                    .file(
                        new MockMultipartFile(
                            "file", "m.xlsx", ImportTaskApi.XLSX_CONTENT_TYPE, workbook))
                    .header(TOKEN, adminToken))
            .andExpect(status().isAccepted())
            .andReturn();
    String taskId =
        json.readTree(submit.getResponse().getContentAsString())
            .path("data")
            .path("taskId")
            .asText();
    JsonNode task = awaitTask(taskId);
    return "SUCCESS".equals(task.path("status").asText());
  }

  private String weidianShop(long shopId) {
    return jdbc.queryForObject(
        "SELECT weidian_shop_id FROM crm_shop WHERE id = ?", String.class, shopId);
  }

  private String submitProduct(String shopWeidian, String itemId, String name) throws Exception {
    byte[] workbook =
        productWorkbook(List.of(List.of("", shopWeidian, itemId, name, "", "", "10.00", "")));
    return submit("/admin-api/product/product-imports", workbook, "p.xlsx");
  }

  private String submitMapping(String shop, String item, String kol, String product)
      throws Exception {
    return submit(
        "/admin-api/product/kol-item-imports",
        mappingWorkbook(List.of(List.of(shop, item, kol, product))),
        "m.xlsx");
  }

  private String submit(String path, byte[] workbook, String filename) throws Exception {
    MvcResult submit =
        mvc.perform(
                multipart(path)
                    .file(
                        new MockMultipartFile(
                            "file", filename, ImportTaskApi.XLSX_CONTENT_TYPE, workbook))
                    .header(TOKEN, adminToken))
            .andExpect(status().isAccepted())
            .andReturn();
    return json.readTree(submit.getResponse().getContentAsString())
        .path("data")
        .path("taskId")
        .asText();
  }

  private void awaitLockWaiters(int expected) {
    TestWait.until(
        java.time.Duration.ofSeconds(5),
        java.time.Duration.ofMillis(25),
        () -> {
          Integer waiting =
              jdbc.queryForObject("SELECT COUNT(*) FROM pg_locks WHERE NOT granted", Integer.class);
          return waiting != null && waiting >= expected;
        },
        "Expected " + expected + " imports waiting on the table lock");
  }

  private JsonNode awaitTask(String taskId) throws Exception {
    JsonNode[] holder = new JsonNode[1];
    TestWait.until(
        java.time.Duration.ofSeconds(30),
        java.time.Duration.ofMillis(100),
        () -> {
          try {
            MvcResult result =
                mvc.perform(get("/admin-api/task/tasks/" + taskId).header(TOKEN, adminToken))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode data = json.readTree(result.getResponse().getContentAsString()).path("data");
            String status = data.path("status").asText();
            if ("SUCCESS".equals(status) || "PARTIAL".equals(status) || "FAILED".equals(status)) {
              holder[0] = data;
              return true;
            }
            return false;
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
        },
        "task " + taskId + " did not finish");
    return holder[0];
  }

  private static byte[] productWorkbook(List<List<String>> rows) {
    return workbook(com.tcrm.admin.TestTemplates.render(ProductImportColumn.headerKeys()), rows);
  }

  private static byte[] mappingWorkbook(List<List<String>> rows) {
    return workbook(com.tcrm.admin.TestTemplates.render(MappingImportColumn.headerKeys()), rows);
  }

  private static byte[] workbook(List<String> headers, List<List<String>> rows) {
    List<List<String>> head = headers.stream().map(List::of).toList();
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    FastExcel.write(out).head(head).sheet("Sheet1").doWrite(rows);
    return out.toByteArray();
  }
}
