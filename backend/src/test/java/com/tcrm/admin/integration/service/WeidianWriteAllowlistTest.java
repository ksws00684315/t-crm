package com.tcrm.admin.integration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.tcrm.admin.FakeWeidian;
import com.tcrm.admin.integration.api.WeidianBusinessApi.AddItemSkuRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.DeleteItemRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.DeleteItemSkuRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemOnSaleRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemStockUpdate;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemStockUpdateRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.SaveItemDetailRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.UpdateItemRequest;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * The preview/verification write guard: with {@code crm.weidian.write-allowlist} set, only the
 * listed vdian item ids may be written and a refusal must happen before the request is sent.
 */
class WeidianWriteAllowlistTest {
  private static final long SHOP_ID = 1L;
  private static final String ALLOWED = "7001";
  private static final String ALLOWLIST = " 7001 , 7002 ";

  private final JsonMapper json = JsonMapper.builder().build();
  private FakeWeidian fake;

  @BeforeEach
  void start() {
    fake = FakeWeidian.start();
    fake.allowWrite(
        "vdian.item.update",
        "vdian.item.stock.update",
        "vdian.item.sku.add",
        "vdian.item.sku.delete");
  }

  @AfterEach
  void stop() {
    fake.stop();
  }

  @Test
  void shouldRefuseAddItem_whenAllowlistIsConfigured() {
    assertRefused("vdian.item.add", "vdian.item.add", () -> api(ALLOWLIST).addItem(SHOP_ID, null));
  }

  @Test
  void shouldRefuseSaveItemDetail_whenAllowlistIsConfigured() {
    assertRefused(
        "vdian.item.saveItemDetail",
        "vdian.item.saveItemDetail",
        () -> api(ALLOWLIST).saveItemDetail(SHOP_ID, new SaveItemDetailRequest(List.of())));
  }

  @Test
  void shouldRefuseItemOnSale_whenTargetIsOutsideAllowlist() {
    assertRefused(
        "weidian.item.onSale",
        "8001",
        () -> api(ALLOWLIST).itemOnSale(SHOP_ID, new ItemOnSaleRequest("8001", "onsale")));
  }

  @Test
  void shouldRefuseDeleteItem_whenTargetIsOutsideAllowlist() {
    assertRefused(
        "vdian.item.delete",
        "8001",
        () -> api(ALLOWLIST).deleteItem(SHOP_ID, new DeleteItemRequest("8001")));
  }

  @Test
  void shouldRefuseUpdateItem_whenTargetIsOutsideAllowlist() {
    assertRefused(
        "vdian.item.update",
        "8001",
        () -> api(ALLOWLIST).updateItem(SHOP_ID, updateRequest(8001L, "secret-payload")));
  }

  @Test
  void shouldRefuseStockUpdate_whenTargetIsOutsideAllowlist() {
    assertRefused(
        "vdian.item.stock.update",
        "8001",
        () ->
            api(ALLOWLIST)
                .updateItemStock(
                    SHOP_ID,
                    new ItemStockUpdateRequest(
                        "set", List.of(new ItemStockUpdate("8001", null, 5)))));
  }

  @Test
  void shouldRefuseAddItemSku_whenTargetIsOutsideAllowlist() {
    assertRefused(
        "vdian.item.sku.add",
        "8001",
        () -> api(ALLOWLIST).addItemSku(SHOP_ID, new AddItemSkuRequest("8001", List.of(), null)));
  }

  @Test
  void shouldRefuseDeleteItemSku_whenTargetIsOutsideAllowlist() {
    assertRefused(
        "vdian.item.sku.delete",
        "8001",
        () ->
            api(ALLOWLIST)
                .deleteItemSku(SHOP_ID, new DeleteItemSkuRequest("8001", List.of("9001"))));
  }

  @Test
  void shouldRefuseWholeStockUpdate_whenAnyItemIsOutsideAllowlist() {
    assertRefused(
        "vdian.item.stock.update",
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
  void shouldSendUpdateItem_whenTargetIsAllowlisted() {
    api(ALLOWLIST).updateItem(SHOP_ID, updateRequest(7001L, "allowed"));

    assertThat(fake.count("vdian.item.update")).isEqualTo(1);
  }

  @Test
  void shouldSendStockUpdate_whenTargetIsAllowlisted() {
    api(ALLOWLIST)
        .updateItemStock(
            SHOP_ID,
            new ItemStockUpdateRequest("set", List.of(new ItemStockUpdate(ALLOWED, null, 5))));

    assertThat(fake.count("vdian.item.stock.update")).isEqualTo(1);
  }

  @Test
  void shouldSendAddItemSku_whenTargetIsAllowlisted() {
    api(ALLOWLIST).addItemSku(SHOP_ID, new AddItemSkuRequest(ALLOWED, List.of(), null));

    assertThat(fake.count("vdian.item.sku.add")).isEqualTo(1);
  }

  @Test
  void shouldSendDeleteItemSku_whenTargetIsAllowlisted() {
    api(ALLOWLIST).deleteItemSku(SHOP_ID, new DeleteItemSkuRequest(ALLOWED, List.of("9001")));

    assertThat(fake.count("vdian.item.sku.delete")).isEqualTo(1);
  }

  @Test
  void shouldKeepWritingEverywhere_whenAllowlistIsEmpty() {
    api("").updateItem(SHOP_ID, updateRequest(8001L, "unrestricted"));

    assertThat(fake.count("vdian.item.update")).isEqualTo(1);
  }

  private void assertRefused(String method, String expectedMessage, Runnable call) {
    assertThatThrownBy(call::run)
        .isInstanceOfSatisfying(
            BusinessException.class,
            error -> {
              assertThat(error.getErrorCode()).isEqualTo(ErrorCode.WEIDIAN_WRITE_NOT_ALLOWED);
              assertThat(error.getMessage()).contains(expectedMessage);
              assertThat(error.getMessage()).contains("2 configured item ids");
              assertThat(error.getMessage()).doesNotContain("secret-payload");
            });
    assertThat(fake.count(method)).as(method + " HTTP requests").isZero();
  }

  private WeidianBusinessApiClient api(String writeAllowlist) {
    WeidianTokenCenter tokens = mock(WeidianTokenCenter.class);
    when(tokens.accessToken(anyLong())).thenReturn(new WeidianToken("app-key", "token-value"));
    WeidianHttpGateway gateway =
        new WeidianHttpGateway(new RestTemplate(), json, fake.baseUrl() + "/api", fake.baseUrl());
    WeidianClient client =
        new WeidianClient(
            tokens, mock(WeidianRateLimiter.class), gateway, mock(WeidianRetryDelay.class));
    return new WeidianBusinessApiClient(client, new WeidianBusinessApiParser(), writeAllowlist);
  }

  private static UpdateItemRequest updateRequest(Long itemId, String itemName) {
    return new UpdateItemRequest(
        itemId, itemName, null, null, null, null, null, null, null, null, null, null, null, null,
        null, null, null, null, null, null, null, null, null);
  }
}
