package com.tcrm.admin.integration.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import tools.jackson.databind.JsonNode;

/**
 * Typed definitions for the Weidian business APIs used by later order and product tasks.
 *
 * <p>Every response's {@code raw} node is the envelope's {@code result} node (the business object,
 * with the {@code status} envelope already removed), never the full HTTP envelope.
 */
public interface WeidianBusinessApi {
  OrderListResponse orderList(long shopId, OrderListRequest request);

  OrderDetailResponse orderDetail(long shopId, OrderDetailRequest request);

  RefundListResponse refundList(long shopId, RefundListRequest request);

  RefundDetailResponse refundDetail(long shopId, RefundDetailRequest request);

  TradeDetailResponse tradeDetail(long shopId, TradeDetailRequest request);

  ItemListResponse itemList(long shopId, ItemListRequest request);

  ItemResponse item(long shopId, ItemRequest request);

  /**
   * vdian.item.get 1.1 for the source-product sync (task 166). Same request and response as {@link
   * #item}, but keeps Weidian's own failure types so the sync caller can tell a frequency-limit
   * error (marked retryable) from a failed detail (ADR-041 §4). {@link #item} keeps converting
   * shop-wide outages into the shared business vocabulary for order sync and copy.
   */
  ItemResponse itemForSync(long shopId, ItemRequest request);

  ItemDetailResponse itemDetail(long shopId, ItemDetailRequest request);

  CategoryListResponse categoryList(long shopId, CategoryListRequest request);

  AddItemResponse addItem(long shopId, AddItemRequest request);

  SaveItemDetailResponse saveItemDetail(long shopId, SaveItemDetailRequest request);

  /**
   * vdian.item.onSale 1.0 (doc 52): takes an item on or off sale without touching any other field.
   * The success response carries an empty string as {@code result}.
   */
  ItemOperationResponse itemOnSale(long shopId, ItemOnSaleRequest request);

  ItemOperationResponse deleteItem(long shopId, DeleteItemRequest request);

  UpdateItemResponse updateItem(long shopId, UpdateItemRequest request);

  ItemOperationResponse updateItemStock(long shopId, ItemStockUpdateRequest request);

  ItemOperationResponse addItemSku(long shopId, AddItemSkuRequest request);

  ItemOperationResponse deleteItemSku(long shopId, DeleteItemSkuRequest request);

  record OrderListRequest(
      @JsonProperty("page_num") Integer pageNum,
      @JsonProperty("use_has_more") Boolean useHasMore,
      @JsonProperty("after_key") String afterKey,
      @JsonProperty("order_type") String orderType,
      @JsonProperty("page_size") Integer pageSize,
      @JsonProperty("update_end") String updateEnd,
      @JsonProperty("add_start") String addStart,
      @JsonProperty("add_end") String addEnd,
      @JsonProperty("update_start") String updateStart,
      @JsonProperty("group_type") String groupType,
      @JsonProperty("order_biz_type") Integer orderBizType) {}

  record OrderDetailRequest(@JsonProperty("order_id") Long orderId) {}

  record RefundListRequest(
      @JsonProperty("refundStage") Integer refundStage,
      @JsonProperty("addTimeStart") String addTimeStart,
      @JsonProperty("addTimeEnd") String addTimeEnd,
      @JsonProperty("updateTimeStart") String updateTimeStart,
      @JsonProperty("updateTimeEnd") String updateTimeEnd,
      @JsonProperty("pageNum") Integer pageNum,
      @JsonProperty("pageSize") Integer pageSize,
      @JsonProperty("orderIdList") List<Long> orderIdList,
      @JsonProperty("statusList") List<Integer> statusList,
      @JsonProperty("fromRefundNo") Long fromRefundNo) {}

  record RefundDetailRequest(@JsonProperty("refundNo") Long refundNo) {}

  /**
   * shop.order.trade.detail 1.0 (settlement detail, task 76). {@code startTime}/{@code endTime} are
   * epoch milliseconds and the window must span at most about 89 days (task 75: a full three
   * calendar months is rejected); {@code pageSize} is at most 100.
   */
  record TradeDetailRequest(
      @JsonProperty("pageNo") Integer pageNo,
      @JsonProperty("pageSize") Integer pageSize,
      @JsonProperty("startTime") Long startTime,
      @JsonProperty("endTime") Long endTime,
      @JsonProperty("queryType") String queryType) {}

  record ItemListRequest(
      @JsonProperty("update_end") String updateEnd,
      @JsonProperty("page_num") String pageNum,
      @JsonProperty("update_start") String updateStart,
      @JsonProperty("status") Integer status,
      @JsonProperty("orderby") String orderby,
      @JsonProperty("page_size") String pageSize) {}

  record ItemRequest(
      @JsonProperty("itemid") String itemId,
      @JsonProperty("barcode") String barcode,
      @JsonProperty("merchantcode") String merchantCode) {
    public ItemRequest {
      if (blank(itemId) && blank(barcode) && blank(merchantCode)) {
        throw new IllegalArgumentException("one of itemid, barcode, or merchantcode is required");
      }
    }
  }

  record ItemDetailRequest(@JsonProperty("item_id") Long itemId) {}

  record CategoryListRequest(@JsonProperty("showNoCate") Integer showNoCate) {}

  record AddItemRequest(
      @JsonProperty("attrList") List<AttributeGroup> attributes,
      @JsonProperty("createTempAttr") Boolean createTempAttr,
      @JsonProperty("cateIds") String categoryIds,
      @JsonProperty("stock") Integer stock,
      @JsonProperty("crossedPrice") BigDecimal crossedPrice,
      @JsonProperty("price") BigDecimal price,
      @JsonProperty("weight") String weight,
      @JsonProperty("minPrice") BigDecimal minPrice,
      @JsonProperty("maxPrice") BigDecimal maxPrice,
      @JsonProperty("costPrice") BigDecimal costPrice,
      @JsonProperty("expressFeeTemplateId") Long expressFeeTemplateId,
      @JsonProperty("deliveryTime") DeliveryTime deliveryTime,
      @JsonProperty("freeDelivery") Boolean freeDelivery,
      @JsonProperty("remoteFreeDelivery") Boolean remoteFreeDelivery,
      @JsonProperty("imgs") List<ItemImage> images,
      @JsonProperty("itemComment") String itemComment,
      @JsonProperty("itemDeliveryList") List<Integer> deliveryTypes,
      @JsonProperty("itemDetails") List<ItemDetailBlock> details,
      @JsonProperty("itemName") String itemName,
      @JsonProperty("status") Integer status,
      @JsonProperty("merchantCode") String merchantCode,
      @JsonProperty("pluCode") String pluCode,
      @JsonProperty("shopPropertyDOS") List<ShopProperty> shopProperties,
      @JsonProperty("skus") List<ItemSku> skus) {}

  record AttributeGroup(
      @JsonProperty("attrTitle") String title,
      @JsonProperty("attrValues") List<AttributeValue> values) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  record AttributeValue(
      @JsonProperty("attrId") Long id,
      @JsonProperty("attrValue") String value,
      @JsonProperty("img") String image) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  record DeliveryTime(
      @JsonProperty("deliveryAtAfterPayBefore") Integer deliveryAtAfterPayBefore,
      @JsonProperty("deliveryTimeType") Integer deliveryTimeType,
      @JsonProperty("payBefore") Integer payBefore,
      @JsonProperty("afterPayDeliveryAt") Integer afterPayDeliveryAt) {}

  record ItemImage(@JsonProperty("title") String title, @JsonProperty("url") String url) {}

  record ItemDetailBlock(
      @JsonProperty("type") Integer type,
      @JsonProperty("text") String text,
      @JsonProperty("url") String url,
      @JsonProperty("data") String data,
      JsonNode raw) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  record ShopProperty(
      @JsonProperty("propertyId") Long propertyId,
      @JsonProperty("propertyValues") List<ShopPropertyValue> propertyValues) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  record ShopPropertyValue(
      @JsonProperty("propertyValueId") Long propertyValueId,
      @JsonProperty("selected") Integer selected) {}

  record ItemSku(
      @JsonProperty("attrIds") List<Long> attributeIds,
      @JsonProperty("costPrice") BigDecimal costPrice,
      @JsonProperty("merchantCode") String merchantCode,
      @JsonProperty("price") BigDecimal price,
      @JsonProperty("minPrice") BigDecimal minPrice,
      @JsonProperty("maxPrice") BigDecimal maxPrice,
      @JsonProperty("stock") Integer stock) {}

  record SaveItemDetailRequest(
      @JsonProperty("item_detail") List<SaveItemDetailBlock> itemDetails) {}

  record SaveItemDetailBlock(
      @JsonProperty("type") Integer type,
      @JsonProperty("url") String url,
      @JsonProperty("video_type") String videoType,
      @JsonProperty("text") String text,
      @JsonProperty("faceurl") String faceUrl,
      @JsonProperty("pos") Integer position) {}

  /**
   * vdian.item.onSale 1.0 request (doc 52). {@code opt} is {@code "1"} to put the item on sale or
   * {@code "2"} to take it off sale; Weidian rejects any other value with 10007 (verified against
   * the test shop on 2026-12-17, issue #370).
   */
  record ItemOnSaleRequest(
      @JsonProperty("itemid") String itemId, @JsonProperty("opt") String option) {
    public static final String ON_SALE = "1";
    public static final String OFF_SALE = "2";

    public ItemOnSaleRequest {
      if (blank(itemId)) {
        throw new IllegalArgumentException("itemid is required");
      }
      if (!ON_SALE.equals(option) && !OFF_SALE.equals(option)) {
        throw new IllegalArgumentException("opt must be \"1\" (on sale) or \"2\" (off sale)");
      }
    }
  }

  record DeleteItemRequest(@JsonProperty("itemid") String itemId) {}

  /**
   * vdian.item.update 1.5 (doc 232). The caller always sends the four required fields ({@code
   * itemId}, {@code itemName}, {@code imgs}, {@code itemDeliveryList}) and an explicit {@code
   * status}; null components are omitted from the JSON so Weidian keeps fields that were not read.
   * For an item with SKUs every current SKU is sent with {@code skuId}, {@code price}, {@code
   * stock} and {@code attrIds}. The shop-property parameter is named {@code shopPropertyDOS} as in
   * the parameter table (ADR-041 §9, doc 232's example says {@code shopProperties}).
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  record UpdateItemRequest(
      @JsonProperty("itemId") Long itemId,
      @JsonProperty("itemName") String itemName,
      @JsonProperty("price") String price,
      @JsonProperty("weight") String weight,
      @JsonProperty("status") Integer status,
      @JsonProperty("cateIds") String categoryIds,
      @JsonProperty("crossedPrice") String crossedPrice,
      @JsonProperty("costPrice") BigDecimal costPrice,
      @JsonProperty("minPrice") BigDecimal minPrice,
      @JsonProperty("maxPrice") BigDecimal maxPrice,
      @JsonProperty("merchantCode") String merchantCode,
      @JsonProperty("pluCode") String pluCode,
      @JsonProperty("itemComment") String itemComment,
      @JsonProperty("freeDelivery") Boolean freeDelivery,
      @JsonProperty("remoteFreeDelivery") Boolean remoteFreeDelivery,
      @JsonProperty("expressFeeTemplateId") Long expressFeeTemplateId,
      @JsonProperty("imgs") List<ItemImage> images,
      @JsonProperty("itemDeliveryList") List<Integer> deliveryTypes,
      @JsonProperty("deliveryTime") DeliveryTime deliveryTime,
      @JsonProperty("changeTempAttr") Boolean changeTempAttr,
      @JsonProperty("attrList") List<AttributeGroup> attributes,
      @JsonProperty("skus") List<UpdateItemSku> skus,
      @JsonProperty("shopPropertyDOS") List<ShopProperty> shopProperties,
      @JsonProperty("tmpDetailId") String temporaryDetailId) {}

  /** One SKU of {@code vdian.item.update}; price and stock are numbers here (doc 232). */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  record UpdateItemSku(
      @JsonProperty("skuId") Long skuId,
      @JsonProperty("price") BigDecimal price,
      @JsonProperty("stock") Integer stock,
      @JsonProperty("attrIds") List<Long> attributeIds,
      @JsonProperty("img") String image,
      @JsonProperty("costPrice") BigDecimal costPrice,
      @JsonProperty("merchantCode") String merchantCode) {}

  /** vdian.item.stock.update 1.0 (doc 108): at most 20 items per call, {@code type=set}. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  record ItemStockUpdateRequest(
      @JsonProperty("type") String type, @JsonProperty("items") List<ItemStockUpdate> items) {}

  /**
   * One item of {@code vdian.item.stock.update}; {@code item_sku_id} is omitted for no-SKU items.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  record ItemStockUpdate(
      @JsonProperty("item_id") String itemId,
      @JsonProperty("item_sku_id") String skuId,
      @JsonProperty("stock") Integer stock) {}

  /**
   * vdian.item.sku.add 1.1 (doc 43). Attribute ids and the SKU's {@code attr_ids} must be the
   * target item's own; the doc does not support adding multi-level (more than one attribute) SKUs.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  record AddItemSkuRequest(
      @JsonProperty("itemid") String itemId,
      @JsonProperty("attr_list") List<SkuAttribute> attributes,
      @JsonProperty("skus") List<AddItemSku> skus) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  record SkuAttribute(
      @JsonProperty("attr_title") String title,
      @JsonProperty("attr_values") List<SkuAttributeValue> values) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  record SkuAttributeValue(
      @JsonProperty("attr_value") String value,
      @JsonProperty("attr_id") Long attributeId,
      @JsonProperty("img") String image) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  record AddItemSku(
      @JsonProperty("title") String title,
      @JsonProperty("price") String price,
      @JsonProperty("stock") String stock,
      @JsonProperty("attr_ids") List<Long> attributeIds,
      @JsonProperty("img") String image,
      @JsonProperty("sku_merchant_code") String merchantCode) {}

  /** vdian.item.sku.delete 1.1 (doc 132). */
  record DeleteItemSkuRequest(
      @JsonProperty("itemid") String itemId, @JsonProperty("skus") List<String> skuIds) {}

  record OrderListResponse(
      @JsonProperty("order_num") Integer orderNum,
      @JsonProperty("total_num") Integer totalNum,
      @JsonProperty("orders") List<OrderListItem> orders,
      @JsonProperty("has_more") Boolean hasMore,
      @JsonProperty("after_key") String nextAfterKey,
      JsonNode raw) {}

  record OrderListItem(
      @JsonProperty("order_id") String orderId,
      @JsonProperty("total") BigDecimal total,
      @JsonProperty("status") String status,
      @JsonProperty("time") Instant createdAt,
      @JsonProperty("update_time") Instant updatedAt,
      JsonNode raw) {}

  record OrderDetailResponse(
      @JsonProperty("order_id") String orderId,
      @JsonProperty("status") String status,
      @JsonProperty("status_desc") String statusDescription,
      @JsonProperty("total") BigDecimal total,
      @JsonProperty("item_price") BigDecimal itemPrice,
      @JsonProperty("add_time") Instant createdAt,
      @JsonProperty("pay_time") Instant paidAt,
      @JsonProperty("items") List<OrderLine> items,
      JsonNode raw) {}

  record OrderLine(
      @JsonProperty("item_id") String itemId,
      @JsonProperty("item_name") String itemName,
      @JsonProperty("price") BigDecimal price,
      @JsonProperty("total_price") BigDecimal totalPrice,
      @JsonProperty("count") BigDecimal quantity,
      JsonNode raw) {}

  record RefundListResponse(
      @JsonProperty("list") List<RefundListItem> list,
      @JsonProperty("totalNum") Integer totalNum,
      JsonNode raw) {}

  record RefundListItem(
      @JsonProperty("refund_no") String refundNo,
      @JsonProperty("orderID") String orderId,
      @JsonProperty("refund_fee") BigDecimal refundFee,
      @JsonProperty("add_time") Instant createdAt,
      JsonNode raw) {}

  record RefundDetailResponse(
      @JsonProperty("addTime") Instant createdAt,
      @JsonProperty("finishTime") Instant finishedAt,
      @JsonProperty("refundNo") String refundNo,
      @JsonProperty("orderId") String orderId,
      @JsonProperty("refundFee") BigDecimal refundFeeFen,
      JsonNode raw) {}

  /** shop.order.trade.detail result: {@code result.list} rows plus {@code result.total}. */
  record TradeDetailResponse(List<TradeDetailItem> list, Integer total, JsonNode raw) {}

  /**
   * One settlement flow row. {@code amount} is the raw value exactly as returned (no unit
   * conversion); {@code tradeTime} is epoch milliseconds. The open-platform doc records no flow id,
   * so deduplication happens on a fingerprint of these fields (task 76 §3.2).
   */
  record TradeDetailItem(
      @JsonProperty("orderId") String orderId,
      @JsonProperty("refundId") String refundId,
      @JsonProperty("tradeType") String tradeType,
      @JsonProperty("tradeSubType") String tradeSubType,
      @JsonProperty("amount") BigDecimal amount,
      @JsonProperty("tradeTime") Instant tradeTime,
      @JsonProperty("remark") String remark,
      JsonNode raw) {}

  record ItemListResponse(
      @JsonProperty("items") List<ItemSummary> items,
      @JsonProperty("item_num") Integer itemNum,
      @JsonProperty("total_num") Integer totalNum,
      JsonNode raw) {}

  record ItemSummary(
      @JsonProperty("itemid") String itemId,
      @JsonProperty("item_name") String itemName,
      @JsonProperty("seller_id") String sellerId,
      @JsonProperty("price") BigDecimal price,
      @JsonProperty("stock") Integer stock,
      @JsonProperty("status") Integer status,
      @JsonProperty("add_time") Instant createdAt,
      @JsonProperty("update_time") Instant updatedAt,
      JsonNode raw) {}

  record ItemResponse(
      @JsonProperty("itemid") String itemId,
      @JsonProperty("item_name") String itemName,
      @JsonProperty("seller_id") String sellerId,
      @JsonProperty("price") BigDecimal price,
      @JsonProperty("stock") Integer stock,
      @JsonProperty("status") String status,
      JsonNode raw) {}

  record ItemDetailResponse(
      @JsonProperty("detail_content") List<ItemDetailResponseBlock> detailContent, JsonNode raw) {}

  record ItemDetailResponseBlock(
      @JsonProperty("type") Integer type,
      @JsonProperty("url") String url,
      @JsonProperty("text") String text,
      @JsonProperty("pos") Integer position,
      @JsonProperty("faceurl") String faceUrl,
      @JsonProperty("video_type") String videoType,
      JsonNode raw) {}

  record CategoryListResponse(List<Category> categories, JsonNode raw) {}

  record Category(
      @JsonProperty("cate_id") String categoryId,
      @JsonProperty("cate_name") String categoryName,
      @JsonProperty("cate_item_num") Integer itemCount,
      @JsonProperty("sort_num") Integer sortNumber,
      JsonNode raw) {}

  record AddItemResponse(
      @JsonProperty("item_id") Long itemId,
      @JsonProperty("add_sku_ids") List<Long> addSkuIds,
      JsonNode raw) {}

  record SaveItemDetailResponse(
      @JsonProperty("tmp_detail_id") String temporaryDetailId, JsonNode raw) {}

  record ItemOperationResponse(JsonNode result, JsonNode raw) {}

  /**
   * vdian.item.update result: the item's public URL, its numeric status and the undocumented
   * validation block left in {@code raw}.
   */
  record UpdateItemResponse(
      @JsonProperty("url") String url, @JsonProperty("status") Integer status, JsonNode raw) {}

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }
}
