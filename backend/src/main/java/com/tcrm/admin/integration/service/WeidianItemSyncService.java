package com.tcrm.admin.integration.service;

import static com.tcrm.admin.integration.service.WeidianItemFields.attributes;
import static com.tcrm.admin.integration.service.WeidianItemFields.decimal;
import static com.tcrm.admin.integration.service.WeidianItemFields.firstText;
import static com.tcrm.admin.integration.service.WeidianItemFields.httpsUrl;
import static com.tcrm.admin.integration.service.WeidianItemFields.images;
import static com.tcrm.admin.integration.service.WeidianItemFields.intVal;
import static com.tcrm.admin.integration.service.WeidianItemFields.parseLong;
import static com.tcrm.admin.integration.service.WeidianItemFields.skuDetails;
import static com.tcrm.admin.integration.service.WeidianItemFields.text;

import com.tcrm.admin.integration.api.WeidianBusinessApi;
import com.tcrm.admin.integration.api.WeidianBusinessApi.AddItemSku;
import com.tcrm.admin.integration.api.WeidianBusinessApi.AddItemSkuRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.AttributeGroup;
import com.tcrm.admin.integration.api.WeidianBusinessApi.AttributeValue;
import com.tcrm.admin.integration.api.WeidianBusinessApi.DeleteItemSkuRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.DeliveryTime;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemImage;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemOnSaleRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemResponse;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemStockUpdate;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemStockUpdateRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ShopProperty;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ShopPropertyValue;
import com.tcrm.admin.integration.api.WeidianBusinessApi.SkuAttribute;
import com.tcrm.admin.integration.api.WeidianBusinessApi.SkuAttributeValue;
import com.tcrm.admin.integration.api.WeidianBusinessApi.UpdateItemRequest;
import com.tcrm.admin.integration.api.WeidianBusinessApi.UpdateItemSku;
import com.tcrm.admin.integration.service.WeidianItemFields.ParsedSku;
import com.tcrm.admin.product.api.ShopAccessApi;
import com.tcrm.admin.product.api.ShopAccessDTO;
import com.tcrm.admin.product.api.WeidianItemCarryOver;
import com.tcrm.admin.product.api.WeidianItemSyncApi;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Weidian-backed {@link WeidianItemSyncApi} (task 166 / ADR-041 §4). One Weidian call per public
 * method; the read result carries the data needed to echo the item's other fields back in the
 * update, so a sync target costs one read and one update.
 */
@Service
public class WeidianItemSyncService implements WeidianItemSyncApi {
  private static final Logger LOG = LoggerFactory.getLogger(WeidianItemSyncService.class);

  /** Weidian returned another shop's item; writing it would change someone else's item. */
  static final String NOT_OWNED = "微店商品不属于该店铺，不能更新";

  /** A SKU has no id, so the full SKU list required by an update cannot be built. */
  static final String SKU_ID_MISSING = "微店型号缺少 ID，无法更新商品";

  /** A SKU read without attribute ids cannot be echoed safely into an update. */
  static final String SKU_ATTRIBUTES_MISSING = "微店型号缺少 attrIds，无法更新商品";

  /** A SKU attribute id that is not in the item's attrList cannot be trusted in an update. */
  static final String SKU_ATTRIBUTES_UNKNOWN = "微店型号的 attrIds 不在目标商品 attrList 中，无法更新商品";

  /** Without the item's attrList the SKU attribute ids cannot be validated. */
  static final String ATTR_LIST_MISSING = "微店商品缺少 attrList，无法更新型号";

  /** The attribute value of a new SKU is not defined on the target item, so no id exists. */
  static final String ATTRIBUTE_MISSING = "微店商品缺少属性值 ";

  /** Weidian reports this when a delete names a SKU that is already gone. */
  static final int SKU_ALREADY_DELETED = 20070;

  private static final int STATUS_ON_SALE = 1;
  private static final int STATUS_OFF_SALE = 2;

  /** A price range string such as {@code "0.01-1.00"} returned for items with models. */
  private static final java.util.regex.Pattern PRICE_RANGE =
      java.util.regex.Pattern.compile("^\\d+(?:\\.\\d+)?\\s*-\\s*\\d+(?:\\.\\d+)?$");

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final WeidianBusinessApi weidian;
  private final ShopAccessApi shops;

  public WeidianItemSyncService(WeidianBusinessApi weidian, ShopAccessApi shops) {
    this.weidian = weidian;
    this.shops = shops;
  }

  @Override
  public Optional<RemoteItem> probe(long shopId, String weidianItemId, String knownAttrListJson) {
    ItemResponse item;
    try {
      item = weidian.itemForSync(shopId, new ItemRequest(weidianItemId, null, null));
    } catch (WeidianApiException e) {
      if (WeidianItemCopyService.isItemNotFound(e)) {
        return Optional.empty();
      }
      throw e;
    }
    if (item == null || item.itemId() == null) {
      return Optional.empty();
    }
    JsonNode raw = item.raw();
    boolean sellerConfirmed = sellerConfirmed(shopId, item.sellerId());
    // Log the fields actually returned by Weidian, before a known attrList is merged in.
    logRead(shopId, item.itemId(), sellerConfirmed, raw);
    JsonNode effectiveRaw = withKnownAttrList(raw, knownAttrListJson);
    return Optional.of(
        new RemoteItem(
            shopId,
            item.itemId(),
            item.itemName(),
            item.price(),
            imageUrls(effectiveRaw),
            onSale(effectiveRaw),
            item.stock(),
            remoteSkus(effectiveRaw),
            sellerConfirmed,
            new CarryOver(effectiveRaw),
            attrListJson(effectiveRaw),
            WeidianItemCopyService.categoryPath(effectiveRaw),
            modelsIndicated(raw)));
  }

  @Override
  public void updateOnSale(RemoteItem current, boolean onSale) {
    requireOwned(current);
    weidian.itemOnSale(
        current.shopId(),
        new ItemOnSaleRequest(
            requireItemId(current.itemId()),
            onSale ? ItemOnSaleRequest.ON_SALE : ItemOnSaleRequest.OFF_SALE));
  }

  @Override
  public void update(RemoteItem current, ItemValues values) {
    update(current, values, null);
  }

  @Override
  public Optional<List<DetailContent>> readDetail(RemoteItem current) {
    requireOwned(current);
    var response =
        weidian.itemDetail(
            current.shopId(),
            new WeidianBusinessApi.ItemDetailRequest(itemIdNumber(current.itemId())));
    if (response == null
        || response.detailContent() == null
        || response.detailContent().stream()
            .anyMatch(block -> block == null || block.type() == null)) {
      return Optional.empty();
    }
    return Optional.of(
        WeidianItemCopyService.toSaveBlocks(response).stream()
            .map(
                block ->
                    new DetailContent(
                        block.type(),
                        block.url(),
                        block.videoType(),
                        block.text(),
                        block.faceUrl(),
                        block.position()))
            .sorted(java.util.Comparator.comparing(DetailContent::position))
            .toList());
  }

  @Override
  public void updateWithDetail(RemoteItem current, ItemValues values, List<DetailContent> detail) {
    requireOwned(current);
    requireEchoableSkuList(rawOf(current));
    var blocks =
        detail.stream()
            .map(
                block ->
                    new WeidianBusinessApi.SaveItemDetailBlock(
                        block.type(),
                        block.url(),
                        block.videoType(),
                        block.text(),
                        block.faceUrl(),
                        block.position()))
            .toList();
    var result =
        weidian.saveItemDetail(
            current.shopId(), new WeidianBusinessApi.SaveItemDetailRequest(blocks));
    if (result == null
        || result.temporaryDetailId() == null
        || result.temporaryDetailId().isBlank()) {
      throw new BusinessException(
          ErrorCode.WEIDIAN_API_FAILED, "Weidian did not return a temporary detail ID", null);
    }
    update(current, values, result.temporaryDetailId());
  }

  private void update(RemoteItem current, ItemValues values, String detailId) {
    Objects.requireNonNull(values, "values");
    if (values.name() == null || values.name().isBlank()) {
      throw new IllegalArgumentException("item name is required");
    }
    if (values.images() == null || values.images().isEmpty()) {
      throw new IllegalArgumentException("at least one image is required");
    }
    requireOwned(current);
    JsonNode raw = rawOf(current);
    List<UpdateItemSku> skus = updateSkus(raw, values.skus());
    requireEchoableSkuList(raw);
    weidian.updateItem(
        current.shopId(),
        new UpdateItemRequest(
            itemIdNumber(current.itemId()),
            values.name(),
            priceText(values.price()),
            text(raw, "weight"),
            values.onSale() ? STATUS_ON_SALE : STATUS_OFF_SALE,
            firstText(raw, "cate_ids", "cateIds"),
            text(raw, "crossedPrice"),
            decimal(raw, "costPrice"),
            decimal(raw, "minPrice"),
            decimal(raw, "maxPrice"),
            firstText(raw, "merchant_code", "merchantCode"),
            firstText(raw, "plu_code", "pluCode"),
            // An empty share text is meaningful: Weidian deletes it, so the read value is kept
            // even when it is blank (doc 232), unlike the other optional fields.
            itemComment(raw),
            flag(raw, "free_delivery", "freeDelivery"),
            flag(raw, "remote_free_delivery", "remoteFreeDelivery"),
            templateId(raw),
            updateImages(values.images(), raw),
            deliveryTypes(raw),
            deliveryTime(raw),
            // tempAttr is readable and means the same thing on both sides; echoing it keeps a
            // copied item's temporary attributes temporary (doc 232 changeTempAttr).
            flag(raw, "tempAttr", "changeTempAttr"),
            nullable(attributes(raw)),
            skus.isEmpty() ? null : skus,
            shopProperties(raw),
            detailId));
  }

  @Override
  public boolean retryable(RuntimeException failure) {
    if (failure instanceof WeidianApiException api) {
      return api.retryable();
    }
    if (failure instanceof WeidianTransportException transport) {
      return transport.retryable();
    }
    return failure instanceof BusinessException be
        && be.getErrorCode() == ErrorCode.WEIDIAN_RATE_LIMITED;
  }

  @Override
  public void updateStock(long shopId, String weidianItemId, int stock) {
    if (stock < 0) {
      throw new IllegalArgumentException("stock must not be negative");
    }
    weidian.updateItemStock(
        shopId,
        new ItemStockUpdateRequest(
            "set", List.of(new ItemStockUpdate(requireItemId(weidianItemId), null, stock))));
  }

  @Override
  public void addSku(RemoteItem current, SkuAddition sku) {
    Objects.requireNonNull(sku, "sku");
    requireOwned(current);
    if (sku.attributes() == null || sku.attributes().isEmpty()) {
      throw new IllegalArgumentException("a new SKU needs at least one attribute");
    }
    if (sku.price() == null || sku.price().signum() < 0) {
      throw new IllegalArgumentException("a new SKU needs a non-negative price");
    }
    if (sku.stock() == null || sku.stock() < 0) {
      throw new IllegalArgumentException("a new SKU needs a non-negative stock");
    }
    List<AttributeGroup> groups = attributes(rawOf(current));
    List<SkuAttribute> usedGroups = new ArrayList<>();
    Set<String> usedTitles = new LinkedHashSet<>();
    List<Long> attributeIds = new ArrayList<>();
    String image = null;
    for (ItemAttribute attribute : sku.attributes()) {
      AttributeGroup group = group(groups, attribute.name());
      AttributeValue value = group == null ? null : value(group, attribute.value());
      if (value == null || value.id() == null) {
        throw new BusinessException(
            ErrorCode.WEIDIAN_API_FAILED,
            ATTRIBUTE_MISSING + attribute.name() + "=" + attribute.value(),
            null);
      }
      if (usedTitles.add(group.title())) {
        usedGroups.add(
            new SkuAttribute(
                group.title(),
                group.values().stream()
                    .map(v -> new SkuAttributeValue(v.value(), v.id(), v.image()))
                    .toList()));
      }
      attributeIds.add(value.id());
      if (image == null) {
        image = value.image();
      }
    }
    String title = String.join(" ; ", sku.attributes().stream().map(ItemAttribute::value).toList());
    weidian.addItemSku(
        current.shopId(),
        new AddItemSkuRequest(
            requireItemId(current.itemId()),
            usedGroups,
            List.of(
                new AddItemSku(
                    title,
                    sku.price().toPlainString(),
                    Integer.toString(sku.stock()),
                    attributeIds,
                    image,
                    sku.merchantCode()))));
  }

  @Override
  public void deleteSku(long shopId, String weidianItemId, Long skuId) {
    if (skuId == null) {
      throw new IllegalArgumentException("skuId is required");
    }
    try {
      weidian.deleteItemSku(
          shopId,
          new DeleteItemSkuRequest(requireItemId(weidianItemId), List.of(Long.toString(skuId))));
    } catch (WeidianApiException e) {
      if (e.statusCode() != SKU_ALREADY_DELETED) {
        throw e;
      }
    }
  }

  /** True only when both ids are known and equal (task 137), same rule as the copy probe. */
  private boolean sellerConfirmed(long shopId, String sellerId) {
    if (sellerId == null || sellerId.isBlank()) {
      return false;
    }
    ShopAccessDTO shop = shops.findShop(shopId);
    return shop != null && sellerId.equals(shop.weidianShopId());
  }

  private static void requireOwned(RemoteItem current) {
    Objects.requireNonNull(current, "current");
    if (!current.sellerConfirmed()) {
      throw new BusinessException(ErrorCode.WEIDIAN_API_FAILED, NOT_OWNED, null);
    }
  }

  private static JsonNode rawOf(RemoteItem current) {
    if (current.carryOver() instanceof CarryOver carryOver) {
      return carryOver.raw;
    }
    throw new IllegalArgumentException("the snapshot must come from WeidianItemSyncApi.probe");
  }

  private static List<String> imageUrls(JsonNode raw) {
    return images(raw).stream().map(image -> httpsUrl(image.url())).toList();
  }

  private static Boolean onSale(JsonNode raw) {
    JsonNode node = raw == null ? null : raw.get("status");
    if (node == null || node.isNull()) {
      return null;
    }
    if (node.isIntegralNumber()) {
      return node.intValue() == STATUS_ON_SALE;
    }
    String status = node.asText();
    if (status == null || status.isBlank()) {
      return null;
    }
    return switch (status.strip().toLowerCase(java.util.Locale.ROOT)) {
      case "onsale", "1" -> true;
      case "offsale", "instock", "0", "2" -> false;
      default -> null;
    };
  }

  /**
   * Resolves each SKU's attribute ids to names and values from the item's {@code attrList}; null
   * when Weidian did not return the SKU list, so the caller cannot mistake it for "no SKUs".
   */
  private static List<RemoteSku> remoteSkus(JsonNode raw) {
    JsonNode list = raw == null ? null : raw.get("skus");
    if (list == null || !list.isArray()) {
      return null;
    }
    Map<Long, String> imagesByAttribute = new HashMap<>();
    Map<Long, ItemAttribute> byId = new HashMap<>();
    for (AttributeGroup group : attributes(raw)) {
      for (AttributeValue value : group.values()) {
        if (value.id() != null) {
          if (value.image() != null && !value.image().isBlank()) {
            imagesByAttribute.putIfAbsent(value.id(), httpsUrl(value.image()));
          }
          byId.putIfAbsent(value.id(), new ItemAttribute(group.title(), value.value()));
        }
      }
    }
    List<RemoteSku> out = new ArrayList<>();
    for (ParsedSku sku : skuDetails(raw)) {
      String image = sku.image() == null || sku.image().isBlank() ? null : httpsUrl(sku.image());
      List<ItemAttribute> combination = new ArrayList<>();
      if (sku.attributeIds() != null) {
        for (Long id : sku.attributeIds()) {
          if (image == null) {
            image = imagesByAttribute.get(id);
          }
          ItemAttribute attribute = byId.get(id);
          if (attribute != null) {
            combination.add(attribute);
          }
        }
      }
      out.add(
          new RemoteSku(
              sku.skuId(),
              sku.attributeIds(),
              combination,
              sku.price(),
              sku.stock(),
              image,
              sku.merchantCode()));
    }
    return out;
  }

  /**
   * Builds the full current SKU list of the update, applying the requested price and stock by SKU
   * id and echoing each SKU's image, cost price and merchant code.
   */
  private static List<UpdateItemSku> updateSkus(JsonNode raw, List<SkuValue> values) {
    Map<Long, SkuValue> desired = new HashMap<>();
    for (SkuValue value : values) {
      if (value.skuId() == null) {
        throw new IllegalArgumentException("SKU id is required");
      }
      if (desired.put(value.skuId(), value) != null) {
        throw new IllegalArgumentException("duplicate SKU id " + value.skuId());
      }
    }
    List<UpdateItemSku> out = new ArrayList<>();
    Set<Long> currentIds = new LinkedHashSet<>();
    Set<Long> attrListIds = knownAttributeIds(raw);
    for (ParsedSku sku : skuDetails(raw)) {
      if (sku.skuId() == null) {
        throw new BusinessException(ErrorCode.WEIDIAN_API_FAILED, SKU_ID_MISSING, null);
      }
      currentIds.add(sku.skuId());
      SkuValue value = desired.get(sku.skuId());
      // A SKU the system changes must have a verifiable combination; an untouched read SKU is
      // echoed exactly as Weidian returned it, even when its attrList cannot name every id.
      if (value != null) {
        requireSkuAttributes(sku, attrListIds);
      }
      out.add(
          new UpdateItemSku(
              sku.skuId(),
              value == null || value.price() == null ? sku.price() : value.price(),
              value == null || value.stock() == null ? sku.stock() : value.stock(),
              sku.attributeIds(),
              sku.image(),
              sku.costPrice(),
              value == null || value.merchantCode() == null
                  ? sku.merchantCode()
                  : value.merchantCode()));
    }
    for (Long id : desired.keySet()) {
      if (!currentIds.contains(id)) {
        throw new IllegalArgumentException("SKU " + id + " does not exist on the item");
      }
    }
    return out;
  }

  /**
   * The update echoes each read SKU's {@code attrIds}, so a SKU whose price or stock the system
   * changes must carry ids the target item itself defines; a missing attrList or an unknown id
   * would write an unverifiable combination.
   */
  private static void requireSkuAttributes(ParsedSku sku, Set<Long> attrListIds) {
    if (attrListIds.isEmpty()) {
      throw new BusinessException(ErrorCode.WEIDIAN_API_FAILED, ATTR_LIST_MISSING, null);
    }
    List<Long> ids = sku.attributeIds();
    if (ids == null || ids.isEmpty()) {
      throw new BusinessException(ErrorCode.WEIDIAN_API_FAILED, SKU_ATTRIBUTES_MISSING, null);
    }
    for (Long id : ids) {
      if (!attrListIds.contains(id)) {
        throw new BusinessException(ErrorCode.WEIDIAN_API_FAILED, SKU_ATTRIBUTES_UNKNOWN, null);
      }
    }
  }

  /**
   * The update echoes the full current SKU list, so Weidian needs a usable attrList whenever any
   * model is echoed. Without one Weidian rejects the update with 200053; refuse before any write
   * request instead. Individual unmatchable models stay recorded in the detail remark, the same
   * rule as task 170.
   */
  private static void requireEchoableSkuList(JsonNode raw) {
    List<ParsedSku> current = skuDetails(raw);
    if (current.isEmpty()) {
      return;
    }
    if (!hasAttrList(raw) || knownAttributeIds(raw).isEmpty()) {
      throw new BusinessException(
          ErrorCode.WEIDIAN_API_FAILED, WeidianItemSyncApi.ATTRIBUTE_READ_ANOMALY, null);
    }
  }

  private static Set<Long> knownAttributeIds(JsonNode raw) {
    Set<Long> ids = new LinkedHashSet<>();
    for (AttributeGroup group : attributes(raw)) {
      for (AttributeValue value : group.values()) {
        if (value.id() != null) {
          ids.add(value.id());
        }
      }
    }
    return ids;
  }

  private static List<ItemImage> updateImages(List<String> urls, JsonNode raw) {
    // The probe publishes https addresses (task 131), so titles must be keyed by the normalised
    // address too; otherwise an http image loses its title on the way back to Weidian.
    Map<String, String> titles = new LinkedHashMap<>();
    for (ItemImage image : images(raw)) {
      titles.putIfAbsent(httpsUrl(image.url()), image.title());
    }
    List<ItemImage> out = new ArrayList<>();
    for (String url : urls) {
      String normalized = httpsUrl(url);
      out.add(new ItemImage(Objects.requireNonNullElse(titles.get(normalized), ""), normalized));
    }
    return out;
  }

  private static List<Integer> deliveryTypes(JsonNode raw) {
    List<Integer> methods = WeidianItemFields.deliveryTypes(raw);
    if (methods.isEmpty()) {
      return null;
    }
    // A partial list could remove methods that were not decoded. NON_NULL omits the field.
    JsonNode entries = raw.path("itemDeliveryDTOs");
    if (!entries.isArray() || entries.isEmpty()) {
      entries = raw.path("item_delivery_list");
    }
    return entries.size() == methods.size() ? methods : null;
  }

  private static DeliveryTime deliveryTime(JsonNode raw) {
    JsonNode node = raw == null ? null : raw.get("deliveryTime");
    if (node == null || !node.isObject()) {
      return null;
    }
    Integer type = intVal(node, "deliveryTimeType");
    Integer before = intVal(node, "deliveryAtAfterPayBefore");
    Integer payBefore = intVal(node, "payBefore");
    Integer afterPay = intVal(node, "afterPayDeliveryAt");
    if (type == null && before == null && payBefore == null && afterPay == null) {
      return null;
    }
    return new DeliveryTime(before, type, payBefore, afterPay);
  }

  private static Long templateId(JsonNode raw) {
    JsonNode info = raw == null ? null : raw.get("itemTemplateInfo");
    JsonNode id = info == null ? null : info.get("template_id");
    if (id == null || id.isNull()) {
      return null;
    }
    return id.isIntegralNumber() ? id.longValue() : parseLong(id.asText());
  }

  private static String itemComment(JsonNode raw) {
    JsonNode node = raw == null ? null : raw.get("itemComment");
    return node == null || node.isNull() || !node.isTextual() ? null : node.asText();
  }

  private static Boolean flag(JsonNode raw, String field, String alternative) {
    JsonNode node = raw == null ? null : raw.get(field);
    if (node == null || node.isNull()) {
      node = raw == null ? null : raw.get(alternative);
    }
    if (node == null || node.isNull()) {
      return null;
    }
    if (node.isBoolean()) {
      return node.booleanValue();
    }
    if (node.isIntegralNumber()) {
      return node.intValue() != 0;
    }
    String value = node.asText();
    if ("true".equalsIgnoreCase(value) || "1".equals(value)) {
      return true;
    }
    if ("false".equalsIgnoreCase(value) || "0".equals(value)) {
      return false;
    }
    return null;
  }

  private static List<ShopProperty> shopProperties(JsonNode raw) {
    JsonNode node = raw == null ? null : raw.get("shopPropertyDOS");
    if (node == null || !node.isArray()) {
      node = raw == null ? null : raw.get("shopProperties");
    }
    if (node == null || !node.isArray()) {
      return null;
    }
    List<ShopProperty> out = new ArrayList<>();
    for (JsonNode group : node) {
      Long propertyId = longValue(group, "propertyId");
      if (propertyId == null) {
        continue;
      }
      List<ShopPropertyValue> values = new ArrayList<>();
      JsonNode nodes = group.get("propertyValues");
      if (nodes != null && nodes.isArray()) {
        for (JsonNode value : nodes) {
          Long valueId = longValue(value, "propertyValueId");
          if (valueId != null) {
            values.add(new ShopPropertyValue(valueId, intVal(value, "selected")));
          }
        }
      }
      // A group without a readable id or selected value cannot be echoed; omit it so Weidian
      // keeps the current selection instead of receiving a half-empty property.
      if (!values.isEmpty()) {
        out.add(new ShopProperty(propertyId, values));
      }
    }
    return out.isEmpty() ? null : out;
  }

  private static Long longValue(JsonNode node, String field) {
    if (node == null) {
      return null;
    }
    JsonNode value = node.get(field);
    if (value == null || value.isNull()) {
      return null;
    }
    return value.isIntegralNumber() ? value.longValue() : parseLong(value.asText());
  }

  private static AttributeGroup group(List<AttributeGroup> groups, String name) {
    for (AttributeGroup group : groups) {
      if (group.title() != null && group.title().equals(name)) {
        return group;
      }
    }
    return null;
  }

  private static AttributeValue value(AttributeGroup group, String value) {
    for (AttributeValue candidate : group.values()) {
      if (candidate.value() != null && candidate.value().equals(value)) {
        return candidate;
      }
    }
    return null;
  }

  private static <T> List<T> nullable(List<T> values) {
    return values.isEmpty() ? null : values;
  }

  private static String priceText(BigDecimal price) {
    return price == null ? null : price.toPlainString();
  }

  private static Long itemIdNumber(String itemId) {
    Long id = parseLong(itemId);
    if (id == null) {
      throw new IllegalArgumentException("Weidian item id must be numeric: " + itemId);
    }
    return id;
  }

  private static String requireItemId(String itemId) {
    if (itemId == null || itemId.isBlank()) {
      throw new IllegalArgumentException("Weidian item id is required");
    }
    return itemId;
  }

  /**
   * Logs the field names (never values) of a successful read, plus each SKU's id and attribute ids,
   * so the production check in task 165 can answer ADR-041 §9 rows 3 and 4.
   */
  private static void logRead(long shopId, String itemId, boolean sellerConfirmed, JsonNode raw) {
    List<String> fields =
        raw != null && raw.isObject() ? List.copyOf(raw.propertyNames()) : List.of();
    List<String> skus = new ArrayList<>();
    JsonNode nodes = raw == null ? null : raw.get("skus");
    if (nodes != null && nodes.isArray()) {
      for (JsonNode sku : nodes) {
        JsonNode attrIds = sku.get("attr_ids");
        if (attrIds == null) {
          attrIds = sku.get("attrIds");
        }
        String shapes = firstText(sku, "id", "skuId", "sku_id");
        skus.add(
            (shapes == null ? "?" : shapes)
                + ":"
                + (attrIds == null || attrIds.isNull()
                    ? "?"
                    : attrIds.isArray() ? attrIds.toString() : attrIds.asText()));
      }
    }
    LOG.info(
        "Weidian vdian.item.get item={} shop={} sellerConfirmed={} fields={} skus={}",
        itemId,
        shopId,
        sellerConfirmed,
        fields,
        skus);
  }

  /**
   * Weidian can omit {@code attrList} from {@code item.get} after a successful {@code sku.delete}
   * (observed 2026-12-15; it returns again after the next {@code sku.add}). When the response lacks
   * a usable attrList, inject the previously known array into a copy of the raw JSON before
   * parsing, so SKU attribute ids and {@code addSku} keep using the same ids. A real attrList in
   * the response always wins.
   */
  private static JsonNode withKnownAttrList(JsonNode raw, String knownAttrListJson) {
    // Only a response that still lists models needs the ids named. An item without a model list is
    // not "attributes disappeared": injecting there could send attributes back on an update.
    if (raw == null
        || !raw.isObject()
        || hasAttrList(raw)
        || !hasModels(raw)
        || knownAttrListJson == null
        || knownAttrListJson.isBlank()) {
      return raw;
    }
    try {
      JsonNode known = JSON.readTree(knownAttrListJson);
      if (known == null || !known.isArray() || known.size() == 0) {
        return raw;
      }
      ObjectNode copy = ((ObjectNode) raw).deepCopy();
      copy.set("attrList", known);
      return copy;
    } catch (JacksonException e) {
      return raw;
    }
  }

  private static boolean hasModels(JsonNode raw) {
    JsonNode skus = raw == null ? null : raw.get("skus");
    return skus != null && skus.isArray() && skus.size() > 0;
  }

  /**
   * Evidence of models in a raw read even when {@code skus} is absent: a non-empty attrList, a
   * price range string, or a {@code skus} field that is present but not an array. Used to avoid
   * treating an unreadable model list as a model-less item (ADR-041 §6, issue #370).
   */
  private static boolean modelsIndicated(JsonNode raw) {
    if (raw == null || !raw.isObject()) {
      return false;
    }
    JsonNode attrList = raw.get("attrList");
    if (attrList != null && attrList.isArray() && attrList.size() > 0) {
      return true;
    }
    JsonNode skus = raw.get("skus");
    if (skus != null && !skus.isArray()) {
      return true;
    }
    JsonNode price = raw.get("price");
    return price != null
        && price.isTextual()
        && PRICE_RANGE.matcher(price.asText().strip()).matches();
  }

  private static boolean hasAttrList(JsonNode raw) {
    JsonNode attrList = raw == null ? null : raw.get("attrList");
    return attrList != null && attrList.isArray() && attrList.size() > 0;
  }

  private static String attrListJson(JsonNode raw) {
    JsonNode attrList = raw == null ? null : raw.get("attrList");
    if (attrList == null || !attrList.isArray() || attrList.size() == 0) {
      return null;
    }
    return JSON.writeValueAsString(attrList);
  }

  /** Hides the raw Weidian result from {@code product}; see {@link WeidianItemCarryOver}. */
  private static final class CarryOver implements WeidianItemCarryOver {
    private final JsonNode raw;

    private CarryOver(JsonNode raw) {
      this.raw = raw;
    }
  }
}
