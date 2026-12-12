package com.tcrm.admin.integration.service;

import com.tcrm.admin.integration.api.WeidianBusinessApi;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import java.util.Set;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/** Executes the supported documented Weidian business APIs without adding business workflows. */
@Service
public class WeidianBusinessApiClient implements WeidianBusinessApi {
  /** Weidian-side outages that affect every call of the shop, not one order or item. */
  private static final Set<Integer> UNAVAILABLE_STATUS_CODES =
      Set.of(10000, 10001, 10002, 10004, 10005);

  /** Weidian's per-IP and per-user request frequency limits (doc 146, codes 10004 and 10005). */
  private static final Set<Integer> RATE_LIMIT_STATUS_CODES = Set.of(10004, 10005);

  /** The shop's authorization or token is unusable until it is authorized again. */
  private static final Set<Integer> AUTH_STATUS_CODES = Set.of(10013, 10016, 10021, 10023, 10026);

  private final WeidianClient client;
  private final WeidianBusinessApiParser parser;

  public WeidianBusinessApiClient(WeidianClient client, WeidianBusinessApiParser parser) {
    this.client = client;
    this.parser = parser;
  }

  @Override
  public OrderListResponse orderList(long shopId, OrderListRequest request) {
    return parser.orderList(call(shopId, "vdian.order.list.get", "1.6", request));
  }

  @Override
  public OrderDetailResponse orderDetail(long shopId, OrderDetailRequest request) {
    return parser.orderDetail(call(shopId, "vdian.order.get", "2.0", request));
  }

  @Override
  public RefundListResponse refundList(long shopId, RefundListRequest request) {
    return parser.refundList(call(shopId, "open.SellerQueryRefundList", "2.0", request));
  }

  @Override
  public RefundDetailResponse refundDetail(long shopId, RefundDetailRequest request) {
    return parser.refundDetail(call(shopId, "open.sellerQueryRefundDetail", "2.0", request));
  }

  @Override
  public TradeDetailResponse tradeDetail(long shopId, TradeDetailRequest request) {
    return parser.tradeDetail(call(shopId, "shop.order.trade.detail", "1.0", request));
  }

  @Override
  public ItemListResponse itemList(long shopId, ItemListRequest request) {
    return parser.itemList(call(shopId, "vdian.item.list.get", "1.1", request));
  }

  @Override
  public ItemResponse item(long shopId, ItemRequest request) {
    return parser.item(call(shopId, "vdian.item.get", "1.1", request));
  }

  @Override
  public ItemResponse itemForSync(long shopId, ItemRequest request) {
    return parser.item(syncCall(shopId, "vdian.item.get", "1.1", request));
  }

  @Override
  public ItemDetailResponse itemDetail(long shopId, ItemDetailRequest request) {
    return parser.itemDetail(call(shopId, "vdian.item.getItemDetail", "1.0", request));
  }

  @Override
  public CategoryListResponse categoryList(long shopId, CategoryListRequest request) {
    return parser.categoryList(call(shopId, "weidian.cate.get.list", "1.0", request));
  }

  @Override
  public AddItemResponse addItem(long shopId, AddItemRequest request) {
    return parser.addItem(call(shopId, "vdian.item.add", "1.5", request));
  }

  @Override
  public SaveItemDetailResponse saveItemDetail(long shopId, SaveItemDetailRequest request) {
    return parser.saveItemDetail(call(shopId, "vdian.item.saveItemDetail", "1.0", request));
  }

  @Override
  public ItemOperationResponse itemOnSale(long shopId, ItemOnSaleRequest request) {
    return parser.itemOperation(call(shopId, "weidian.item.onSale", "1.0", request));
  }

  @Override
  public ItemOperationResponse deleteItem(long shopId, DeleteItemRequest request) {
    return parser.itemOperation(call(shopId, "vdian.item.delete", "1.0", request));
  }

  @Override
  public UpdateItemResponse updateItem(long shopId, UpdateItemRequest request) {
    return parser.updateItem(syncCall(shopId, "vdian.item.update", "1.5", request));
  }

  @Override
  public ItemOperationResponse updateItemStock(long shopId, ItemStockUpdateRequest request) {
    return parser.itemOperation(stockCall(shopId, "vdian.item.stock.update", "1.0", request));
  }

  @Override
  public ItemOperationResponse addItemSku(long shopId, AddItemSkuRequest request) {
    return parser.itemOperation(syncCall(shopId, "vdian.item.sku.add", "1.1", request));
  }

  @Override
  public ItemOperationResponse deleteItemSku(long shopId, DeleteItemSkuRequest request) {
    return parser.itemOperation(syncCall(shopId, "vdian.item.sku.delete", "1.1", request));
  }

  private JsonNode call(long shopId, String method, String version, Object request) {
    try {
      return client.call(shopId, method, version, request);
    } catch (WeidianApiException error) {
      throw shopWide(error);
    }
  }

  /**
   * Calls a method for the source-product sync (task 166): the read used by the sync probe and the
   * three writes that always answer with a result.
   *
   * <p>Unlike {@link #call}, this keeps Weidian's own failure types so the sync worker can decide
   * between a backoff retry and a failed detail (ADR-041 §4), and marks a frequency-limit error
   * retryable even after the client's own retries are used up.
   */
  private JsonNode syncCall(long shopId, String method, String version, Object request) {
    try {
      return client.call(shopId, method, version, request);
    } catch (WeidianApiException error) {
      if (RATE_LIMIT_STATUS_CODES.contains(error.statusCode())) {
        throw new WeidianApiException(error.statusCode(), error.getMessage(), true);
      }
      throw error;
    }
  }

  /**
   * vdian.item.stock.update may answer with a success envelope but no {@code result} (doc 108's
   * response example has none). The other sync writes always carry one (docs 232, 43, 132), so a
   * missing result there stays a failure.
   */
  private JsonNode stockCall(long shopId, String method, String version, Object request) {
    try {
      return syncCall(shopId, method, version, request);
    } catch (WeidianApiException error) {
      if (error.statusCode() == WeidianApiException.MISSING_RESULT) {
        return null;
      }
      throw error;
    }
  }

  /**
   * Converts failures that concern the whole shop into the shared business vocabulary (task 145
   * review): a caller such as order sync must fail the shop instead of skipping every order of the
   * run and notifying once per order. Order- or item-specific Weidian errors keep their type, so
   * the caller can still skip only the affected record. A response that succeeded without a {@code
   * result} ({@link WeidianApiException#MISSING_RESULT}) is such a per-call failure.
   */
  private static RuntimeException shopWide(WeidianApiException error) {
    int code = error.statusCode();
    if (code == WeidianApiException.NO_USABLE_RESPONSE || UNAVAILABLE_STATUS_CODES.contains(code)) {
      return new BusinessException(ErrorCode.WEIDIAN_API_FAILED);
    }
    if (AUTH_STATUS_CODES.contains(code)) {
      return new BusinessException(ErrorCode.WEIDIAN_SHOP_NOT_AUTHORIZED);
    }
    return error;
  }
}
