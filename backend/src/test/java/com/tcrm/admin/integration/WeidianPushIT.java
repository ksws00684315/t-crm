package com.tcrm.admin.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tcrm.admin.WeidianTestProperties;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Task 167: the public Weidian push endpoint against PostgreSQL and Redis. */
@Tag("docker")
@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
class WeidianPushIT {
  private static final String PASSWORD = UUID.randomUUID().toString();
  private static final String PUSH = "/admin-api/integration/weidian/push";
  private static final long SHOP_ONE = 16701;
  private static final long SHOP_TWO = 16702;
  private static final String SHOP_ONE_WEIDIAN_ID = "167001";
  private static final String SHOP_TWO_WEIDIAN_ID = "167002";

  @Container
  static final PostgreSQLContainer PG =
      new PostgreSQLContainer("postgres:17.11")
          .withDatabaseName("tcrm")
          .withUsername("tcrm")
          .withPassword(UUID.randomUUID().toString());

  @Container
  static final GenericContainer<?> REDIS =
      new GenericContainer<>("redis:7.4.5").withExposedPorts(6379);

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", PG::getJdbcUrl);
    registry.add("spring.datasource.username", PG::getUsername);
    registry.add("spring.datasource.password", PG::getPassword);
    registry.add("spring.data.redis.host", REDIS::getHost);
    registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    registry.add("spring.data.redis.password", () -> "");
    registry.add("crm.bootstrap.username", () -> "bootstrap");
    registry.add("crm.bootstrap.password", () -> PASSWORD);
    registry.add("crm.link.base-url", () -> "https://t.example.test");
    registry.add("crm.kol-portal.base-url", () -> "https://kol.example.test");
    registry.add("crm.link.click-consumer.enabled", () -> "false");
    WeidianTestProperties.register(registry);
  }

  private final MockMvc mvc;
  private final JdbcTemplate jdbc;

  @Autowired
  WeidianPushIT(MockMvc mvc, JdbcTemplate jdbc) {
    this.mvc = mvc;
    this.jdbc = jdbc;
  }

  @BeforeEach
  void prepare() {
    jdbc.update("DELETE FROM crm_weidian_push_inbox");
    jdbc.update("DELETE FROM crm_shop WHERE id IN (?, ?)", SHOP_ONE, SHOP_TWO);
    jdbc.update(
        "INSERT INTO sys_tenant(id,tenant_code,name,status,edition,create_time,update_time,"
            + "is_deleted) VALUES(2,'t167','t167 company',1,'DISTRIBUTION',now(),now(),false)"
            + " ON CONFLICT (id) DO NOTHING");
    jdbc.update(
        "INSERT INTO crm_shop(id,tenant_id,shop_code,shop_name,weidian_shop_id,status,"
            + "create_time,update_time) VALUES(?,1,'SHOP-016701','t167 shop one',?,1,now(),now())",
        SHOP_ONE,
        SHOP_ONE_WEIDIAN_ID);
    jdbc.update(
        "INSERT INTO crm_shop(id,tenant_id,shop_code,shop_name,weidian_shop_id,status,"
            + "create_time,update_time) VALUES(?,2,'SHOP-016702','t167 shop two',?,1,now(),now())",
        SHOP_TWO,
        SHOP_TWO_WEIDIAN_ID);
  }

  @Test
  void shouldStoreItemChangeFromPostFormAndGetQueryWithoutLogin() throws Exception {
    String postContent = itemChange("t167_post", SHOP_ONE_WEIDIAN_ID);
    mvc.perform(
            post(PUSH)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("content", postContent))
        .andExpect(status().isOk())
        .andExpect(content().json("{\"status\":\"success\"}", true));

    Map<String, Object> postRow = row("t167_post");
    assertThat(((Number) postRow.get("tenant_id")).longValue()).isEqualTo(1L);
    assertThat(postRow.get("source")).isEqualTo("PUSH");
    assertThat(postRow.get("msg_type")).isEqualTo("weidian.item.change");
    assertThat(postRow.get("weidian_shop_id")).isEqualTo(SHOP_ONE_WEIDIAN_ID);
    assertThat(postRow.get("item_id")).isEqualTo("1111111");
    assertThat(((Number) postRow.get("change_type")).intValue()).isEqualTo(2);
    assertThat(postRow.get("payload")).isEqualTo(postContent);
    assertThat(postRow.get("status")).isEqualTo("received");
    assertThat(((Number) postRow.get("attempts")).intValue()).isZero();
    assertThat(debounceSeconds("t167_post")).isEqualByComparingTo(BigDecimal.valueOf(30));

    String getContent = itemChange("t167_get", SHOP_ONE_WEIDIAN_ID);
    mvc.perform(get(PUSH).param("content", getContent))
        .andExpect(status().isOk())
        .andExpect(content().json("{\"status\":\"success\"}", true));
    assertThat(row("t167_get").get("payload")).isEqualTo(getContent);
  }

  @Test
  void shouldAcknowledgeWithoutStoringTestUnknownShopAndMalformedMessages() throws Exception {
    for (String content :
        List.of(
            "{\"type\":\"weidian.push.test\",\"shopId\":167001,\"seq\":\"t167_test\"}",
            itemChange("t167_unknown_shop", "999999"),
            "not json",
            "{\"type\":\"weidian.item.change\",\"shopId\":167001}")) {
      mvc.perform(get(PUSH).param("content", content))
          .andExpect(status().isOk())
          .andExpect(content().json("{\"status\":\"success\"}", true));
    }
    mvc.perform(post(PUSH)).andExpect(status().isOk());

    assertThat(count()).isZero();
  }

  @Test
  void shouldKeepOneRowForDuplicateSeq() throws Exception {
    String content = itemChange("t167_duplicate", SHOP_ONE_WEIDIAN_ID);
    for (int i = 0; i < 2; i++) {
      mvc.perform(get(PUSH).param("content", content)).andExpect(status().isOk());
    }

    assertThat(count()).isEqualTo(1);
  }

  @Test
  void shouldStoreTheMessageInTheCompanyOwningTheShop() throws Exception {
    mvc.perform(get(PUSH).param("content", itemChange("t167_company_two", SHOP_TWO_WEIDIAN_ID)))
        .andExpect(status().isOk());

    assertThat(((Number) row("t167_company_two").get("tenant_id")).longValue()).isEqualTo(2L);
  }

  @Test
  void shouldTruncatePayloadLongerThan4000Characters() throws Exception {
    String base = itemChange("t167_long", SHOP_ONE_WEIDIAN_ID);
    String content =
        base.substring(0, base.length() - 1) + ",\"pad\":\"" + "x".repeat(5000) + "\"}";

    mvc.perform(get(PUSH).param("content", content)).andExpect(status().isOk());

    assertThat(row("t167_long").get("payload").toString()).hasSize(4000);
  }

  @Test
  void shouldStillRequireLoginForOtherAdminEndpoints() throws Exception {
    mvc.perform(get("/admin-api/integration/weidian/shops")).andExpect(status().isUnauthorized());
    mvc.perform(get("/admin-api/product/shops")).andExpect(status().isUnauthorized());
  }

  private Map<String, Object> row(String seq) {
    return jdbc.queryForMap("SELECT * FROM crm_weidian_push_inbox WHERE seq = ?", seq);
  }

  private int count() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM crm_weidian_push_inbox", Integer.class);
  }

  private BigDecimal debounceSeconds(String seq) {
    return jdbc.queryForObject(
        "SELECT EXTRACT(EPOCH FROM (next_attempt_at - received_at)) FROM crm_weidian_push_inbox"
            + " WHERE seq = ?",
        BigDecimal.class,
        seq);
  }

  private static String itemChange(String seq, String shopId) {
    return "{\"message\":{\"itemId\":\"1111111\",\"type\":2},\"shopId\":"
        + shopId
        + ",\"type\":\"weidian.item.change\",\"seq\":\""
        + seq
        + "\"}";
  }
}
