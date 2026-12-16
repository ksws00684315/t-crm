package com.tcrm.admin.integration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.tcrm.admin.FakeWeidian;
import com.tcrm.admin.integration.api.WeidianBusinessApi.AddItemSku;
import com.tcrm.admin.integration.api.WeidianBusinessApi.AddItemSkuRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.DeleteItemSkuRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemImage;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemListRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemStockUpdate;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemStockUpdateRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ShopProperty;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ShopPropertyValue;
import com.tcrm.admin.integration.api.WeidianBusinessApi.SkuAttribute;
import com.tcrm.admin.integration.api.WeidianBusinessApi.SkuAttributeValue;
import com.tcrm.admin.integration.api.WeidianBusinessApi.UpdateItemRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.UpdateItemResponse;
import com.tcrm.admin.integration.api.WeidianBusinessApi.UpdateItemSku;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Exercises the four sync write calls through the real HTTP stack against {@link FakeWeidian}. */
class WeidianItemSyncHttpTest {
  private final JsonMapper json = JsonMapper.builder().build();
  private FakeWeidian fake;
  private WeidianBusinessApiClient api;

  @BeforeEach
  void start() {
    fake = FakeWeidian.start();
    WeidianTokenCenter tokens = mock(WeidianTokenCenter.class);
    when(tokens.accessToken(anyLong())).thenReturn(new WeidianToken("app-key", "token-value"));
    WeidianHttpGateway gateway =
        new WeidianHttpGateway(new RestTemplate(), json, fake.baseUrl() + "/api", fake.baseUrl());
    WeidianClient client =
        new WeidianClient(
            tokens, mock(WeidianRateLimiter.class), gateway, mock(WeidianRetryDelay.class));
    api = new WeidianBusinessApiClient(client, new WeidianBusinessApiParser(), "");
  }

  @AfterEach
  void stop() {
    fake.stop();
  }

  @Test
  void shouldPostUpdateItemAsDocumented() {
    fake.stub(
        "vdian.item.update",
        "{\"status\":{\"status_code\":0},\"result\":{\"url\":"
            + "\"https://weidian.com/item/?itemID=7001\",\"status\":1}}");

    UpdateItemResponse response =
        api.updateItem(
            1L,
            new UpdateItemRequest(
                7001L,
                "新名称",
                "88.00",
                null,
                2,
                "11,22",
                null,
                new BigDecimal("10.50"),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                List.of(new ItemImage("", "https://img.example/c.jpg")),
                List.of(4),
                null,
                null,
                null,
                List.of(
                    new UpdateItemSku(
                        9001L, new BigDecimal("77.00"), 9, List.of(101L), null, null, null)),
                List.of(new ShopProperty(7L, List.of(new ShopPropertyValue(70L, 1)))),
                null));

    FakeWeidian.Call call = fake.calls().getFirst();
    assertThat(call.method()).isEqualTo("vdian.item.update");
    assertThat(call.version()).isEqualTo("1.5");
    JsonNode param = call.param();
    assertThat(param.path("itemId").asLong()).isEqualTo(7001L);
    assertThat(param.path("itemName").asText()).isEqualTo("新名称");
    assertThat(param.path("status").asInt()).isEqualTo(2);
    assertThat(param.path("itemDeliveryList").get(0).asInt()).isEqualTo(4);
    assertThat(param.path("imgs").get(0).path("url").asText())
        .isEqualTo("https://img.example/c.jpg");
    assertThat(param.path("imgs").get(0).path("title").asText()).isEmpty();
    JsonNode sku = param.path("skus").get(0);
    assertThat(sku.path("skuId").asLong()).isEqualTo(9001L);
    assertThat(sku.path("price").decimalValue()).isEqualByComparingTo("77.00");
    assertThat(sku.path("stock").asInt()).isEqualTo(9);
    assertThat(sku.path("attrIds").get(0).asLong()).isEqualTo(101L);
    assertThat(param.has("shopPropertyDOS")).isTrue();
    assertThat(param.has("shopProperties")).isFalse();
    assertThat(param.path("shopPropertyDOS").get(0).path("propertyId").asLong()).isEqualTo(7L);
    assertThat(param.has("crossedPrice")).isFalse();
    assertThat(param.has("weight")).isFalse();
    assertThat(response.url()).isEqualTo("https://weidian.com/item/?itemID=7001");
    assertThat(response.status()).isEqualTo(1);
  }

  @Test
  void shouldPostStockUpdate_andAcceptSuccessWithoutResult() {
    fake.stub("vdian.item.stock.update", "{\"status\":{\"status_code\":0}}");

    api.updateItemStock(
        1L, new ItemStockUpdateRequest("set", List.of(new ItemStockUpdate("7003", null, 12))));

    FakeWeidian.Call call = fake.calls().getFirst();
    assertThat(call.method()).isEqualTo("vdian.item.stock.update");
    assertThat(call.version()).isEqualTo("1.0");
    assertThat(call.param().path("type").asText()).isEqualTo("set");
    JsonNode item = call.param().path("items").get(0);
    assertThat(item.path("item_id").asText()).isEqualTo("7003");
    assertThat(item.path("stock").asInt()).isEqualTo(12);
    assertThat(item.has("item_sku_id")).isFalse();
    assertThat(call.param().path("items")).hasSize(1);
  }

  @Test
  void shouldPostSkuAddWithTargetAttributeIds() {
    fake.stub(
        "vdian.item.sku.add",
        "{\"status\":{\"status_code\":0},\"result\":{\"attr_list\":[],\"skus\":[]}}");

    api.addItemSku(
        1L,
        new AddItemSkuRequest(
            "7002",
            List.of(
                new SkuAttribute(
                    "颜色",
                    List.of(
                        new SkuAttributeValue("红色", 101L, null),
                        new SkuAttributeValue("蓝色", 102L, null))),
                new SkuAttribute("尺寸", List.of(new SkuAttributeValue("M", 202L, null)))),
            List.of(new AddItemSku("蓝色 ; M", "25.00", "4", List.of(102L, 202L), null, null))));

    FakeWeidian.Call call = fake.calls().getFirst();
    assertThat(call.method()).isEqualTo("vdian.item.sku.add");
    assertThat(call.version()).isEqualTo("1.1");
    assertThat(call.param().path("itemid").asText()).isEqualTo("7002");
    assertThat(call.param().path("attr_list").get(0).path("attr_title").asText()).isEqualTo("颜色");
    assertThat(
            call.param()
                .path("attr_list")
                .get(1)
                .path("attr_values")
                .get(0)
                .path("attr_id")
                .asLong())
        .isEqualTo(202L);
    JsonNode sku = call.param().path("skus").get(0);
    assertThat(sku.path("title").asText()).isEqualTo("蓝色 ; M");
    assertThat(sku.path("price").asText()).isEqualTo("25.00");
    assertThat(sku.path("stock").asText()).isEqualTo("4");
    assertThat(sku.path("attr_ids").get(0).asLong()).isEqualTo(102L);
    assertThat(sku.path("attr_ids").get(1).asLong()).isEqualTo(202L);
  }

  @Test
  void shouldPostSkuDeleteBySkuId() {
    fake.stub(
        "vdian.item.sku.delete",
        "{\"status\":{\"status_code\":0},\"result\":{\"attr_list\":[],\"sku\":[]}}");

    api.deleteItemSku(1L, new DeleteItemSkuRequest("7002", List.of("9002")));

    FakeWeidian.Call call = fake.calls().getFirst();
    assertThat(call.method()).isEqualTo("vdian.item.sku.delete");
    assertThat(call.version()).isEqualTo("1.1");
    assertThat(call.param().path("itemid").asText()).isEqualTo("7002");
    assertThat(call.param().path("skus").get(0).asText()).isEqualTo("9002");
  }

  @Test
  void shouldMarkFrequencyLimitAsRetryable() {
    fake.stub(
        "vdian.item.update",
        "{\"status\":{\"status_code\":10004,\"status_reason\":\"IP请求频次超过上限\"}}");

    assertThatThrownBy(
            () ->
                api.updateItem(
                    1L,
                    new UpdateItemRequest(
                        7001L,
                        "新名称",
                        null,
                        null,
                        1,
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
                        List.of(new ItemImage("", "https://img.example/c.jpg")),
                        List.of(4),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null)))
        .isInstanceOfSatisfying(
            WeidianApiException.class,
            error -> {
              assertThat(error.statusCode()).isEqualTo(10004);
              assertThat(error.retryable()).isTrue();
            });
    assertThat(fake.count("vdian.item.update")).isEqualTo(4);
  }

  @Test
  void shouldServeItemWithSkus_andItemListFromRegisteredSamples() {
    fake.simpleItem("7003", "shop-1", "t166_无型号", "9.90", 5, true);
    fake.skuItem("7002", "shop-1");
    fake.stubItemList("shop-1");

    var item = api.item(1L, new ItemRequest("7002", null, null));
    assertThat(item.itemName()).isEqualTo("t166_带型号商品");
    assertThat(item.raw().path("attrList")).hasSize(2);
    assertThat(item.raw().path("skus")).hasSize(2);
    assertThat(item.raw().path("skus").get(1).path("attr_ids").asText()).isEqualTo("102-202");

    var syncItem = api.itemForSync(1L, new ItemRequest("7002", null, null));
    assertThat(syncItem.itemName()).isEqualTo("t166_带型号商品");

    var list = api.itemList(1L, new ItemListRequest(null, "1", null, null, null, "10"));
    assertThat(list.totalNum()).isEqualTo(2);
    assertThat(list.items())
        .extracting(com.tcrm.admin.integration.api.WeidianBusinessApi.ItemSummary::itemId)
        .containsExactlyInAnyOrder("7002", "7003");
  }
}
