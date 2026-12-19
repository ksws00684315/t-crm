package com.tcrm.admin.product.api;

import com.tcrm.admin.shared.BusinessException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

/**
 * Reads one Weidian item and pushes its synchronised fields back (task 166 / ADR-041 §4).
 *
 * <p>Implemented in the {@code integration} module so {@code product} never sees Weidian's raw
 * JSON: {@link RemoteItem} carries typed values, and the data needed to echo the item's other
 * fields back to Weidian stays inside {@code integration} behind {@link WeidianItemCarryOver}. The
 * one exception is the raw {@code attrList} array needed in the baseline (task 180); it is returned
 * as a self-contained JSON string so a later read can reuse the attribute ids. Each method makes
 * exactly one Weidian call.
 *
 * <p>Weidian's own failures are not swallowed: item-specific errors keep their status code and
 * retryable flag, a frequency-limit error is marked retryable on the read as well as on the writes,
 * and transport failures keep their type. The caller decides whether to retry or record a failure.
 */
public interface WeidianItemSyncApi {
  /**
   * Operator-facing reason when a read cannot resolve the model attributes (attrList or the SKU
   * attribute ids). Covers the first-access case without a stored baseline and every write that
   * would otherwise carry the model list without usable attribute definitions.
   */
  String ATTRIBUTE_READ_ANOMALY =
      "微店当前未返回商品属性定义（attrList），无法读取型号属性。请先在微店后台新增或重新保存型号使属性定义恢复，再点「从微店刷新」；也可稍后重试。";

  /**
   * Operator-facing reason when the read omits the {@code skus} field but shows evidence of models
   * (a non-empty {@code attrList}, a price range or a malformed {@code skus} field), so it cannot
   * be treated as a model-less item (ADR-041 §6).
   */
  String SKUS_READ_ANOMALY = "微店本次未返回商品型号列表（skus），无法确认商品是否带型号。请稍后重试或点「从微店刷新」核对后再操作。";

  /**
   * Calls {@code vdian.item.get} 1.1 once and returns the item's synchronised fields.
   *
   * <p>Empty when Weidian explicitly reports that the item does not exist or does not belong to the
   * shop. {@link RemoteItem#sellerConfirmed()} is false when Weidian returned a {@code seller_id}
   * other than the shop's Weidian id (Weidian answers {@code item.get} for other sellers' items,
   * task 137); such a snapshot must not be written back. Weidian API and transport failures are
   * rethrown unchanged.
   */
  default Optional<RemoteItem> probe(long shopId, String weidianItemId) {
    return probe(shopId, weidianItemId, null);
  }

  /**
   * Same read, carrying the last known raw {@code attrList} array (JSON) for this item. When
   * Weidian omits {@code attrList} (observed after a successful {@code sku.delete}), the
   * integration parser inserts the known array into the raw result before parsing, so SKU attribute
   * ids still resolve and {@link #addSku} can reuse them. A response that returns {@code attrList}
   * always wins; a null or blank known value leaves the response unchanged (first read without
   * attrList still fails as before).
   */
  Optional<RemoteItem> probe(long shopId, String weidianItemId, String knownAttrListJson);

  /**
   * Calls {@code vdian.item.update} 1.5 once, using {@code current} as the base and replacing only
   * the synchronised fields with {@code values}.
   *
   * <p>The request always carries {@code itemId}, {@code itemName}, {@code imgs} and {@code
   * itemDeliveryList}, and always sends {@code status} explicitly. Every field read from Weidian
   * (weight, crossed price, cost price, min/max price, merchant code, PLU code, share text, free
   * delivery, remote free delivery, delivery time, freight template, categories, attributes, shop
   * properties) is passed back unchanged; a field that could not be read is omitted. For an item
   * with SKUs the request carries every current SKU with {@code skuId}, {@code price}, {@code
   * stock} and {@code attrIds}; SKUs absent from {@link ItemValues#skus()} keep their read price
   * and stock.
   *
   * @throws BusinessException when {@code current} does not belong to the shop or when Weidian did
   *     not return the item's delivery methods (one of the four required fields)
   * @throws IllegalArgumentException when {@code values} has a blank name or no images, when a
   *     {@link SkuValue} has no id or repeats one, when a {@link SkuValue} names a SKU the item
   *     does not have, or when {@code current} did not come from {@link #probe}
   */
  void update(RemoteItem current, ItemValues values);

  /**
   * Calls {@code weidian.item.onSale} 1.0 once to put the item on or take it off sale without
   * changing any other field (issue #370). It works for items with models even when {@code
   * attrList} or the SKU list cannot be read, so it is the only write of a status-only sync.
   *
   * @throws BusinessException when {@code current} does not belong to the shop
   */
  void updateOnSale(RemoteItem current, boolean onSale);

  /** Returns the ordered detail, or empty if Weidian did not return a usable list. */
  Optional<List<DetailContent>> readDetail(RemoteItem current);

  /** Saves the supplied detail and attaches it to this specific target item. */
  void updateWithDetail(RemoteItem current, ItemValues values, List<DetailContent> detail);

  record DetailContent(
      Integer type, String url, String videoType, String text, String faceUrl, Integer position) {}

  /**
   * Calls {@code vdian.item.stock.update} 1.0 once with {@code type=set} for one item. Use it for
   * items without SKUs: {@code vdian.item.update} has no item-level stock field.
   *
   * @throws IllegalArgumentException when {@code stock} is negative
   */
  void updateStock(long shopId, String weidianItemId, int stock);

  /**
   * True when a failure of one of the calls above may succeed on a later attempt: a Weidian status
   * the caller may retry, a transport failure, or a frequency limit that outlasted the client's own
   * retries. The sync worker backs off on these and records the others as a failed detail (ADR-041
   * §4 step 3). Implemented where the Weidian failure types are visible, so {@code product} never
   * depends on {@code integration}.
   */
  default boolean retryable(RuntimeException failure) {
    return false;
  }

  /**
   * Calls {@code vdian.item.sku.add} 1.1 once. The attribute ids are looked up on {@code current}
   * (this target item), never taken from the source item.
   *
   * @throws BusinessException when {@code current} does not belong to the shop or when an attribute
   *     name/value of the new SKU is not present on this item
   * @throws IllegalArgumentException when {@code sku} has no attributes or a negative price/stock
   */
  void addSku(RemoteItem current, SkuAddition sku);

  /**
   * Calls {@code vdian.item.sku.delete} 1.1 once for one SKU of the item.
   *
   * @throws IllegalArgumentException when {@code skuId} is null
   */
  void deleteSku(long shopId, String weidianItemId, Long skuId);

  /**
   * One Weidian item as read for synchronisation.
   *
   * @param shopId CRM shop the item was read with; {@link #update} and {@link #addSku} use it for
   *     the write call
   * @param itemId Weidian item id, never null
   * @param name item name; null only when Weidian did not return one
   * @param price item-level price; null when Weidian returned none (a multi-SKU item keeps its
   *     prices on the SKUs)
   * @param images image addresses in Weidian's order, http addresses upgraded to https (task 131)
   * @param onSale true when the read status is {@code onsale}, false for another status, null when
   *     the status was not readable
   * @param stock item-level stock; null when not readable (SKU items keep stock on the SKUs)
   * @param skus every SKU Weidian returned, in Weidian's order; empty when the item has no SKUs,
   *     null when Weidian did not return the SKU list (absent or not an array), so a caller must
   *     not treat null as "no SKUs" (ADR-041 §9 row 3)
   * @param sellerConfirmed true when weidian's {@code seller_id} equals the shop's Weidian id.
   *     Weidian answers {@code item.get} for other sellers' items too (task 137), so a snapshot
   *     without confirmation must not be updated.
   * @param carryOver opaque data for echoing the item's non-synchronised fields back; pass it to
   *     {@link #update} or {@link #addSku} unchanged and never inspect it
   * @param modelsIndicated true when the raw read shows evidence of models even though the SKU list
   *     was not readable: a non-empty {@code attrList}, a price range such as {@code "0.01-1.00"},
   *     or a {@code skus} field that is not an array. Such a read is never a model-less item
   *     (ADR-041 §6, issue #370).
   */
  record RemoteItem(
      long shopId,
      String itemId,
      String name,
      BigDecimal price,
      List<String> images,
      Boolean onSale,
      Integer stock,
      List<RemoteSku> skus,
      boolean sellerConfirmed,
      WeidianItemCarryOver carryOver,
      String attrListJson,
      String categoryPath,
      boolean modelsIndicated) {
    public RemoteItem(
        long shopId,
        String itemId,
        String name,
        BigDecimal price,
        List<String> images,
        Boolean onSale,
        Integer stock,
        List<RemoteSku> skus,
        boolean sellerConfirmed,
        WeidianItemCarryOver carryOver,
        String attrListJson,
        String categoryPath) {
      this(
          shopId,
          itemId,
          name,
          price,
          images,
          onSale,
          stock,
          skus,
          sellerConfirmed,
          carryOver,
          attrListJson,
          categoryPath,
          false);
    }

    public RemoteItem(
        long shopId,
        String itemId,
        String name,
        BigDecimal price,
        List<String> images,
        Boolean onSale,
        Integer stock,
        List<RemoteSku> skus,
        boolean sellerConfirmed,
        WeidianItemCarryOver carryOver,
        String attrListJson) {
      this(
          shopId,
          itemId,
          name,
          price,
          images,
          onSale,
          stock,
          skus,
          sellerConfirmed,
          carryOver,
          attrListJson,
          null,
          false);
    }

    /** Compatibility constructor for callers/tests that do not carry an attrList. */
    public RemoteItem(
        long shopId,
        String itemId,
        String name,
        BigDecimal price,
        List<String> images,
        Boolean onSale,
        Integer stock,
        List<RemoteSku> skus,
        boolean sellerConfirmed,
        WeidianItemCarryOver carryOver) {
      this(
          shopId,
          itemId,
          name,
          price,
          images,
          onSale,
          stock,
          skus,
          sellerConfirmed,
          carryOver,
          null,
          null,
          false);
    }
  }

  /**
   * One SKU of the read item.
   *
   * @param skuId Weidian SKU id, used when updating or deleting this SKU; null when Weidian did not
   *     return one
   * @param attributeIds Weidian attribute value ids of this combination, in Weidian's order
   * @param attributes the combination resolved to attribute names and values, so the caller can
   *     match SKUs without knowing attribute ids
   * @param price SKU price as returned
   * @param stock SKU stock as returned
   */
  record RemoteSku(
      Long skuId,
      List<Long> attributeIds,
      List<ItemAttribute> attributes,
      BigDecimal price,
      Integer stock,
      String imageUrl,
      String merchantCode) {
    public RemoteSku(
        Long skuId,
        List<Long> attributeIds,
        List<ItemAttribute> attributes,
        BigDecimal price,
        Integer stock,
        String imageUrl) {
      this(skuId, attributeIds, attributes, price, stock, imageUrl, null);
    }

    public RemoteSku(
        Long skuId,
        List<Long> attributeIds,
        List<ItemAttribute> attributes,
        BigDecimal price,
        Integer stock) {
      this(skuId, attributeIds, attributes, price, stock, null);
    }
  }

  /**
   * One specification attribute of a SKU combination.
   *
   * @param name attribute title, for example the colour group
   * @param value attribute value inside that group
   */
  record ItemAttribute(String name, String value) {}

  /**
   * The synchronised fields to write: name, images, price, on/off sale and SKU price/stock.
   *
   * @param name new item name; required by Weidian
   * @param images complete image address list, first image first
   * @param price new item-level price; null keeps the read price
   * @param onSale true to put the item on sale, false to take it off; always sent explicitly
   * @param skus SKUs of this item whose price or stock changes. Every listed SKU must exist on the
   *     item; entries may name only the SKUs the system sets, and the request still carries the
   *     item's full current SKU list.
   */
  record ItemValues(
      String name, List<String> images, BigDecimal price, boolean onSale, List<SkuValue> skus) {}

  /**
   * New price and stock for one existing SKU.
   *
   * @param skuId Weidian SKU id, from {@link RemoteSku#skuId()}
   * @param price new price; null keeps the read price
   * @param stock new stock; null keeps the read stock
   */
  record SkuValue(Long skuId, BigDecimal price, Integer stock, String merchantCode) {
    public SkuValue(Long skuId, BigDecimal price, Integer stock) {
      this(skuId, price, stock, null);
    }
  }

  /**
   * One SKU to add to a target item.
   *
   * @param attributes the combination by attribute name and value; the ids are resolved on the
   *     target item
   * @param price new SKU price; required by Weidian
   * @param stock new SKU stock; required by Weidian
   */
  record SkuAddition(
      List<ItemAttribute> attributes, BigDecimal price, Integer stock, String merchantCode) {
    public SkuAddition(List<ItemAttribute> attributes, BigDecimal price, Integer stock) {
      this(attributes, price, stock, null);
    }
  }
}
