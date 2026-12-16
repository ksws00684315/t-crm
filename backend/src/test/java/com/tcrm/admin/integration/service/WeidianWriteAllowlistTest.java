package com.tcrm.admin.integration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.tcrm.admin.integration.api.WeidianBusinessApi.AddItemRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.AddItemSku;
import com.tcrm.admin.integration.api.WeidianBusinessApi.AddItemSkuRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.DeleteItemRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.DeleteItemSkuRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemOnSaleRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemStockUpdate;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemStockUpdateRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.SaveItemDetailBlock;
import com.tcrm.admin.integration.api.WeidianBusinessApi.SaveItemDetailRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.UpdateItemRequest;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The preview/verification write guard: with {@code crm.weidian.write-allowlist} set, only the
 * listed vdian item ids may be written and a refusal must happen before any HTTP request. Requests
 * go through a real {@link MockWebServer}, so every case asserts the actual HTTP request count and,
 * when allowed, the request body's target item id and payload.
 */
class WeidianWriteAllowlistTest {
  private static final long SHOP_ID = 1L;
  private static final String ALLOWED = "7001";
  private static final String ALLOWLIST = " 7001 , 7002 ";
  private static final String OK_BODY =
      "{\"status\":{\"status_code\":0},\"result\":{\"itemid\":424242}}";

  private final JsonMapper json = JsonMapper.builder().build();
  private MockWebServer server;

  @BeforeEach
  void start() throws IOException {
    server = new MockWebServer();
    server.setDispatcher(
        new Dispatcher() {
          @Override
          public MockResponse dispatch(RecordedRequest request) {
            return new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(OK_BODY);
          }
        });
    server.start();
  }

  @AfterEach
  void stop() throws IOException {
    server.shutdown();
  }

  @Test
  void shouldRefuseAddItemWithoutHttpRequest_whenAllowlistIsConfigured() throws Exception {
    assertRefused("vdian.item.add", () -> api(ALLOWLIST).addItem(SHOP_ID, addRequest("created")));
  }

  @Test
  void shouldRefuseSaveItemDetailWithoutHttpRequest_whenAllowlistIsConfigured() throws Exception {
    assertRefused(
        "vdian.item.saveItemDetail", () -> api(ALLOWLIST).saveItemDetail(SHOP_ID, detailRequest()));
  }

  @Test
  void shouldRefuseItemOnSaleWithoutHttpRequest_whenTargetIsOutsideAllowlist() throws Exception {
    assertRefused(
        "8001", () -> api(ALLOWLIST).itemOnSale(SHOP_ID, new ItemOnSaleRequest("8001", "onsale")));
  }

  @Test
  void shouldRefuseDeleteItemWithoutHttpRequest_whenTargetIsOutsideAllowlist() throws Exception {
    assertRefused("8001", () -> api(ALLOWLIST).deleteItem(SHOP_ID, new DeleteItemRequest("8001")));
  }

  @Test
  void shouldRefuseUpdateItemWithoutHttpRequest_whenTargetIsOutsideAllowlist() throws Exception {
    assertRefused(
        "8001",
        () -> api(ALLOWLIST).updateItem(SHOP_ID, updateRequest(8001L, "secret-payload", null)));
  }

  @Test
  void shouldRefuseStockUpdateWithoutHttpRequest_whenTargetIsOutsideAllowlist() throws Exception {
    assertRefused(
        "8001",
        () ->
            api(ALLOWLIST)
                .updateItemStock(
                    SHOP_ID,
                    new ItemStockUpdateRequest(
                        "set", List.of(new ItemStockUpdate("8001", null, 5)))));
  }

  @Test
  void shouldRefuseAddItemSkuWithoutHttpRequest_whenTargetIsOutsideAllowlist() throws Exception {
    assertRefused(
        "8001",
        () ->
            api(ALLOWLIST)
                .addItemSku(SHOP_ID, new AddItemSkuRequest("8001", List.of(), List.of())));
  }

  @Test
  void shouldRefuseDeleteItemSkuWithoutHttpRequest_whenTargetIsOutsideAllowlist() throws Exception {
    assertRefused(
        "8001",
        () ->
            api(ALLOWLIST)
                .deleteItemSku(SHOP_ID, new DeleteItemSkuRequest("8001", List.of("9001"))));
  }

  @Test
  void shouldRefuseWholeStockUpdateWithoutHttpRequest_whenAnyItemIsOutsideAllowlist()
      throws Exception {
    assertRefused(
        "8001",
        () ->
            api(ALLOWLIST)
                .updateItemStock(
                    SHOP_ID,
                    new ItemStockUpdateRequest(
                        "set",
                        List.of(
                            new ItemStockUpdate(ALLOWED, null, 5),
                            new ItemStockUpdate("8001", null, 5)))));
  }

  @Test
  void shouldSendUpdateItemWithAllowedTargetAndPayload() throws Exception {
    JsonNode param =
        assertSent(
            "vdian.item.update",
            "1.5",
            () -> api(ALLOWLIST).updateItem(SHOP_ID, updateRequest(7001L, "allowed", "88.00")));

    assertThat(param.path("itemId").asLong()).isEqualTo(7001L);
    assertThat(param.path("itemName").asText()).isEqualTo("allowed");
    assertThat(param.path("price").asText()).isEqualTo("88.00");
  }

  @Test
  void shouldSendStockUpdateWithAllowedTargetAndPayload() throws Exception {
    JsonNode param =
        assertSent(
            "vdian.item.stock.update",
            "1.0",
            () ->
                api(ALLOWLIST)
                    .updateItemStock(
                        SHOP_ID,
                        new ItemStockUpdateRequest(
                            "set", List.of(new ItemStockUpdate(ALLOWED, "9001", 5)))));

    assertThat(param.path("type").asText()).isEqualTo("set");
    assertThat(param.path("items").get(0).path("item_id").asText()).isEqualTo(ALLOWED);
    assertThat(param.path("items").get(0).path("item_sku_id").asText()).isEqualTo("9001");
    assertThat(param.path("items").get(0).path("stock").asInt()).isEqualTo(5);
  }

  @Test
  void shouldSendAddItemSkuWithAllowedTargetAndPayload() throws Exception {
    JsonNode param =
        assertSent(
            "vdian.item.sku.add",
            "1.1",
            () ->
                api(ALLOWLIST)
                    .addItemSku(
                        SHOP_ID,
                        new AddItemSkuRequest(
                            ALLOWED,
                            List.of(),
                            List.of(
                                new AddItemSku("size", "1.50", "8", List.of(101L), null, null)))));

    assertThat(param.path("itemid").asText()).isEqualTo(ALLOWED);
    assertThat(param.path("skus").get(0).path("title").asText()).isEqualTo("size");
    assertThat(param.path("skus").get(0).path("price").asText()).isEqualTo("1.50");
    assertThat(param.path("skus").get(0).path("stock").asText()).isEqualTo("8");
    assertThat(param.path("skus").get(0).path("attr_ids").get(0).asLong()).isEqualTo(101L);
  }

  @Test
  void shouldSendDeleteItemSkuWithAllowedTargetAndPayload() throws Exception {
    JsonNode param =
        assertSent(
            "vdian.item.sku.delete",
            "1.1",
            () ->
                api(ALLOWLIST)
                    .deleteItemSku(
                        SHOP_ID, new DeleteItemSkuRequest(ALLOWED, List.of("9001", "9002"))));

    assertThat(param.path("itemid").asText()).isEqualTo(ALLOWED);
    assertThat(param.path("skus").get(0).asText()).isEqualTo("9001");
    assertThat(param.path("skus").get(1).asText()).isEqualTo("9002");
  }

  @Test
  void shouldSendItemOnSaleWithAllowedTargetAndPayload() throws Exception {
    JsonNode param =
        assertSent(
            "weidian.item.onSale",
            "1.0",
            () -> api(ALLOWLIST).itemOnSale(SHOP_ID, new ItemOnSaleRequest(ALLOWED, "onsale")));

    assertThat(param.path("itemid").asText()).isEqualTo(ALLOWED);
    assertThat(param.path("opt").asText()).isEqualTo("onsale");
  }

  @Test
  void shouldSendDeleteItemWithAllowedTargetAndPayload() throws Exception {
    JsonNode param =
        assertSent(
            "vdian.item.delete",
            "1.0",
            () -> api(ALLOWLIST).deleteItem(SHOP_ID, new DeleteItemRequest(ALLOWED)));

    assertThat(param.path("itemid").asText()).isEqualTo(ALLOWED);
  }

  @Test
  void shouldSendAddItemWithPayload_whenAllowlistIsEmpty() throws Exception {
    JsonNode param =
        assertSent("vdian.item.add", "1.5", () -> api("").addItem(SHOP_ID, addRequest("created")));

    assertThat(param.path("itemName").asText()).isEqualTo("created");
    assertThat(param.path("price").decimalValue()).isEqualByComparingTo("12.00");
    assertThat(param.path("stock").asInt()).isEqualTo(7);
  }

  @Test
  void shouldSendSaveItemDetailWithPayload_whenAllowlistIsEmpty() throws Exception {
    JsonNode param =
        assertSent(
            "vdian.item.saveItemDetail",
            "1.0",
            () -> api("").saveItemDetail(SHOP_ID, detailRequest()));

    assertThat(param.path("item_detail").get(0).path("type").asInt()).isEqualTo(1);
    assertThat(param.path("item_detail").get(0).path("url").asText())
        .isEqualTo("https://img.example/detail.jpg");
    assertThat(param.path("item_detail").get(0).path("text").asText()).isEqualTo("detail text");
  }

  @Test
  void shouldKeepWritingEverywhere_whenAllowlistIsEmpty() throws Exception {
    JsonNode param =
        assertSent(
            "vdian.item.update",
            "1.5",
            () -> api("").updateItem(SHOP_ID, updateRequest(8001L, "unrestricted", null)));

    assertThat(param.path("itemId").asLong()).isEqualTo(8001L);
    assertThat(param.path("itemName").asText()).isEqualTo("unrestricted");
  }

  private void assertRefused(String expectedMessage, Runnable call) throws InterruptedException {
    assertThatThrownBy(call::run)
        .isInstanceOfSatisfying(
            BusinessException.class,
            error -> {
              assertThat(error.getErrorCode()).isEqualTo(ErrorCode.WEIDIAN_WRITE_NOT_ALLOWED);
              assertThat(error.getMessage()).contains(expectedMessage);
              assertThat(error.getMessage()).contains("2 configured item ids");
              assertThat(error.getMessage()).doesNotContain("secret-payload");
            });
    assertThat(server.getRequestCount()).as("HTTP requests").isZero();
    assertThat(server.takeRequest(200, TimeUnit.MILLISECONDS)).isNull();
  }

  private JsonNode assertSent(String expectedMethod, String expectedVersion, Runnable call)
      throws InterruptedException {
    call.run();

    assertThat(server.getRequestCount()).as("HTTP requests").isEqualTo(1);
    RecordedRequest request = server.takeRequest(1, TimeUnit.SECONDS);
    assertThat(request).as("recorded HTTP request").isNotNull();
    assertThat(request.getMethod()).isEqualTo("POST");
    Map<String, String> fields = form(request);
    JsonNode pub = json.readTree(fields.get("public"));
    assertThat(pub.path("method").asText()).isEqualTo(expectedMethod);
    assertThat(pub.path("version").asText()).isEqualTo(expectedVersion);
    assertThat(pub.path("format").asText()).isEqualTo("json");
    JsonNode param = json.readTree(fields.get("param"));
    assertThat(param).as("request param").isNotNull();
    return param;
  }

  private WeidianBusinessApiClient api(String writeAllowlist) {
    WeidianTokenCenter tokens = mock(WeidianTokenCenter.class);
    when(tokens.accessToken(anyLong())).thenReturn(new WeidianToken("app-key", "token-value"));
    WeidianHttpGateway gateway =
        new WeidianHttpGateway(
            new RestTemplate(),
            json,
            server.url("/api").toString(),
            server.url("/oauth").toString());
    WeidianClient client =
        new WeidianClient(
            tokens, mock(WeidianRateLimiter.class), gateway, mock(WeidianRetryDelay.class));
    return new WeidianBusinessApiClient(client, new WeidianBusinessApiParser(), writeAllowlist);
  }

  private static Map<String, String> form(RecordedRequest request) {
    Map<String, String> fields = new LinkedHashMap<>();
    for (String pair : request.getBody().readUtf8().split("&")) {
      if (pair.isEmpty()) {
        continue;
      }
      String[] parts = pair.split("=", 2);
      fields.put(decode(parts[0]), parts.length == 1 ? "" : decode(parts[1]));
    }
    return fields;
  }

  private static String decode(String value) {
    return URLDecoder.decode(value, StandardCharsets.UTF_8);
  }

  private static AddItemRequest addRequest(String itemName) {
    return new AddItemRequest(
        null,
        null,
        null,
        7,
        null,
        new BigDecimal("12.00"),
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        itemName,
        1,
        null,
        null,
        null,
        null);
  }

  private static SaveItemDetailRequest detailRequest() {
    return new SaveItemDetailRequest(
        List.of(
            new SaveItemDetailBlock(
                1, "https://img.example/detail.jpg", null, "detail text", null, 1)));
  }

  private static UpdateItemRequest updateRequest(Long itemId, String itemName, String price) {
    return new UpdateItemRequest(
        itemId, itemName, price, null, null, null, null, null, null, null, null, null, null, null,
        null, null, null, null, null, null, null, null, null, null);
  }
}
