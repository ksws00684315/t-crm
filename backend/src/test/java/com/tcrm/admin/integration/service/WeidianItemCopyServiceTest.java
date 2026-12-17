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

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.tcrm.admin.integration.api.WeidianBusinessApi;
import com.tcrm.admin.integration.api.WeidianBusinessApi.AddItemRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.AddItemResponse;
import com.tcrm.admin.integration.api.WeidianBusinessApi.AttributeGroup;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemDetailResponse;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemDetailResponseBlock;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemResponse;
import com.tcrm.admin.integration.api.WeidianBusinessApi.SaveItemDetailResponse;
import com.tcrm.admin.integration.mapper.WeidianShopAuthMapper;
import com.tcrm.admin.product.api.CopyDailyQuotaApi;
import com.tcrm.admin.product.api.ShopAccessApi;
import com.tcrm.admin.product.api.ShopAccessDTO;
import com.tcrm.admin.product.api.WeidianItemCopyApi.CopyResult;
import com.tcrm.admin.product.api.WeidianItemCopyApi.ProbedItem;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class WeidianItemCopyServiceTest {
  private final WeidianBusinessApi weidian = mock(WeidianBusinessApi.class);
  private final WeidianShopAuthMapper auths = mock(WeidianShopAuthMapper.class);
  private final ShopAccessApi shops = mock(ShopAccessApi.class);
  private final CopyDailyQuotaApi dailyQuota = mock(CopyDailyQuotaApi.class);
  private final JsonMapper json = JsonMapper.builder().build();
  private final WeidianBusinessApiParser parser = new WeidianBusinessApiParser();
  private final Logger copyLogger = (Logger) LoggerFactory.getLogger(WeidianItemCopyService.class);
  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
  private WeidianItemCopyService service;

  @BeforeEach
  void setUp() {
    service = new WeidianItemCopyService(weidian, auths, shops, dailyQuota);
    when(dailyQuota.tryAcquire()).thenReturn(true);
    logs.start();
    copyLogger.addAppender(logs);
  }

  @AfterEach
  void tearDown() {
    copyLogger.detachAppender(logs);
  }

  @Test
  void shouldCopy_withoutCallingAdd_whenNameOrPriceMissing() {
    when(weidian.item(anyLong(), any()))
        .thenReturn(new ItemResponse("1", null, null, null, 1, "1", null));

    assertThatThrownBy(() -> service.copy(1L, "1", 2L))
        .isInstanceOf(BusinessException.class)
        .satisfies(
            e -> {
              BusinessException be = (BusinessException) e;
              assertThat(be.getMessage()).isEqualTo(WeidianItemCopyService.SOURCE_INCOMPLETE);
            });
    verify(weidian, never()).addItem(anyLong(), any());
  }

  @Test
  void shouldReturnSuccessWithWarning_whenDetailSaveFailsAfterAdd() {
    when(weidian.item(anyLong(), any()))
        .thenReturn(new ItemResponse("10", "Name", null, new BigDecimal("3.5"), 2, "1", null));
    when(weidian.itemDetail(anyLong(), any()))
        .thenReturn(
            new ItemDetailResponse(
                List.of(new ItemDetailResponseBlock(1, "https://img", null, 1, null, null, null)),
                null));
    when(weidian.addItem(eq(2L), any())).thenReturn(new AddItemResponse(99L, List.of(), null));
    when(weidian.saveItemDetail(eq(2L), any()))
        .thenThrow(new WeidianApiException(500, "Weidian API error 500", false));

    CopyResult result = service.copy(1L, "10", 2L);

    assertThat(result.newItemId()).isEqualTo("99");
    assertThat(result.detailWarning()).isEqualTo(WeidianItemCopyService.DETAIL_SAVE_WARNING);
    verify(weidian).addItem(eq(2L), any());
    verify(weidian).saveItemDetail(eq(2L), any());
  }

  @Test
  void shouldReturnEmpty_whenProbeSeesExplicitNotFound() {
    when(weidian.item(anyLong(), any()))
        .thenThrow(new WeidianApiException(10003, "item not exist", false));

    assertThat(service.probe(1L, "404")).isEmpty();
  }

  @Test
  void shouldFailProbe_whenWeidianReturnsOtherError() {
    when(weidian.item(anyLong(), any()))
        .thenThrow(new WeidianApiException(50001, "Weidian API error 50001", false));

    assertThatThrownBy(() -> service.probe(1L, "1"))
        .isInstanceOf(BusinessException.class)
        .satisfies(
            e -> {
              BusinessException be = (BusinessException) e;
              assertThat(be.getErrorCode()).isEqualTo(ErrorCode.WEIDIAN_API_FAILED);
              assertThat(be.getMessage()).contains("微店接口调用失败");
              assertThat(be.getMessage()).contains("50001");
            });
  }

  @Test
  void shouldProbeHit_whenItemExists() {
    when(weidian.item(anyLong(), any()))
        .thenReturn(new ItemResponse("7", "Hit", null, new BigDecimal("1.00"), 1, "1", null));

    Optional<?> hit = service.probe(3L, "7");
    assertThat(hit).isPresent();
  }

  @Test
  void shouldConfirmSeller_onlyForTheOwningShop() {
    // Task 137: Weidian item.get answers any shop's token for any item, so with two authorised
    // shops every source item looked present in both and failed as "多个店铺都有该商品".
    when(shops.findShop(3L)).thenReturn(new ShopAccessDTO(3L, "A", "1000000001", 1, "S3"));
    when(shops.findShop(4L)).thenReturn(new ShopAccessDTO(4L, "B", "1000000002", 1, "S4"));
    when(weidian.item(anyLong(), any()))
        .thenReturn(
            new ItemResponse("7", "Hit", "1000000001", new BigDecimal("1.00"), 1, "1", null));

    assertThat(service.probe(3L, "7").orElseThrow().sellerConfirmed()).isTrue();
    assertThat(service.probe(4L, "7").orElseThrow().sellerConfirmed()).isFalse();
  }

  @Test
  void shouldNotConfirmSeller_whenSellerIdMissing() {
    when(shops.findShop(3L)).thenReturn(new ShopAccessDTO(3L, "A", "1000000001", 1, "S3"));
    when(weidian.item(anyLong(), any()))
        .thenReturn(new ItemResponse("7", "Hit", null, new BigDecimal("1.00"), 1, "1", null));

    assertThat(service.probe(3L, "7").orElseThrow().sellerConfirmed()).isFalse();
  }

  @Test
  void shouldProbeFirstImageAsHttps_whenItemHasSeveralImages() throws Exception {
    // Task 131: the auto-registered product had no image; Weidian returns http:// addresses.
    when(weidian.item(anyLong(), any()))
        .thenReturn(
            new ItemResponse(
                "7",
                "Hit",
                null,
                new BigDecimal("1.00"),
                1,
                "1",
                json.readTree(
                    "{\"imgs\":[\"http://wd.geilicdn.com/a.jpg\",\"http://wd.geilicdn.com/b.jpg\"]}")));

    ProbedItem hit = service.probe(3L, "7").orElseThrow();

    assertThat(hit.imageUrl()).isEqualTo("https://wd.geilicdn.com/a.jpg");
  }

  @Test
  void shouldProbeLowestSkuPrice_whenSkuPricesDiffer() throws Exception {
    // Task 132: a multi-spec item with differing SKU prices returned no parseable item price, so
    // the probe reported the source as incomplete.
    when(weidian.item(anyLong(), any()))
        .thenReturn(
            new ItemResponse(
                "7",
                "Hit",
                null,
                null,
                1,
                "onsale",
                json.readTree(
                    "{\"price\":\"20.00-35.50\",\"skus\":[{\"price\":\"35.50\"},"
                        + "{\"price\":\"20.00\"},{\"price\":\"28.00\"}]}")));

    assertThat(service.probe(3L, "7").orElseThrow().price()).isEqualByComparingTo("20.00");
  }

  @Test
  void shouldBuildAddWithLowestSkuPrice_whenItemPriceMissing() throws Exception {
    ItemResponse item =
        new ItemResponse(
            "7",
            "Multi",
            null,
            null,
            3,
            "onsale",
            json.readTree(
                "{\"price\":\"\",\"skus\":[{\"price\":\"35.50\",\"stock\":1},"
                    + "{\"price\":\"20.00\",\"stock\":2}]}"));

    AddItemRequest add = WeidianItemCopyService.buildAdd(item);

    assertThat(add.price()).isEqualByComparingTo("20.00");
    assertThat(add.skus())
        .extracting(sku -> sku.price().toPlainString())
        .containsExactly("35.50", "20.00");
  }

  @Test
  void shouldSendSourceDeliveryTypes_whenBuildingAdd() throws Exception {
    // Task 186: a copy created without itemDeliveryList has no itemDeliveryDTOs on read-back, so
    // vdian.item.update cannot be built and every copy sync fails.
    JsonNode raw =
        json.readTree(
            """
            {"itemid":"7933016936","item_name":"Name","price":"9.90",
             "itemDeliveryDTOs":[{"deliveryId":4,"deliveryName":"快递发货"},{"deliveryId":8}]}
            """);

    AddItemRequest add = WeidianItemCopyService.buildAdd(parser.item(raw));

    assertThat(add.deliveryTypes()).containsExactly(4, 8);
  }

  @Test
  void shouldLeaveDeliveryTypesNull_whenSourceHasNoDeliveryMethods() throws Exception {
    JsonNode raw =
        json.readTree(
            """
            {"itemid":"7933016936","item_name":"Name","price":"9.90","skus":[]}
            """);

    AddItemRequest add = WeidianItemCopyService.buildAdd(parser.item(raw));

    assertThat(add.deliveryTypes()).isNull();
  }

  @Test
  void shouldProbeNoImage_whenItemHasNoImages() {
    when(weidian.item(anyLong(), any()))
        .thenReturn(new ItemResponse("7", "Hit", null, new BigDecimal("1.00"), 1, "1", null));

    assertThat(service.probe(3L, "7").orElseThrow().imageUrl()).isNull();
  }

  @Test
  void shouldReportAuthorized_fromShopAuthCount() {
    when(auths.selectCount(any())).thenReturn(1L);
    assertThat(service.isShopAuthorized(9L)).isTrue();
    when(auths.selectCount(any())).thenReturn(0L);
    assertThat(service.isShopAuthorized(9L)).isFalse();
  }

  @Test
  void readsVariantNamesAndSummedStockFromTheOwningShop() {
    when(auths.selectCount(any())).thenReturn(1L);
    when(shops.findShop(3L)).thenReturn(new ShopAccessDTO(3L, "A", "1000000001", 1, "S3"));
    when(weidian.item(eq(3L), any()))
        .thenReturn(
            new ItemResponse(
                "7",
                "Test",
                "1000000001",
                BigDecimal.ONE,
                null,
                "1",
                json.readTree(
                    """
                    {"attrList":[{"attrTitle":"Color","attrValues":[{"attrId":42,"attrValue":"White","img":"http://img.example.com/white.png"}]}],
                     "skus":[{"attr_ids":"42","price":"12.50","stock":3,"merchantCode":"A1"}]}
                    """)));
    var result = service.read(3L, "7");
    assertThat(result.stock()).isEqualTo(3);
    assertThat(result.variants())
        .singleElement()
        .satisfies(
            variant -> {
              assertThat(variant.name()).isEqualTo("White");
              assertThat(variant.code()).isEqualTo("A1");
              assertThat(variant.options()).containsExactly("White");
              assertThat(variant.imageUrl()).isEqualTo("https://img.example.com/white.png");
            });
    assertThat(service.read(3L, "8")).isNull();
  }

  @Test
  void shouldTreatChineseNotExistMessage_asNotFound() {
    assertThat(WeidianItemCopyService.isItemNotFound(new WeidianApiException(1, "商品不存在", false)))
        .isTrue();
    assertThat(WeidianItemCopyService.isItemNotFound(new WeidianApiException(1, "不属于该店铺", false)))
        .isTrue();
    assertThat(
            WeidianItemCopyService.isItemNotFound(
                new WeidianApiException(999, "rate limited", true)))
        .isFalse();
  }

  @Test
  void shouldNotCallAdd_whenDailyQuotaIsUsedUp() {
    when(weidian.item(anyLong(), any()))
        .thenReturn(new ItemResponse("10", "Name", null, new BigDecimal("3.5"), 2, "1", null));
    when(weidian.itemDetail(anyLong(), any())).thenReturn(new ItemDetailResponse(List.of(), null));
    when(dailyQuota.tryAcquire()).thenReturn(false);

    assertThatThrownBy(() -> service.copy(1L, "10", 2L))
        .isInstanceOf(BusinessException.class)
        .satisfies(
            e ->
                assertThat(((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.COPY_DAILY_QUOTA_EXCEEDED));
    verify(weidian, never()).addItem(anyLong(), any());
  }

  @Test
  void shouldCountOneQuotaUnit_perAddCall() {
    when(weidian.item(anyLong(), any()))
        .thenReturn(new ItemResponse("10", "Name", null, new BigDecimal("3.5"), 2, "1", null));
    when(weidian.itemDetail(anyLong(), any())).thenReturn(new ItemDetailResponse(List.of(), null));
    when(weidian.addItem(eq(2L), any())).thenReturn(new AddItemResponse(88L, List.of(), null));

    service.copy(1L, "10", 2L);

    verify(dailyQuota).tryAcquire();
  }

  @Test
  void shouldCopyFully_whenDetailSaveSucceeds() {
    when(weidian.item(anyLong(), any()))
        .thenReturn(new ItemResponse("10", "Name", null, new BigDecimal("3.5"), 2, "1", null));
    when(weidian.itemDetail(anyLong(), any())).thenReturn(new ItemDetailResponse(List.of(), null));
    when(weidian.addItem(eq(2L), any())).thenReturn(new AddItemResponse(88L, List.of(), null));

    CopyResult result = service.copy(1L, "10", 2L);

    assertThat(result.newItemId()).isEqualTo("88");
    assertThat(result.detailWarning()).isNull();
    verify(weidian, never()).saveItemDetail(anyLong(), any());
  }

  @Test
  void shouldNotSendMerchantCode_whenCopyingItem() throws Exception {
    JsonNode raw =
        json.readTree(
            """
            {"itemid":"7895568922","item_name":"Name","price":308.00,"merchant_code":"SRC-001",
             "skus":[{"merchantCode":"SKU-001","price":308.00,"stock":5}]}
            """);
    when(weidian.item(anyLong(), any())).thenReturn(parser.item(raw));
    when(weidian.itemDetail(anyLong(), any())).thenReturn(new ItemDetailResponse(List.of(), null));
    when(weidian.addItem(eq(2L), any())).thenReturn(new AddItemResponse(88L, List.of(), null));

    service.copy(1L, "7895568922", 2L);

    ArgumentCaptor<AddItemRequest> add = ArgumentCaptor.forClass(AddItemRequest.class);
    verify(weidian).addItem(eq(2L), add.capture());
    assertThat(add.getValue().merchantCode()).isNull();
    assertThat(add.getValue().skus())
        .singleElement()
        .satisfies(sku -> assertThat(sku.merchantCode()).isNull());
  }

  @Test
  void shouldSendSourceAttributes_whenItemHasSkus() throws Exception {
    // Shape from the vdian.item.get docs: item-level attrList, SKU attr_ids joined by "-".
    // Without attrList and attrIds Weidian rejects the copy with 200056 "SKU标题不能为空".
    JsonNode raw =
        json.readTree(
            """
            {"itemid":"7895568922","item_name":"Name","price":"112.00",
             "attrList":[
               {"attrTitle":"颜色","attrValues":[{"attrId":764647,"attrValue":"蓝色"}]},
               {"attrTitle":"型号","attrValues":[{"attrId":"764651","attrValue":"L"}]}],
             "skus":[{"id":"5884429004","title":"L ; 蓝色","attr_ids":"764651-764647",
                      "price":"112.00","stock":2}]}
            """);
    when(weidian.item(anyLong(), any())).thenReturn(parser.item(raw));
    when(weidian.itemDetail(anyLong(), any())).thenReturn(new ItemDetailResponse(List.of(), null));
    when(weidian.addItem(eq(2L), any())).thenReturn(new AddItemResponse(88L, List.of(), null));

    service.copy(1L, "7895568922", 2L);

    ArgumentCaptor<AddItemRequest> add = ArgumentCaptor.forClass(AddItemRequest.class);
    verify(weidian).addItem(eq(2L), add.capture());
    AddItemRequest request = add.getValue();
    assertThat(request.createTempAttr()).isTrue();
    assertThat(request.attributes()).extracting(AttributeGroup::title).containsExactly("颜色", "型号");
    assertThat(request.attributes().get(1).values())
        .singleElement()
        .satisfies(
            value -> {
              assertThat(value.id()).isEqualTo(764651L);
              assertThat(value.value()).isEqualTo("L");
            });
    assertThat(request.skus())
        .singleElement()
        .satisfies(sku -> assertThat(sku.attributeIds()).containsExactly(764651L, 764647L));
  }

  @Test
  void shouldSendNoAttributes_whenItemHasNoSkus() throws Exception {
    JsonNode raw =
        json.readTree(
            """
            {"itemid":"7895568922","item_name":"Name","price":"9.90","skus":[]}
            """);
    when(weidian.item(anyLong(), any())).thenReturn(parser.item(raw));
    when(weidian.itemDetail(anyLong(), any())).thenReturn(new ItemDetailResponse(List.of(), null));
    when(weidian.addItem(eq(2L), any())).thenReturn(new AddItemResponse(88L, List.of(), null));

    service.copy(1L, "7895568922", 2L);

    ArgumentCaptor<AddItemRequest> add = ArgumentCaptor.forClass(AddItemRequest.class);
    verify(weidian).addItem(eq(2L), add.capture());
    assertThat(add.getValue().attributes()).isNull();
    assertThat(add.getValue().createTempAttr()).isNull();
    assertThat(add.getValue().skus()).isNull();
  }

  @Test
  void shouldSaveDetail_whenBlocksPresent() {
    when(weidian.item(anyLong(), any()))
        .thenReturn(new ItemResponse("10", "Name", null, new BigDecimal("3.5"), 2, "1", null));
    when(weidian.itemDetail(anyLong(), any()))
        .thenReturn(
            new ItemDetailResponse(
                List.of(new ItemDetailResponseBlock(1, "https://img", null, 1, null, null, null)),
                null));
    when(weidian.addItem(eq(2L), any())).thenReturn(new AddItemResponse(77L, List.of(), null));
    when(weidian.saveItemDetail(eq(2L), any())).thenReturn(new SaveItemDetailResponse("tmp", null));

    CopyResult result = service.copy(1L, "10", 2L);
    assertThat(result.detailWarning()).isNull();
    verify(weidian).saveItemDetail(eq(2L), any());
  }

  @Test
  void shouldCopyAndSaveDetail_whenAddReturnsItemidField() throws Exception {
    when(weidian.item(anyLong(), any()))
        .thenReturn(new ItemResponse("10", "Name", null, new BigDecimal("3.5"), 2, "1", null));
    when(weidian.itemDetail(anyLong(), any()))
        .thenReturn(
            new ItemDetailResponse(
                List.of(new ItemDetailResponseBlock(1, "https://img", null, 1, null, null, null)),
                null));
    when(weidian.addItem(eq(2L), any()))
        .thenReturn(parser.addItem(json.readTree("{\"add_sku_ids\":[],\"itemid\":2234677858}")));
    when(weidian.saveItemDetail(eq(2L), any())).thenReturn(new SaveItemDetailResponse("tmp", null));

    CopyResult result = service.copy(1L, "10", 2L);

    assertThat(result.newItemId()).isEqualTo("2234677858");
    assertThat(result.detailWarning()).isNull();
    verify(weidian).saveItemDetail(eq(2L), any());
  }

  @Test
  void shouldFailWithExplicitMessage_whenAddSucceedsButNoItemIdRecognised() throws Exception {
    when(weidian.item(anyLong(), any()))
        .thenReturn(new ItemResponse("10", "Name", null, new BigDecimal("3.5"), 2, "1", null));
    when(weidian.itemDetail(anyLong(), any())).thenReturn(new ItemDetailResponse(List.of(), null));
    JsonNode raw = json.readTree("{\"add_sku_ids\":[],\"new_goods\":\"SECRET-VALUE-42\"}");
    when(weidian.addItem(eq(2L), any())).thenReturn(new AddItemResponse(null, List.of(), raw));

    assertThatThrownBy(() -> service.copy(1L, "10", 2L))
        .isInstanceOf(BusinessException.class)
        .satisfies(
            e -> {
              BusinessException be = (BusinessException) e;
              assertThat(be.getErrorCode()).isEqualTo(ErrorCode.WEIDIAN_API_FAILED);
              assertThat(be.getMessage()).isEqualTo(WeidianItemCopyService.ITEM_ID_MISSING);
            });
    verify(weidian, never()).saveItemDetail(anyLong(), any());
    assertThat(logs.list)
        .anySatisfy(
            event -> {
              assertThat(event.getLevel()).isEqualTo(Level.WARN);
              assertThat(event.getFormattedMessage())
                  .isEqualTo(
                      "Weidian vdian.item.add returned success without a recognised item id"
                          + " in shop 2; result fields=[add_sku_ids, new_goods]");
            });
    assertThat(logs.list)
        .allSatisfy(
            event -> assertThat(event.getFormattedMessage()).doesNotContain("SECRET-VALUE-42"));
  }

  @Test
  void shouldLogInnerResultTypeOnly_whenAddResultNestsScalar() throws Exception {
    when(weidian.item(anyLong(), any()))
        .thenReturn(new ItemResponse("10", "Name", null, new BigDecimal("3.5"), 2, "1", null));
    when(weidian.itemDetail(anyLong(), any())).thenReturn(new ItemDetailResponse(List.of(), null));
    JsonNode raw = json.readTree("{\"result\":12345}");
    when(weidian.addItem(eq(2L), any())).thenReturn(new AddItemResponse(null, List.of(), raw));

    assertThatThrownBy(() -> service.copy(1L, "10", 2L)).isInstanceOf(BusinessException.class);

    assertThat(logs.list)
        .anySatisfy(
            event -> {
              assertThat(event.getLevel()).isEqualTo(Level.WARN);
              assertThat(event.getFormattedMessage())
                  .isEqualTo(
                      "Weidian vdian.item.add returned success without a recognised item id"
                          + " in shop 2; result fields=[result], inner result type=NUMBER");
            });
    assertThat(logs.list)
        .allSatisfy(event -> assertThat(event.getFormattedMessage()).doesNotContain("12345"));
  }

  @Test
  void shouldLogJsonTypeOnly_whenAddResultIsNotAnObject() throws Exception {
    when(weidian.item(anyLong(), any()))
        .thenReturn(new ItemResponse("10", "Name", null, new BigDecimal("3.5"), 2, "1", null));
    when(weidian.itemDetail(anyLong(), any())).thenReturn(new ItemDetailResponse(List.of(), null));
    JsonNode raw = json.readTree("\"SECRET-VALUE-42\"");
    when(weidian.addItem(eq(2L), any())).thenReturn(new AddItemResponse(null, List.of(), raw));

    assertThatThrownBy(() -> service.copy(1L, "10", 2L)).isInstanceOf(BusinessException.class);

    assertThat(logs.list)
        .anySatisfy(
            event -> {
              assertThat(event.getLevel()).isEqualTo(Level.WARN);
              assertThat(event.getFormattedMessage())
                  .isEqualTo(
                      "Weidian vdian.item.add returned success without a recognised item id"
                          + " in shop 2; result type=STRING");
            });
    assertThat(logs.list)
        .allSatisfy(
            event -> assertThat(event.getFormattedMessage()).doesNotContain("SECRET-VALUE-42"));
  }
}
