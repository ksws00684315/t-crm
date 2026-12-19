package com.tcrm.admin.integration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.tcrm.admin.integration.api.WeidianBusinessApi;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class WeidianBusinessApiClientTest {
  private final WeidianClient client = mock(WeidianClient.class);
  private final WeidianBusinessApiClient api =
      new WeidianBusinessApiClient(client, new WeidianBusinessApiParser(), "");

  @Test
  void shouldUseDocumentedMethodAndVersionForEveryBusinessApi() {
    var result =
        JsonMapper.builder()
            .build()
            .readTree("{\"result\":{\"result\":{}},\"orders\":[],\"items\":[],\"list\":[]}");
    when(client.call(anyLong(), anyString(), anyString(), nullable(Object.class)))
        .thenReturn(result);

    api.orderList(
        1,
        new WeidianBusinessApi.OrderListRequest(
            null, true, null, null, 1, null, null, null, null, null, null));
    api.orderDetail(1, new WeidianBusinessApi.OrderDetailRequest(3L));
    api.refundList(
        1,
        new WeidianBusinessApi.RefundListRequest(
            null, null, null, null, null, 1, 1, List.of(), List.of(), null));
    api.refundDetail(1, new WeidianBusinessApi.RefundDetailRequest(3L));
    api.itemList(1, new WeidianBusinessApi.ItemListRequest(null, "1", null, null, null, "1"));
    api.item(1, new WeidianBusinessApi.ItemRequest("3", null, null));
    api.itemDetail(1, new WeidianBusinessApi.ItemDetailRequest(3L));
    api.categoryList(1, new WeidianBusinessApi.CategoryListRequest(1));
    api.addItem(1, null);
    api.saveItemDetail(1, null);
    api.itemOnSale(
        1,
        new WeidianBusinessApi.ItemOnSaleRequest(
            "3", WeidianBusinessApi.ItemOnSaleRequest.ON_SALE));
    api.deleteItem(1, new WeidianBusinessApi.DeleteItemRequest("3"));
    api.updateItem(
        1,
        new WeidianBusinessApi.UpdateItemRequest(
            3L,
            "n",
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
            List.of(),
            List.of(4),
            null,
            null,
            null,
            null,
            null,
            null));
    api.updateItemStock(
        1,
        new WeidianBusinessApi.ItemStockUpdateRequest(
            "set", List.of(new WeidianBusinessApi.ItemStockUpdate("3", null, 1))));
    api.addItemSku(
        1,
        new WeidianBusinessApi.AddItemSkuRequest(
            "3",
            List.of(),
            List.of(new WeidianBusinessApi.AddItemSku("t", "1", "1", List.of(), null, null))));
    api.deleteItemSku(1, new WeidianBusinessApi.DeleteItemSkuRequest("3", List.of("4")));

    verify(client)
        .call(
            1,
            "vdian.order.list.get",
            "1.6",
            new WeidianBusinessApi.OrderListRequest(
                null, true, null, null, 1, null, null, null, null, null, null));
    verify(client).call(1, "vdian.order.get", "2.0", new WeidianBusinessApi.OrderDetailRequest(3L));
    verify(client).call(eq(1L), eq("open.SellerQueryRefundList"), eq("2.0"), any());
    verify(client).call(eq(1L), eq("open.sellerQueryRefundDetail"), eq("2.0"), any());
    verify(client).call(eq(1L), eq("vdian.item.list.get"), eq("1.1"), any());
    verify(client).call(eq(1L), eq("vdian.item.get"), eq("1.1"), any());
    verify(client).call(eq(1L), eq("vdian.item.getItemDetail"), eq("1.0"), any());
    verify(client).call(eq(1L), eq("weidian.cate.get.list"), eq("1.0"), any());
    verify(client).call(eq(1L), eq("vdian.item.add"), eq("1.5"), isNull());
    verify(client).call(eq(1L), eq("vdian.item.saveItemDetail"), eq("1.0"), isNull());
    verify(client).call(eq(1L), eq("weidian.item.onSale"), eq("1.0"), any());
    verify(client).call(eq(1L), eq("vdian.item.delete"), eq("1.0"), any());
    verify(client).call(eq(1L), eq("vdian.item.update"), eq("1.5"), any());
    verify(client).call(eq(1L), eq("vdian.item.stock.update"), eq("1.0"), any());
    verify(client).call(eq(1L), eq("vdian.item.sku.add"), eq("1.1"), any());
    verify(client).call(eq(1L), eq("vdian.item.sku.delete"), eq("1.1"), any());
  }

  @Test
  void shouldAcceptEmptyStringResultAndSendOnSaleOffSaleOptValues() {
    when(client.call(anyLong(), anyString(), anyString(), nullable(Object.class)))
        .thenReturn(JsonMapper.builder().build().readTree("\"\""));

    var onSale = api.itemOnSale(1, new WeidianBusinessApi.ItemOnSaleRequest("3", "1"));
    var offSale = api.itemOnSale(1, new WeidianBusinessApi.ItemOnSaleRequest("3", "2"));

    assertThat(onSale.result().isTextual()).isTrue();
    assertThat(onSale.result().asString()).isEmpty();
    assertThat(offSale.result().asString()).isEmpty();
    verify(client)
        .call(1, "weidian.item.onSale", "1.0", new WeidianBusinessApi.ItemOnSaleRequest("3", "1"));
    verify(client)
        .call(1, "weidian.item.onSale", "1.0", new WeidianBusinessApi.ItemOnSaleRequest("3", "2"));
  }

  @Test
  void shouldRejectUndocumentedOnSaleOptValueAndBlankItemId() {
    assertThatThrownBy(() -> new WeidianBusinessApi.ItemOnSaleRequest("3", "onsale"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("opt");
    assertThatThrownBy(() -> new WeidianBusinessApi.ItemOnSaleRequest("3", "offsale"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new WeidianBusinessApi.ItemOnSaleRequest(" ", "1"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("itemid");
  }

  @Test
  void shouldMarkFrequencyLimitRetryable_forOnSaleWrite() {
    doThrow(new WeidianApiException(10004, "Weidian API error 10004", false))
        .when(client)
        .call(anyLong(), anyString(), anyString(), nullable(Object.class));

    assertThatThrownBy(() -> api.itemOnSale(1, new WeidianBusinessApi.ItemOnSaleRequest("3", "1")))
        .isInstanceOfSatisfying(
            WeidianApiException.class,
            error -> {
              assertThat(error.statusCode()).isEqualTo(10004);
              assertThat(error.retryable()).isTrue();
            });
  }

  @Test
  void shouldReadItemForSyncWithSameMethodAndVersion() {
    when(client.call(anyLong(), anyString(), anyString(), nullable(Object.class)))
        .thenReturn(
            JsonMapper.builder().build().readTree("{\"itemid\":\"3\",\"item_name\":\"n\"}"));

    api.itemForSync(1, new WeidianBusinessApi.ItemRequest("3", null, null));

    verify(client)
        .call(1, "vdian.item.get", "1.1", new WeidianBusinessApi.ItemRequest("3", null, null));
  }

  @Test
  void shouldMarkFrequencyLimitRetryable_forSyncReadOnly() {
    doThrow(new WeidianApiException(10004, "Weidian API error 10004", false))
        .when(client)
        .call(anyLong(), anyString(), anyString(), nullable(Object.class));

    assertThatThrownBy(
            () -> api.itemForSync(1, new WeidianBusinessApi.ItemRequest("3", null, null)))
        .isInstanceOfSatisfying(
            WeidianApiException.class,
            error -> {
              assertThat(error.statusCode()).isEqualTo(10004);
              assertThat(error.retryable()).isTrue();
            });

    assertThatThrownBy(() -> api.item(1, new WeidianBusinessApi.ItemRequest("3", null, null)))
        .isInstanceOfSatisfying(
            BusinessException.class,
            error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.WEIDIAN_API_FAILED));
  }

  @Test
  void shouldTolerateMissingResultOnlyForStockUpdateAndOnSale() {
    doThrow(
            new WeidianApiException(
                WeidianApiException.MISSING_RESULT,
                "Weidian API response is missing result",
                false))
        .when(client)
        .call(anyLong(), anyString(), anyString(), nullable(Object.class));

    var stock =
        api.updateItemStock(
            1,
            new WeidianBusinessApi.ItemStockUpdateRequest(
                "set", List.of(new WeidianBusinessApi.ItemStockUpdate("3", null, 1))));
    assertThat(stock.result()).isNull();
    var onSale = api.itemOnSale(1, new WeidianBusinessApi.ItemOnSaleRequest("3", "1"));
    assertThat(onSale.result()).isNull();

    assertThatThrownBy(() -> api.updateItem(1, updateRequest()))
        .isInstanceOfSatisfying(
            WeidianApiException.class,
            error -> assertThat(error.statusCode()).isEqualTo(WeidianApiException.MISSING_RESULT));
    assertThatThrownBy(
            () ->
                api.addItemSku(
                    1,
                    new WeidianBusinessApi.AddItemSkuRequest(
                        "3",
                        List.of(),
                        List.of(
                            new WeidianBusinessApi.AddItemSku(
                                "t", "1", "1", List.of(), null, null)))))
        .isInstanceOfSatisfying(
            WeidianApiException.class,
            error -> assertThat(error.statusCode()).isEqualTo(WeidianApiException.MISSING_RESULT));
    assertThatThrownBy(
            () ->
                api.deleteItemSku(
                    1, new WeidianBusinessApi.DeleteItemSkuRequest("3", List.of("4"))))
        .isInstanceOfSatisfying(
            WeidianApiException.class,
            error -> assertThat(error.statusCode()).isEqualTo(WeidianApiException.MISSING_RESULT));
  }

  private static WeidianBusinessApi.UpdateItemRequest updateRequest() {
    return new WeidianBusinessApi.UpdateItemRequest(
        3L,
        "n",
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
        List.of(),
        List.of(4),
        null,
        null,
        null,
        null,
        null,
        null);
  }

  @Test
  void shouldConvertShopWideFailuresIntoBusinessErrors() {
    for (int code : new int[] {-1, 10001}) {
      doThrow(new WeidianApiException(code, "Weidian API request failed", false))
          .when(client)
          .call(anyLong(), anyString(), anyString(), nullable(Object.class));
      assertThatThrownBy(() -> api.orderDetail(1, new WeidianBusinessApi.OrderDetailRequest(3L)))
          .isInstanceOfSatisfying(
              BusinessException.class,
              error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.WEIDIAN_API_FAILED));
    }
    for (int code : new int[] {10013, 10026}) {
      doThrow(new WeidianApiException(code, "Weidian authorization is expired", false))
          .when(client)
          .call(anyLong(), anyString(), anyString(), nullable(Object.class));
      assertThatThrownBy(() -> api.orderDetail(1, new WeidianBusinessApi.OrderDetailRequest(3L)))
          .isInstanceOfSatisfying(
              BusinessException.class,
              error ->
                  assertThat(error.getErrorCode())
                      .isEqualTo(ErrorCode.WEIDIAN_SHOP_NOT_AUTHORIZED));
    }
  }

  @Test
  void shouldKeepOrderSpecificFailuresTypedAsWeidianErrors() {
    doThrow(new WeidianApiException(200056, "Weidian API error 200056", false))
        .when(client)
        .call(anyLong(), anyString(), anyString(), nullable(Object.class));
    assertThatThrownBy(() -> api.orderDetail(1, new WeidianBusinessApi.OrderDetailRequest(3L)))
        .isInstanceOf(WeidianApiException.class);
  }
}
