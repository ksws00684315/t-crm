package com.tcrm.admin.integration.service;

import com.tcrm.admin.integration.api.WeidianBusinessApi;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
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
  private final Set<String> writeAllowlist;
  private final boolean writeAllowlistConfigured;

  /**
   * {@code crm.weidian.write-allowlist} is a preview/verification guard: empty (the production
   * default) permits every write, while a non-empty list permits writes only to the listed vdian
   * item ids. It never leaves this class, so business callers keep their current behavior.
   */
  public WeidianBusinessApiClient(
      WeidianClient client,
      WeidianBusinessApiParser parser,
      @Value("${crm.weidian.write-allowlist:}") String writeAllowlist) {
    this.client = client;
    this.parser = parser;
    this.writeAllowlistConfigured = writeAllowlist != null && !writeAllowlist.isBlank();
    this.writeAllowlist =
        writeAllowlistConfigured
            ? Arrays.stream(writeAllowlist.split(","))
                .map(String::trim)
                .filter(itemId -> !itemId.isEmpty())
                .collect(Collectors.toUnmodifiableSet())
            : Set.of();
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
    refuseUnlistedWrite("vdian.item.add");
    return parser.addItem(call(shopId, "vdian.item.add", "1.5", request));
  }

  @Override
  public SaveItemDetailResponse saveItemDetail(long shopId, SaveItemDetailRequest request) {
    // The request has no item id, so this write cannot be attributed to an allowlisted item.
    refuseUnlistedWrite("vdian.item.saveItemDetail");
    return parser.saveItemDetail(call(shopId, "vdian.item.saveItemDetail", "1.0", request));
  }

  @Override
  public ItemOperationResponse itemOnSale(long shopId, ItemOnSaleRequest request) {
    requireWritableItem(request == null ? null : request.itemId());
    // The sync flow pushes status alone through this call, so its failures keep the same retry
    // semantics as the other sync writes. Real Weidian success responses omit result entirely
    // (issue #370); older examples show an empty-string result.
    return parser.itemOperation(resultOptionalCall(shopId, "weidian.item.onSale", "1.0", request));
  }

  @Override
  public ItemOperationResponse deleteItem(long shopId, DeleteItemRequest request) {
    requireWritableItem(request == null ? null : request.itemId());
    return parser.itemOperation(call(shopId, "vdian.item.delete", "1.0", request));
  }

  @Override
  public UpdateItemResponse updateItem(long shopId, UpdateItemRequest request) {
    requireWritableItem(
        request == null || request.itemId() == null ? null : Long.toString(request.itemId()));
    return parser.updateItem(syncCall(shopId, "vdian.item.update", "1.5", request));
  }

  @Override
  public ItemOperationResponse updateItemStock(long shopId, ItemStockUpdateRequest request) {
    requireWritableStockItems(request);
    return parser.itemOperation(
        resultOptionalCall(shopId, "vdian.item.stock.update", "1.0", request));
  }

  @Override
  public ItemOperationResponse addItemSku(long shopId, AddItemSkuRequest request) {
    requireWritableItem(request == null ? null : request.itemId());
    return parser.itemOperation(syncCall(shopId, "vdian.item.sku.add", "1.1", request));
  }

  @Override
  public ItemOperationResponse deleteItemSku(long shopId, DeleteItemSkuRequest request) {
    requireWritableItem(request == null ? null : request.itemId());
    return parser.itemOperation(syncCall(shopId, "vdian.item.sku.delete", "1.1", request));
  }

  /**
   * Refuses a write that creates an item or cannot name its target. A configured allowlist only
   * lists existing items, and item creation is never needed for preview verification, so {@code
   * vdian.item.add} and {@code vdian.item.saveItemDetail} (whose request carries no item id) are
   * always refused while the allowlist is configured.
   */
  private void refuseUnlistedWrite(String method) {
    if (!writeAllowlistConfigured) {
      return;
    }
    throw new BusinessException(
        ErrorCode.WEIDIAN_WRITE_NOT_ALLOWED,
        "The Weidian write allowlist does not permit "
            + method
            + " ("
            + writeAllowlist.size()
            + " configured item ids)",
        null);
  }

  /**
   * Refuses a write to an item outside {@code crm.weidian.write-allowlist} before any HTTP call, so
   * the retry wrappers never see it. The message names only the item id and the allowlist size.
   */
  private void requireWritableItem(String itemId) {
    if (!writeAllowlistConfigured || (itemId != null && writeAllowlist.contains(itemId.trim()))) {
      return;
    }
    throw new BusinessException(
        ErrorCode.WEIDIAN_WRITE_NOT_ALLOWED,
        "The Weidian write allowlist does not permit item "
            + (itemId == null ? "-" : itemId)
            + " ("
            + writeAllowlist.size()
            + " configured item ids)",
        null);
  }

  private void requireWritableStockItems(ItemStockUpdateRequest request) {
    if (!writeAllowlistConfigured) {
      return;
    }
    if (request == null || request.items() == null || request.items().isEmpty()) {
      refuseUnlistedWrite("vdian.item.stock.update");
    }
    for (ItemStockUpdate item : request.items()) {
      requireWritableItem(item == null ? null : item.itemId());
    }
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
   * writes of the sync flow.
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
   * response example has none), and weidian.item.onSale omits {@code result} in real responses
   * (issue #370). The other sync writes always carry one (docs 232, 43, 132), so a missing result
   * there stays a failure.
   */
  private JsonNode resultOptionalCall(long shopId, String method, String version, Object request) {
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
