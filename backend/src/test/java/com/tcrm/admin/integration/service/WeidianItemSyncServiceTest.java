package com.tcrm.admin.integration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.tcrm.admin.integration.api.WeidianBusinessApi;
import com.tcrm.admin.integration.api.WeidianBusinessApi.AddItemSkuRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.DeleteItemSkuRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemOnSaleRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemStockUpdateRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.UpdateItemRequest;
import com.tcrm.admin.product.api.ShopAccessApi;
import com.tcrm.admin.product.api.ShopAccessDTO;
import com.tcrm.admin.product.api.WeidianItemSyncApi;
import com.tcrm.admin.product.api.WeidianItemSyncApi.DetailContent;
import com.tcrm.admin.product.api.WeidianItemSyncApi.ItemAttribute;
import com.tcrm.admin.product.api.WeidianItemSyncApi.ItemValues;
import com.tcrm.admin.product.api.WeidianItemSyncApi.RemoteItem;
import com.tcrm.admin.product.api.WeidianItemSyncApi.RemoteSku;
import com.tcrm.admin.product.api.WeidianItemSyncApi.SkuAddition;
import com.tcrm.admin.product.api.WeidianItemSyncApi.SkuValue;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class WeidianItemSyncServiceTest {
  private final WeidianBusinessApi weidian = mock(WeidianBusinessApi.class);
  private final ShopAccessApi shops = mock(ShopAccessApi.class);
  private final JsonMapper json = JsonMapper.builder().build();
  private final WeidianBusinessApiParser parser = new WeidianBusinessApiParser();
  private final Logger syncLogger = (Logger) LoggerFactory.getLogger(WeidianItemSyncService.class);
  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
  private final WeidianItemSyncService service = new WeidianItemSyncService(weidian, shops);

  @BeforeEach
  void setUp() {
    when(shops.findShop(1L)).thenReturn(new ShopAccessDTO(1L, "A", "shop-1", 1, "S1"));
    logs.start();
    syncLogger.addAppender(logs);
  }

  @AfterEach
  void tearDown() {
    syncLogger.detachAppender(logs);
  }

  @Test
  void readsZeroStringAsOffSale() {
    when(weidian.itemForSync(eq(1L), any()))
        .thenReturn(
            parser.item(
                json.readTree(
                    """
        {"itemid":"7001","item_name":"Target","seller_id":"shop-1","price":"99.00",
         "status":"0","categoryPath":["Clothing","Hats"],"imgs":["https://img.example/a.jpg"],"skus":[]}
        """)));
    var read = service.probe(1L, "7001").orElseThrow();
    assertThat(read.onSale()).isFalse();
    assertThat(read.categoryPath()).isEqualTo("Clothing > Hats");
  }

  @Test
  void attachesTheTemporaryDetailIdToTheTargetUpdate() {
    when(weidian.itemForSync(eq(1L), any()))
        .thenReturn(
            parser.item(
                json.readTree(
                    """
        {"itemid":"7001","item_name":"Target","seller_id":"shop-1","price":"99.00",
         "status":"onsale","imgs":["https://img.example/a.jpg"],
         "itemDeliveryDTOs":[{"deliveryId":4}],"skus":[]}
        """)));
    var target = service.probe(1L, "7001").orElseThrow();
    var block = new DetailContent(1, null, null, "new content", null, 1);
    when(weidian.saveItemDetail(eq(1L), any()))
        .thenReturn(new WeidianBusinessApi.SaveItemDetailResponse("temp-id", null));

    service.updateWithDetail(
        target,
        new ItemValues(target.name(), target.images(), target.price(), target.onSale(), List.of()),
        List.of(block));

    verify(weidian)
        .saveItemDetail(
            1L,
            new WeidianBusinessApi.SaveItemDetailRequest(
                List.of(
                    new WeidianBusinessApi.SaveItemDetailBlock(
                        1, null, null, "new content", null, 1))));
    var update = ArgumentCaptor.forClass(UpdateItemRequest.class);
    verify(weidian).updateItem(eq(1L), update.capture());
    assertThat(update.getValue().itemId()).isEqualTo(7001L);
    assertThat(update.getValue().temporaryDetailId()).isEqualTo("temp-id");
  }

  @Test
  void shouldBuildUpdateFromReadData_andReplaceOnlySyncFields() throws Exception {
    String raw =
        """
        {"itemid":"7001","item_name":"旧名称","seller_id":"shop-1","price":"99.00","stock":5,
         "status":"onsale","weight":"0.5","cate_ids":"11,22","crossedPrice":"199.00",
         "costPrice":"10.50","minPrice":1,"maxPrice":200,"merchant_code":"MC-1","plu_code":"PLU-1",
         "itemComment":"分享","free_delivery":1,"remote_free_delivery":0,
         "itemTemplateInfo":{"template_id":123},
         "imgs":["http://img.example/a.jpg","https://img.example/b.jpg"],
         "itemDeliveryDTOs":[{"deliveryId":4},{"deliveryId":8}],
         "deliveryTime":{"deliveryTimeType":0,"payBefore":18,"afterPayDeliveryAt":86400000},
         "tempAttr":true,
         "attrList":[{"attrTitle":"颜色","attrValues":[{"attrId":101,"attrValue":"红色"}]}],
         "skus":[{"id":"9001","sku_merchant_code":"000-OLD","attr_ids":"101","price":"99.00","stock":2,"costPrice":"10.00"}],
         "shopPropertyDOS":[{"propertyId":7,"propertyValues":[{"propertyValueId":70,"selected":1}]}]}
        """;
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(raw)));

    RemoteItem current = service.probe(1L, "7001").orElseThrow();
    assertThat(current.skus().getFirst().merchantCode()).isEqualTo("000-OLD");
    service.update(
        current,
        new ItemValues(
            "新名称",
            List.of("https://img.example/c.jpg"),
            new BigDecimal("88.00"),
            false,
            List.of(new SkuValue(9001L, new BigDecimal("77.00"), 9, "001-A"))));

    ArgumentCaptor<UpdateItemRequest> captor = ArgumentCaptor.forClass(UpdateItemRequest.class);
    verify(weidian).updateItem(eq(1L), captor.capture());
    UpdateItemRequest request = captor.getValue();
    assertThat(request.itemId()).isEqualTo(7001L);
    assertThat(request.itemName()).isEqualTo("新名称");
    assertThat(request.price()).isEqualTo("88.00");
    assertThat(request.weight()).isEqualTo("0.5");
    assertThat(request.status()).isEqualTo(2);
    assertThat(request.categoryIds()).isEqualTo("11,22");
    assertThat(request.crossedPrice()).isEqualTo("199.00");
    assertThat(request.costPrice()).isEqualByComparingTo("10.50");
    assertThat(request.minPrice()).isEqualByComparingTo("1");
    assertThat(request.maxPrice()).isEqualByComparingTo("200");
    assertThat(request.merchantCode()).isEqualTo("MC-1");
    assertThat(request.pluCode()).isEqualTo("PLU-1");
    assertThat(request.itemComment()).isEqualTo("分享");
    assertThat(request.freeDelivery()).isTrue();
    assertThat(request.remoteFreeDelivery()).isFalse();
    assertThat(request.expressFeeTemplateId()).isEqualTo(123L);
    assertThat(request.deliveryTypes()).containsExactly(4, 8);
    assertThat(request.deliveryTime()).isNotNull();
    assertThat(request.deliveryTime().deliveryTimeType()).isZero();
    assertThat(request.deliveryTime().payBefore()).isEqualTo(18);
    assertThat(request.images())
        .singleElement()
        .satisfies(
            image -> {
              assertThat(image.url()).isEqualTo("https://img.example/c.jpg");
              assertThat(image.title()).isEmpty();
            });
    assertThat(request.attributes())
        .singleElement()
        .satisfies(group -> assertThat(group.title()).isEqualTo("颜色"));
    assertThat(request.skus())
        .singleElement()
        .satisfies(
            sku -> {
              assertThat(sku.skuId()).isEqualTo(9001L);
              assertThat(sku.price()).isEqualByComparingTo("77.00");
              assertThat(sku.stock()).isEqualTo(9);
              assertThat(sku.merchantCode()).isEqualTo("001-A");
              assertThat(sku.attributeIds()).containsExactly(101L);
              assertThat(sku.costPrice()).isEqualByComparingTo("10.00");
            });
    assertThat(request.shopProperties())
        .singleElement()
        .satisfies(
            property -> {
              assertThat(property.propertyId()).isEqualTo(7L);
              assertThat(property.propertyValues().getFirst().propertyValueId()).isEqualTo(70L);
            });
    String body = json.writeValueAsString(request);
    assertThat(body).contains("\"shopPropertyDOS\"");
    assertThat(body).doesNotContain("\"shopProperties\"");
    assertThat(body).doesNotContain("null");
  }

  @Test
  void shouldKeepImageTitle_whenReadImageIsHttp() throws Exception {
    String raw =
        """
        {"itemid":"7007","item_name":"图片标题","seller_id":"shop-1","price":"9.00",
         "status":"onsale","imgs":[{"title":"首图","url":"http://img.example/a.jpg"}],
         "itemDeliveryDTOs":[{"deliveryId":4}]}
        """;
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(raw)));
    RemoteItem current = service.probe(1L, "7007").orElseThrow();
    assertThat(current.images()).containsExactly("https://img.example/a.jpg");

    service.update(
        current, new ItemValues("新名称", List.of("http://img.example/a.jpg"), null, true, List.of()));

    ArgumentCaptor<UpdateItemRequest> captor = ArgumentCaptor.forClass(UpdateItemRequest.class);
    verify(weidian).updateItem(eq(1L), captor.capture());
    assertThat(captor.getValue().images())
        .singleElement()
        .satisfies(
            image -> {
              assertThat(image.url()).isEqualTo("https://img.example/a.jpg");
              assertThat(image.title()).isEqualTo("首图");
            });
  }

  @Test
  void shouldOmitShopProperties_withoutReadableIds() throws Exception {
    String raw =
        """
        {"itemid":"7008","item_name":"店铺属性","seller_id":"shop-1","price":"9.00",
         "status":"onsale","imgs":["https://img.example/a.jpg"],
         "itemDeliveryDTOs":[{"deliveryId":4}],
         "shopPropertyDOS":[{"propertyValues":[{"selected":1}]},
           {"propertyId":8,"propertyValues":[{"selected":1}]}]}
        """;
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(raw)));
    RemoteItem current = service.probe(1L, "7008").orElseThrow();

    service.update(
        current,
        new ItemValues("新名称", List.of("https://img.example/a.jpg"), null, true, List.of()));

    ArgumentCaptor<UpdateItemRequest> captor = ArgumentCaptor.forClass(UpdateItemRequest.class);
    verify(weidian).updateItem(eq(1L), captor.capture());
    assertThat(captor.getValue().shopProperties()).isNull();
    assertThat(json.writeValueAsString(captor.getValue())).doesNotContain("shopPropertyDOS");
  }

  @Test
  void shouldEchoWholeSkuList_whenCallerSetsNoSkuValues() throws Exception {
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(skuItemJson())));

    RemoteItem current = service.probe(1L, "7002").orElseThrow();
    service.update(
        current,
        new ItemValues("新名称", List.of("https://img.example/c.jpg"), null, true, List.of()));

    ArgumentCaptor<UpdateItemRequest> captor = ArgumentCaptor.forClass(UpdateItemRequest.class);
    verify(weidian).updateItem(eq(1L), captor.capture());
    assertThat(captor.getValue().skus()).hasSize(2);
    assertThat(captor.getValue().skus().get(1).skuId()).isEqualTo(9002L);
    assertThat(captor.getValue().skus().get(1).price()).isEqualByComparingTo("25.00");
    assertThat(captor.getValue().skus().get(1).stock()).isEqualTo(4);
    assertThat(captor.getValue().skus().get(1).attributeIds()).containsExactly(102L, 202L);
    assertThat(captor.getValue().price()).isNull();
    assertThat(captor.getValue().status()).isEqualTo(1);
  }

  @Test
  void shouldReturnNullSkus_whenWeidianDidNotReturnTheSkuList() throws Exception {
    when(weidian.itemForSync(eq(1L), any()))
        .thenReturn(parser.item(json.readTree(minimalItemJson())));

    RemoteItem current = service.probe(1L, "7003").orElseThrow();

    assertThat(current.skus()).isNull();
  }

  @Test
  void shouldReturnEmptySkus_whenTheItemHasNoSkus() throws Exception {
    String raw =
        """
        {"itemid":"7009","item_name":"无型号","seller_id":"shop-1","price":"9.00","stock":4,
         "status":"onsale","imgs":["https://img.example/a.jpg"],"skus":[],
         "itemDeliveryDTOs":[{"deliveryId":4}]}
        """;
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(raw)));

    RemoteItem current = service.probe(1L, "7009").orElseThrow();

    assertThat(current.skus()).isEmpty();
  }

  @Test
  void shouldOmitUnreadableFields_withoutFailing() throws Exception {
    when(weidian.itemForSync(eq(1L), any()))
        .thenReturn(parser.item(json.readTree(minimalItemJson())));

    RemoteItem current = service.probe(1L, "7003").orElseThrow();
    service.update(
        current,
        new ItemValues("新名称", List.of("https://img.example/c.jpg"), null, true, List.of()));

    ArgumentCaptor<UpdateItemRequest> captor = ArgumentCaptor.forClass(UpdateItemRequest.class);
    verify(weidian).updateItem(eq(1L), captor.capture());
    String body = json.writeValueAsString(captor.getValue());
    assertThat(body).doesNotContain("crossedPrice");
    assertThat(body).doesNotContain("\"weight\"");
    assertThat(body).doesNotContain("merchantCode");
    assertThat(body).doesNotContain("pluCode");
    assertThat(body).doesNotContain("itemComment");
    assertThat(body).doesNotContain("freeDelivery");
    assertThat(body).doesNotContain("expressFeeTemplateId");
    assertThat(body).doesNotContain("deliveryTime");
    assertThat(body).doesNotContain("attrList");
    assertThat(body).doesNotContain("shopPropertyDOS");
    assertThat(body).doesNotContain("\"skus\"");
    assertThat(body).contains("\"itemDeliveryList\":[4]");
  }

  @Test
  void shouldSendExplicitStatus_fromSystemValue() throws Exception {
    when(weidian.itemForSync(eq(1L), any()))
        .thenReturn(parser.item(json.readTree(minimalItemJson())));

    RemoteItem current = service.probe(1L, "7003").orElseThrow();
    service.update(
        current,
        new ItemValues("新名称", List.of("https://img.example/c.jpg"), null, false, List.of()));

    ArgumentCaptor<UpdateItemRequest> captor = ArgumentCaptor.forClass(UpdateItemRequest.class);
    verify(weidian).updateItem(eq(1L), captor.capture());
    assertThat(captor.getValue().status()).isEqualTo(2);
  }

  @Test
  void shouldReadTypedSkuFields_withAttributeNamesAndValues() throws Exception {
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(skuItemJson())));

    RemoteItem current = service.probe(1L, "7002").orElseThrow();

    assertThat(current.itemId()).isEqualTo("7002");
    assertThat(current.shopId()).isEqualTo(1L);
    assertThat(current.sellerConfirmed()).isTrue();
    assertThat(current.onSale()).isTrue();
    assertThat(current.stock()).isEqualTo(7);
    RemoteSku sku = current.skus().getFirst();
    assertThat(sku.skuId()).isEqualTo(9001L);
    assertThat(sku.attributeIds()).containsExactly(101L, 201L);
    assertThat(sku.attributes())
        .extracting(ItemAttribute::name, ItemAttribute::value)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple("颜色", "红色"),
            org.assertj.core.groups.Tuple.tuple("尺寸", "S"));
    assertThat(sku.price()).isEqualByComparingTo("20.00");
    assertThat(sku.stock()).isEqualTo(3);
  }

  @Test
  void shouldSetStockThroughStockUpdate_whenItemHasNoSkus() {
    service.updateStock(1L, "7003", 12);

    ArgumentCaptor<ItemStockUpdateRequest> captor =
        ArgumentCaptor.forClass(ItemStockUpdateRequest.class);
    verify(weidian).updateItemStock(eq(1L), captor.capture());
    assertThat(captor.getValue().type()).isEqualTo("set");
    assertThat(captor.getValue().items())
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.itemId()).isEqualTo("7003");
              assertThat(item.stock()).isEqualTo(12);
              assertThat(item.skuId()).isNull();
            });
    assertThat(json.writeValueAsString(captor.getValue())).doesNotContain("item_sku_id");
  }

  @Test
  void shouldAddSkuWithTargetItemsOwnAttributeIds() throws Exception {
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(skuItemJson())));
    RemoteItem current = service.probe(1L, "7002").orElseThrow();

    service.addSku(
        current,
        new SkuAddition(
            List.of(new ItemAttribute("颜色", "蓝色"), new ItemAttribute("尺寸", "M")),
            new BigDecimal("25.00"),
            4));

    ArgumentCaptor<AddItemSkuRequest> captor = ArgumentCaptor.forClass(AddItemSkuRequest.class);
    verify(weidian).addItemSku(eq(1L), captor.capture());
    AddItemSkuRequest request = captor.getValue();
    assertThat(request.itemId()).isEqualTo("7002");
    assertThat(request.attributes())
        .extracting(com.tcrm.admin.integration.api.WeidianBusinessApi.SkuAttribute::title)
        .containsExactly("颜色", "尺寸");
    assertThat(request.skus())
        .singleElement()
        .satisfies(
            sku -> {
              assertThat(sku.title()).isEqualTo("蓝色 ; M");
              assertThat(sku.price()).isEqualTo("25.00");
              assertThat(sku.stock()).isEqualTo("4");
              assertThat(sku.attributeIds()).containsExactly(102L, 202L);
            });
    String body = json.writeValueAsString(request);
    assertThat(body).doesNotContain("null");
    assertThat(body).doesNotContain("\"img\"");
    assertThat(body).doesNotContain("sku_merchant_code");
    JsonNode jsonBody = json.readTree(body);
    assertThat(jsonBody.get("attr_list")).hasSize(2);
    assertThat(jsonBody.get("attr_list").get(0).get("attr_values")).hasSize(2);
    assertThat(jsonBody.get("attr_list").get(1).get("attr_values")).hasSize(2);
    assertThat(jsonBody.get("skus").get(0).get("attr_ids").isArray()).isTrue();
    assertThat(jsonBody.get("skus").get(0).get("attr_ids").get(0).isNumber()).isTrue();
    assertThat(jsonBody.get("skus").get(0).get("attr_ids").toString()).isEqualTo("[102,202]");
  }

  @Test
  void shouldRefuseAddSku_whenTargetItemLacksTheAttributeValue() throws Exception {
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(skuItemJson())));
    RemoteItem current = service.probe(1L, "7002").orElseThrow();

    assertThatThrownBy(
            () ->
                service.addSku(
                    current,
                    new SkuAddition(
                        List.of(new ItemAttribute("颜色", "绿色")), new BigDecimal("25.00"), 4)))
        .isInstanceOf(BusinessException.class)
        .satisfies(
            error ->
                assertThat(((BusinessException) error).getMessage())
                    .isEqualTo(WeidianItemSyncService.ATTRIBUTE_MISSING + "颜色=绿色"));
    verify(weidian, never()).addItemSku(anyLong(), any());
  }

  @Test
  void shouldDeleteSkuById() {
    service.deleteSku(1L, "7002", 9002L);

    ArgumentCaptor<DeleteItemSkuRequest> captor =
        ArgumentCaptor.forClass(DeleteItemSkuRequest.class);
    verify(weidian).deleteItemSku(eq(1L), captor.capture());
    assertThat(captor.getValue().itemId()).isEqualTo("7002");
    assertThat(captor.getValue().skuIds()).containsExactly("9002");
    assertThat(json.writeValueAsString(captor.getValue())).contains("\"skus\":[\"9002\"]");
  }

  @Test
  void shouldTreatSkuAlreadyDeletedAsSuccess() {
    when(weidian.deleteItemSku(eq(1L), any()))
        .thenThrow(new WeidianApiException(20070, "您所修改的SKU已经被删除", false));

    service.deleteSku(1L, "7002", 9002L);
  }

  @Test
  void shouldRefuseAddSku_whenTargetItemLacksTheAttributeGroup() throws Exception {
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(skuItemJson())));
    RemoteItem current = service.probe(1L, "7002").orElseThrow();

    assertThatThrownBy(
            () ->
                service.addSku(
                    current,
                    new SkuAddition(
                        List.of(new ItemAttribute("款式", "经典")), new BigDecimal("25.00"), 4)))
        .isInstanceOf(BusinessException.class)
        .satisfies(
            error ->
                assertThat(((BusinessException) error).getMessage())
                    .isEqualTo(WeidianItemSyncService.ATTRIBUTE_MISSING + "款式=经典"));
    verify(weidian, never()).addItemSku(anyLong(), any());
  }

  @Test
  void shouldResolveRealHyphenatedAttrIds_andNotRelyOnSkuTitles() throws Exception {
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(skuItemJson())));
    RemoteItem current = service.probe(1L, "7002").orElseThrow();

    assertThat(current.skus()).hasSize(2);
    assertThat(current.skus().get(0).attributeIds()).containsExactly(101L, 201L);
    assertThat(current.skus().get(0).attributes())
        .containsExactly(new ItemAttribute("颜色", "红色"), new ItemAttribute("尺寸", "S"));
  }

  @Test
  void shouldReturnEmpty_whenWeidianReportsTheItemMissing() {
    when(weidian.itemForSync(anyLong(), any()))
        .thenThrow(new WeidianApiException(20025, "商品不存在", false));

    assertThat(service.probe(1L, "404")).isEmpty();
  }

  @Test
  void shouldKeepWeidianError_whenProbeFails() {
    when(weidian.itemForSync(anyLong(), any()))
        .thenThrow(new WeidianApiException(50001, "Weidian API error 50001", false));

    assertThatThrownBy(() -> service.probe(1L, "7001"))
        .isInstanceOfSatisfying(
            WeidianApiException.class, error -> assertThat(error.statusCode()).isEqualTo(50001));
  }

  @Test
  void shouldKeepTransportError_whenProbeFails() {
    when(weidian.itemForSync(anyLong(), any())).thenThrow(new WeidianTransportException(true));

    assertThatThrownBy(() -> service.probe(1L, "7001"))
        .isInstanceOf(WeidianTransportException.class);
  }

  @Test
  void shouldKeepRetryableFlag_whenProbeHitsFrequencyLimit() {
    when(weidian.itemForSync(anyLong(), any()))
        .thenThrow(new WeidianApiException(10004, "Weidian API error 10004", true));

    assertThatThrownBy(() -> service.probe(1L, "7001"))
        .isInstanceOfSatisfying(
            WeidianApiException.class,
            error -> {
              assertThat(error.statusCode()).isEqualTo(10004);
              assertThat(error.retryable()).isTrue();
            });
  }

  @Test
  void shouldNotConfirmSeller_andRefuseUpdate_whenSellerIdDiffers() throws Exception {
    when(weidian.itemForSync(eq(1L), any()))
        .thenReturn(parser.item(json.readTree(withSeller(minimalItemJson(), "other-seller"))));

    RemoteItem current = service.probe(1L, "7003").orElseThrow();

    assertThat(current.sellerConfirmed()).isFalse();
    assertThatThrownBy(
            () ->
                service.update(
                    current,
                    new ItemValues(
                        "新名称", List.of("https://img.example/c.jpg"), null, true, List.of())))
        .isInstanceOfSatisfying(
            BusinessException.class,
            error -> {
              assertThat(error.getErrorCode()).isEqualTo(ErrorCode.WEIDIAN_API_FAILED);
              assertThat(error.getMessage()).isEqualTo(WeidianItemSyncService.NOT_OWNED);
            });
    verify(weidian, never()).updateItem(anyLong(), any());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"", "\"itemDeliveryDTOs\":[],", "\"itemDeliveryDTOs\":[{\"deliveryId\":4},{}],"})
  void shouldOmitMissingDeliveryMethodsWhenUpdatingTitlePriceAndStock(String delivery)
      throws Exception {
    String raw =
        """
        {%s"itemid":"7004","item_name":"原名称","seller_id":"shop-1","price":"9.00",
         "status":"onsale","imgs":["https://img.example/a.jpg"],
         "free_delivery":1,"remote_free_delivery":0,"itemTemplateInfo":{"template_id":123},
         "attrList":[{"attrTitle":"颜色","attrValues":[{"attrId":101,"attrValue":"红色"}]}],
         "skus":[{"id":"9001","attr_ids":"101","price":"9.00","stock":2}]}
        """;
    when(weidian.itemForSync(eq(1L), any()))
        .thenReturn(parser.item(json.readTree(raw.formatted(delivery))));
    RemoteItem current = service.probe(1L, "7004").orElseThrow();
    service.update(
        current,
        new ItemValues(
            "新名称",
            List.of("https://img.example/a.jpg"),
            BigDecimal.TEN,
            true,
            List.of(new SkuValue(9001L, BigDecimal.TEN, 9, null))));
    ArgumentCaptor<UpdateItemRequest> captor = ArgumentCaptor.forClass(UpdateItemRequest.class);
    verify(weidian).updateItem(eq(1L), captor.capture());
    UpdateItemRequest request = captor.getValue();
    assertThat(json.readTree(json.writeValueAsString(request)).has("itemDeliveryList")).isFalse();
    assertThat(request.itemName()).isEqualTo("新名称");
    assertThat(request.skus().getFirst().price()).isEqualByComparingTo(BigDecimal.TEN);
    assertThat(request.skus().getFirst().stock()).isEqualTo(9);
    assertThat(request.expressFeeTemplateId()).isEqualTo(123L);
    assertThat(request.freeDelivery()).isTrue();
    assertThat(request.remoteFreeDelivery()).isFalse();
  }

  @Test
  void shouldLogFieldNamesAndSkuIds_withoutFieldValues() throws Exception {
    String raw =
        """
        {"itemid":"7002","item_name":"VALUES_MUST_NOT_APPEAR","seller_id":"shop-1",
         "price":"123.45","stock":7,"status":"onsale",
         "imgs":["https://img.example/secret-image.jpg"],
         "itemDeliveryDTOs":[{"deliveryId":4}],
         "tempAttr":true,
         "attrList":[{"attrTitle":"颜色","attrValues":[{"attrId":101,"attrValue":"红色"}]}],
         "skus":[{"id":"9001","attr_ids":"101","price":"20.00","stock":3}]}
        """;
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(raw)));

    service.probe(1L, "7002");

    String logged =
        logs.list.stream().map(ILoggingEvent::getFormattedMessage).reduce("", String::concat);
    assertThat(logged).contains("vdian.item.get");
    assertThat(logged).contains("fields=[");
    assertThat(logged).contains("skus=[9001:101]");
    assertThat(logged).doesNotContain("VALUES_MUST_NOT_APPEAR");
    assertThat(logged).doesNotContain("123.45");
    assertThat(logged).doesNotContain("secret-image.jpg");
    assertThat(logged).doesNotContain("红色");
  }

  @Test
  void shouldRejectUnknownSkuValue_withoutCallingWeidian() throws Exception {
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(skuItemJson())));
    RemoteItem current = service.probe(1L, "7002").orElseThrow();

    assertThatThrownBy(
            () ->
                service.update(
                    current,
                    new ItemValues(
                        "新名称",
                        List.of("https://img.example/c.jpg"),
                        null,
                        true,
                        List.of(new SkuValue(9999L, new BigDecimal("1.00"), 1)))))
        .isInstanceOf(IllegalArgumentException.class);
    verify(weidian, never()).updateItem(anyLong(), any());
  }

  @Test
  void shouldKeepEmptyShareText_whenWeidianReturnedIt() throws Exception {
    String raw =
        """
        {"itemid":"7005","item_name":"分享文案为空","seller_id":"shop-1","price":"9.00",
         "status":"onsale","itemComment":"",
         "imgs":["https://img.example/a.jpg"],"itemDeliveryDTOs":[{"deliveryId":4}]}
        """;
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(raw)));

    RemoteItem current = service.probe(1L, "7005").orElseThrow();
    service.update(
        current,
        new ItemValues("新名称", List.of("https://img.example/a.jpg"), null, true, List.of()));

    ArgumentCaptor<UpdateItemRequest> captor = ArgumentCaptor.forClass(UpdateItemRequest.class);
    verify(weidian).updateItem(eq(1L), captor.capture());
    assertThat(captor.getValue().itemComment()).isEmpty();
    assertThat(json.writeValueAsString(captor.getValue())).contains("\"itemComment\":\"\"");
  }

  @Test
  void shouldRejectMissingRequiredValues_withoutCallingWeidian() throws Exception {
    when(weidian.itemForSync(eq(1L), any()))
        .thenReturn(parser.item(json.readTree(minimalItemJson())));
    RemoteItem current = service.probe(1L, "7003").orElseThrow();

    assertThatThrownBy(
            () ->
                service.update(
                    current,
                    new ItemValues(
                        " ", List.of("https://img.example/a.jpg"), null, true, List.of())))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> service.update(current, new ItemValues("新名称", List.of(), null, true, List.of())))
        .isInstanceOf(IllegalArgumentException.class);
    verify(weidian, never()).updateItem(anyLong(), any());
  }

  @Test
  void shouldRejectUpdate_whenAReadSkuHasNoId() throws Exception {
    String raw =
        """
        {"itemid":"7006","item_name":"型号缺 ID","seller_id":"shop-1","price":"20.00","stock":3,
         "status":"onsale","imgs":["https://img.example/a.jpg"],
         "itemDeliveryDTOs":[{"deliveryId":4}],
         "attrList":[{"attrTitle":"颜色","attrValues":[{"attrId":101,"attrValue":"红色"}]}],
         "skus":[{"attr_ids":"101","price":"20.00","stock":3}]}
        """;
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(raw)));
    RemoteItem current = service.probe(1L, "7006").orElseThrow();

    assertThatThrownBy(
            () ->
                service.update(
                    current,
                    new ItemValues(
                        "新名称", List.of("https://img.example/a.jpg"), null, true, List.of())))
        .isInstanceOfSatisfying(
            BusinessException.class,
            error ->
                assertThat(error.getMessage()).isEqualTo(WeidianItemSyncService.SKU_ID_MISSING));
    verify(weidian, never()).updateItem(anyLong(), any());
  }

  @Test
  void shouldRejectUpdate_whenAReadSkuHasNoAttrIds() throws Exception {
    String raw =
        """
        {"itemid":"7007","item_name":"型号缺属性","seller_id":"shop-1","price":"20.00","stock":3,
         "status":"onsale","imgs":["https://img.example/a.jpg"],
         "itemDeliveryDTOs":[{"deliveryId":4}],
         "attrList":[{"attrTitle":"颜色","attrValues":[{"attrId":101,"attrValue":"红色"}]}],
         "skus":[{"id":"9001","price":"20.00","stock":3}]}
        """;
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(raw)));
    RemoteItem current = service.probe(1L, "7007").orElseThrow();

    assertThatThrownBy(
            () ->
                service.update(
                    current,
                    new ItemValues(
                        "新名称",
                        List.of("https://img.example/a.jpg"),
                        null,
                        true,
                        List.of(new SkuValue(9001L, new BigDecimal("21.00"), 4)))))
        .isInstanceOfSatisfying(
            BusinessException.class,
            error ->
                assertThat(error.getMessage())
                    .isEqualTo(WeidianItemSyncService.SKU_ATTRIBUTES_MISSING));
    verify(weidian, never()).updateItem(anyLong(), any());
  }

  @Test
  void shouldRejectUpdate_whenAReadSkuAttributeIsNotInTheAttrList() throws Exception {
    String raw =
        """
        {"itemid":"7008","item_name":"型号属性不在列表","seller_id":"shop-1","price":"20.00",
         "stock":3,"status":"onsale","imgs":["https://img.example/a.jpg"],
         "itemDeliveryDTOs":[{"deliveryId":4}],
         "attrList":[{"attrTitle":"颜色","attrValues":[{"attrId":101,"attrValue":"红色"}]}],
         "skus":[{"id":"9001","attr_ids":"999","price":"20.00","stock":3}]}
        """;
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(raw)));
    RemoteItem current = service.probe(1L, "7008").orElseThrow();

    assertThatThrownBy(
            () ->
                service.update(
                    current,
                    new ItemValues(
                        "新名称",
                        List.of("https://img.example/a.jpg"),
                        null,
                        true,
                        List.of(new SkuValue(9001L, new BigDecimal("21.00"), 4)))))
        .isInstanceOfSatisfying(
            BusinessException.class,
            error ->
                assertThat(error.getMessage())
                    .isEqualTo(WeidianItemSyncService.SKU_ATTRIBUTES_UNKNOWN));
    verify(weidian, never()).updateItem(anyLong(), any());
  }

  @Test
  void shouldInheritKnownAttrList_whenTheReadOmitsItAfterDelete() throws Exception {
    String raw =
        """
        {"itemid":"7002","item_name":"删除后缺属性列表","seller_id":"shop-1","price":"20.00",
         "stock":7,"status":"onsale","imgs":["https://img.example/a.jpg"],
         "itemDeliveryDTOs":[{"deliveryId":4}],
         "skus":[{"id":"9001","attr_ids":"101-201","price":"20.00","stock":3}]}
        """;
    String known =
        """
        [{"attrTitle":"颜色","attrValues":[{"attrId":101,"attrValue":"红色"},
                                           {"attrId":102,"attrValue":"蓝色"}]},
         {"attrTitle":"尺寸","attrValues":[{"attrId":201,"attrValue":"S"},
                                           {"attrId":202,"attrValue":"M"}]}]
        """;
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(raw)));

    RemoteItem current = service.probe(1L, "7002", known).orElseThrow();

    assertThat(current.attrListJson()).contains("\"attrId\":101");
    assertThat(current.skus())
        .singleElement()
        .satisfies(
            sku ->
                assertThat(sku.attributes())
                    .extracting(ItemAttribute::name, ItemAttribute::value)
                    .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("颜色", "红色"),
                        org.assertj.core.groups.Tuple.tuple("尺寸", "S")));

    service.addSku(
        current,
        new SkuAddition(List.of(new ItemAttribute("颜色", "蓝色")), new BigDecimal("25.00"), 4));

    ArgumentCaptor<AddItemSkuRequest> captor = ArgumentCaptor.forClass(AddItemSkuRequest.class);
    verify(weidian).addItemSku(eq(1L), captor.capture());
    assertThat(captor.getValue().skus())
        .singleElement()
        .satisfies(sku -> assertThat(sku.attributeIds()).containsExactly(102L));
  }

  @Test
  void shouldInheritKnownAttrList_whenTheResponseAttrListIsEmpty() throws Exception {
    String raw =
        """
        {"itemid":"7002","item_name":"空属性列表","seller_id":"shop-1","price":"20.00",
         "stock":7,"status":"onsale","imgs":["https://img.example/a.jpg"],
         "itemDeliveryDTOs":[{"deliveryId":4}],"attrList":[],
         "skus":[{"id":"9001","attr_ids":"101-201","price":"20.00","stock":3}]}
        """;
    String known =
        """
        [{"attrTitle":"颜色","attrValues":[{"attrId":101,"attrValue":"红色"},
                                           {"attrId":102,"attrValue":"蓝色"}]},
         {"attrTitle":"尺寸","attrValues":[{"attrId":201,"attrValue":"S"}]}]
        """;
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(raw)));

    RemoteItem current = service.probe(1L, "7002", known).orElseThrow();

    assertThat(current.attrListJson()).contains("\"attrId\":101").contains("\"attrId\":201");
    assertThat(current.skus())
        .singleElement()
        .satisfies(
            sku ->
                assertThat(sku.attributes())
                    .extracting(ItemAttribute::name, ItemAttribute::value)
                    .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("颜色", "红色"),
                        org.assertj.core.groups.Tuple.tuple("尺寸", "S")));

    service.addSku(
        current,
        new SkuAddition(List.of(new ItemAttribute("颜色", "蓝色")), new BigDecimal("25.00"), 4));

    ArgumentCaptor<AddItemSkuRequest> captor = ArgumentCaptor.forClass(AddItemSkuRequest.class);
    verify(weidian).addItemSku(eq(1L), captor.capture());
    assertThat(captor.getValue().skus())
        .singleElement()
        .satisfies(sku -> assertThat(sku.attributeIds()).containsExactly(102L));
  }

  @Test
  void shouldPreferTheResponseAttrList_overTheKnownAttrList() throws Exception {
    String raw =
        """
        {"itemid":"7002","item_name":"响应属性优先","seller_id":"shop-1","price":"20.00",
         "stock":7,"status":"onsale","imgs":["https://img.example/a.jpg"],
         "itemDeliveryDTOs":[{"deliveryId":4}],
         "attrList":[{"attrTitle":"颜色","attrValues":[{"attrId":102,"attrValue":"蓝色"}]}],
         "skus":[{"id":"9001","attr_ids":"102","price":"20.00","stock":3}]}
        """;
    String known =
        """
        [{"attrTitle":"颜色","attrValues":[{"attrId":101,"attrValue":"红色"}]}]
        """;
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(raw)));

    RemoteItem current = service.probe(1L, "7002", known).orElseThrow();

    assertThat(current.skus())
        .singleElement()
        .satisfies(
            sku ->
                assertThat(sku.attributes())
                    .extracting(ItemAttribute::value)
                    .containsExactly("蓝色"));
    assertThat(current.attrListJson()).contains("\"attrId\":102").doesNotContain("\"attrId\":101");
  }

  @Test
  void shouldRefuseUpdate_whenTheKnownAttrListDoesNotNameTheSkuIds() throws Exception {
    String raw =
        """
        {"itemid":"7002","item_name":"沿用属性不含 ID","seller_id":"shop-1","price":"20.00",
         "stock":3,"status":"onsale","imgs":["https://img.example/a.jpg"],
         "itemDeliveryDTOs":[{"deliveryId":4}],
         "skus":[{"id":"9001","attr_ids":"999","price":"20.00","stock":3}]}
        """;
    String known =
        """
        [{"attrTitle":"颜色","attrValues":[{"attrId":101,"attrValue":"红色"}]}]
        """;
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(raw)));

    RemoteItem current = service.probe(1L, "7002", known).orElseThrow();

    assertThat(current.skus().getFirst().attributes()).isEmpty();
    assertThatThrownBy(
            () ->
                service.update(
                    current,
                    new ItemValues(
                        "新名称",
                        List.of("https://img.example/a.jpg"),
                        null,
                        true,
                        List.of(new SkuValue(9001L, new BigDecimal("21.00"), 4)))))
        .isInstanceOfSatisfying(
            BusinessException.class,
            error ->
                assertThat(error.getMessage())
                    .isEqualTo(WeidianItemSyncService.SKU_ATTRIBUTES_UNKNOWN));
    verify(weidian, never()).updateItem(anyLong(), any());
  }

  @Test
  void shouldRefuseATitleOnlyUpdate_whenTheReadSkusHaveNoAttrList() throws Exception {
    String raw =
        """
        {"itemid":"7002","item_name":"缺属性定义","seller_id":"shop-1","price":"20.00",
         "stock":3,"status":"onsale","imgs":["https://img.example/a.jpg"],
         "itemDeliveryDTOs":[{"deliveryId":4}],
         "skus":[{"id":"9001","attr_ids":"101","price":"20.00","stock":3}]}
        """;
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(raw)));
    RemoteItem current = service.probe(1L, "7002").orElseThrow();

    assertThatThrownBy(
            () ->
                service.update(
                    current,
                    new ItemValues(
                        "新标题", List.of("https://img.example/a.jpg"), null, true, List.of())))
        .isInstanceOfSatisfying(
            BusinessException.class,
            error ->
                assertThat(error.getMessage())
                    .isEqualTo(WeidianItemSyncApi.ATTRIBUTE_READ_ANOMALY));
    verify(weidian, never()).updateItem(anyLong(), any());
  }

  @Test
  void shouldRefuseDetailUpdate_beforeSavingDetail_whenTheReadSkusHaveNoAttrList()
      throws Exception {
    String raw =
        """
        {"itemid":"7002","item_name":"缺属性定义","seller_id":"shop-1","price":"20.00",
         "stock":3,"status":"onsale","imgs":["https://img.example/a.jpg"],
         "itemDeliveryDTOs":[{"deliveryId":4}],
         "skus":[{"id":"9001","attr_ids":"101","price":"20.00","stock":3}]}
        """;
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(raw)));
    RemoteItem current = service.probe(1L, "7002").orElseThrow();

    assertThatThrownBy(
            () ->
                service.updateWithDetail(
                    current,
                    new ItemValues(
                        "新标题", List.of("https://img.example/a.jpg"), null, true, List.of()),
                    List.of(new DetailContent(1, null, null, "new detail", null, 1))))
        .isInstanceOfSatisfying(
            BusinessException.class,
            error ->
                assertThat(error.getMessage())
                    .isEqualTo(WeidianItemSyncApi.ATTRIBUTE_READ_ANOMALY));
    verify(weidian, never()).saveItemDetail(anyLong(), any());
    verify(weidian, never()).updateItem(anyLong(), any());
  }

  @Test
  void readsSkuImageFromSelectedAttribute() throws Exception {
    String raw =
        """
        {"itemid":"7002","item_name":"t1217","seller_id":"shop-1","price":"20.00",
         "status":"onsale","imgs":["https://img.example/a.jpg"],
         "attrList":[{"attrTitle":"color","attrValues":[{"attrId":101,"attrValue":"blue","img":"http://img.example/blue.jpg"}]}],
         "skus":[{"id":"9001","attr_ids":"101","price":"20.00","stock":3}]}
        """;
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(raw)));
    assertThat(service.probe(1L, "7002", null).orElseThrow().skus().getFirst().imageUrl())
        .isEqualTo("https://img.example/blue.jpg");
  }

  @Test
  void shouldKeepTheSkuUnresolved_whenNoKnownAttrListExists() throws Exception {
    String raw =
        """
        {"itemid":"7002","item_name":"没有已知属性列表","seller_id":"shop-1","price":"20.00",
         "stock":3,"status":"onsale","imgs":["https://img.example/a.jpg"],
         "itemDeliveryDTOs":[{"deliveryId":4}],
         "skus":[{"id":"9001","attr_ids":"101","price":"20.00","stock":3}]}
        """;
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(raw)));

    RemoteItem current = service.probe(1L, "7002", null).orElseThrow();

    assertThat(current.skus().getFirst().attributes()).isEmpty();
    assertThat(current.attrListJson()).isNull();
    assertThatThrownBy(
            () ->
                service.update(
                    current,
                    new ItemValues(
                        "新名称",
                        List.of("https://img.example/a.jpg"),
                        null,
                        true,
                        List.of(new SkuValue(9001L, new BigDecimal("21.00"), 4)))))
        .isInstanceOfSatisfying(
            BusinessException.class,
            error ->
                assertThat(error.getMessage()).isEqualTo(WeidianItemSyncService.ATTR_LIST_MISSING));
    verify(weidian, never()).updateItem(anyLong(), any());
  }

  @Test
  void shouldRejectUpdate_whenAReadSkuHasNoAttrList() throws Exception {
    String raw =
        """
        {"itemid":"7009","item_name":"型号缺属性列表","seller_id":"shop-1","price":"20.00",
         "stock":3,"status":"onsale","imgs":["https://img.example/a.jpg"],
         "itemDeliveryDTOs":[{"deliveryId":4}],
         "skus":[{"id":"9001","attr_ids":"101","price":"20.00","stock":3}]}
        """;
    when(weidian.itemForSync(eq(1L), any())).thenReturn(parser.item(json.readTree(raw)));
    RemoteItem current = service.probe(1L, "7009").orElseThrow();

    assertThatThrownBy(
            () ->
                service.update(
                    current,
                    new ItemValues(
                        "新名称",
                        List.of("https://img.example/a.jpg"),
                        null,
                        true,
                        List.of(new SkuValue(9001L, new BigDecimal("21.00"), 4)))))
        .isInstanceOfSatisfying(
            BusinessException.class,
            error ->
                assertThat(error.getMessage()).isEqualTo(WeidianItemSyncService.ATTR_LIST_MISSING));
    verify(weidian, never()).updateItem(anyLong(), any());
  }

  @Test
  void shouldSendItemOnSaleWithDocumentedOptValues() throws Exception {
    when(weidian.itemForSync(eq(1L), any()))
        .thenReturn(parser.item(json.readTree(minimalItemJson())));
    RemoteItem current = service.probe(1L, "7003").orElseThrow();

    service.updateOnSale(current, false);
    service.updateOnSale(current, true);

    verify(weidian).itemOnSale(1L, new ItemOnSaleRequest("7003", "2"));
    verify(weidian).itemOnSale(1L, new ItemOnSaleRequest("7003", "1"));
  }

  @Test
  void shouldRefuseItemOnSale_whenSellerIsNotConfirmed() throws Exception {
    when(shops.findShop(1L)).thenReturn(new ShopAccessDTO(1L, "A", "other-shop", 1, "S1"));
    when(weidian.itemForSync(eq(1L), any()))
        .thenReturn(parser.item(json.readTree(minimalItemJson())));
    RemoteItem current = service.probe(1L, "7003").orElseThrow();

    assertThatThrownBy(() -> service.updateOnSale(current, true))
        .isInstanceOfSatisfying(
            BusinessException.class,
            error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.WEIDIAN_API_FAILED));
    verify(weidian, never()).itemOnSale(anyLong(), any());
  }

  @Test
  void shouldFlagModelsIndicated_whenSkusIsMissingButAttrListOrPriceRangeIsPresent()
      throws Exception {
    String attrListRaw =
        """
        {"itemid":"7010","item_name":"缺型号列表带属性","seller_id":"shop-1","price":"0.01-1.00",
         "stock":96,"status":"onsale","imgs":["https://img.example/a.jpg"],
         "attrList":[{"attrTitle":"颜色","attrValues":[{"attrId":101,"attrValue":"红色"}]}]}
        """;
    String rangeRaw =
        """
        {"itemid":"7011","item_name":"缺型号列表带区间价","seller_id":"shop-1","price":"0.01-1.00",
         "stock":9,"status":"onsale","imgs":["https://img.example/a.jpg"]}
        """;
    when(weidian.itemForSync(eq(1L), any()))
        .thenReturn(parser.item(json.readTree(attrListRaw)))
        .thenReturn(parser.item(json.readTree(rangeRaw)))
        .thenReturn(parser.item(json.readTree(minimalItemJson())));

    RemoteItem withAttrList = service.probe(1L, "7010").orElseThrow();
    RemoteItem withRange = service.probe(1L, "7011").orElseThrow();
    RemoteItem plain = service.probe(1L, "7003").orElseThrow();

    assertThat(withAttrList.skus()).isNull();
    assertThat(withAttrList.modelsIndicated()).isTrue();
    assertThat(withAttrList.price()).isNull();
    assertThat(withRange.skus()).isNull();
    assertThat(withRange.modelsIndicated()).isTrue();
    assertThat(plain.modelsIndicated()).isFalse();
  }

  private static String minimalItemJson() {
    return """
        {"itemid":"7003","item_name":"旧名称","seller_id":"shop-1","price":"9.00","stock":4,
         "status":"onsale","imgs":["https://img.example/a.jpg"],
         "itemDeliveryDTOs":[{"deliveryId":4}]}
        """;
  }

  private static String skuItemJson() {
    return """
        {"itemid":"7002","item_name":"旧名称","seller_id":"shop-1","price":"20.00","stock":7,
         "status":"onsale","imgs":["https://img.example/a.jpg"],
         "itemDeliveryDTOs":[{"deliveryId":4}],
         "attrList":[
           {"attrTitle":"颜色","attrValues":[
             {"attrId":101,"attrValue":"红色"},{"attrId":102,"attrValue":"蓝色"}]},
           {"attrTitle":"尺寸","attrValues":[
             {"attrId":201,"attrValue":"S"},{"attrId":202,"attrValue":"M"}]}],
         "skus":[
           {"id":"9001","attr_ids":"101-201","price":"20.00","stock":3},
           {"id":"9002","attr_ids":"102-202","price":"25.00","stock":4}]}
        """;
  }

  private String withSeller(String raw, String seller) throws Exception {
    JsonNode node = json.readTree(raw);
    ((tools.jackson.databind.node.ObjectNode) node).put("seller_id", seller);
    return node.toString();
  }
}
