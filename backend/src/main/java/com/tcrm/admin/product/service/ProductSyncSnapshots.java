package com.tcrm.admin.product.service;

import com.tcrm.admin.product.api.WeidianItemSyncApi;
import com.tcrm.admin.product.api.WeidianItemSyncApi.DetailContent;
import com.tcrm.admin.product.api.WeidianItemSyncApi.ItemAttribute;
import com.tcrm.admin.product.api.WeidianItemSyncApi.RemoteItem;
import com.tcrm.admin.product.api.WeidianItemSyncApi.RemoteSku;
import com.tcrm.admin.product.model.ProductDO;
import com.tcrm.admin.product.model.ProductSkuDO;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The synchronised fields as stored and compared (ADR-041 §3, §6). The baseline written by a
 * refresh and by a successful source push is the same object, so a later comparison sees only
 * changes made in Weidian. A field Weidian did not return is left out instead of being compared
 * (ADR-041 §9 row 3): an incomplete read must not look like a change.
 */
final class ProductSyncSnapshots {
  static final String NAME = "name";
  static final String IMAGES = "images";
  static final String PRICE = "price";
  static final String STOCK = "stock";
  static final String STATUS = "status";
  static final String SKUS = "skus";

  /** Marks a read whose response had no {@code skus} field at all. */
  static final String SKUS_ABSENT = "skusAbsent";

  /** Marks an incomplete read whose missing {@code skus} field came with model evidence. */
  static final String MODELS_INDICATED = "modelsIndicated";

  static final String ATTR_LIST = "attrList";

  /**
   * How the models in a Weidian read relate to the model rows the system holds (ADR-041 §6). Every
   * place that reads or compares {@link RemoteItem#skus()} classifies with {@link #modelState}
   * instead of testing {@code skus() != null} or {@code skus().isEmpty()} on its own.
   *
   * <ul>
   *   <li>{@link #NO_MODELS}: the response has an explicit empty {@code skus} list, or omits the
   *       field while the system has no model rows. The item has no models.
   *   <li>{@link #MODELS}: the response carries a non-empty {@code skus} list.
   *   <li>{@link #INCOMPLETE}: the system has model rows but the response omitted {@code skus}. The
   *       read lost its model list: it is not a model-less item, and its model rows and item-level
   *       stock must not be written.
   * </ul>
   */
  enum ModelState {
    NO_MODELS,
    MODELS,
    INCOMPLETE
  }

  /**
   * Classifies a read against the system's model rows. A response without the {@code skus} field is
   * a model-less item only when the system also has no rows; for a product with rows it is an
   * incomplete read. An explicit empty list is always a model-less item, and a non-empty list is a
   * model item whether or not the system has mapped rows yet.
   */
  static ModelState modelState(RemoteItem remote, List<ProductSkuDO> rows) {
    List<RemoteSku> skus = remote.skus();
    if (skus == null) {
      // A missing skus field is a model-less item only when the system has no rows and the read
      // shows no model evidence; otherwise the model list is unreadable, not empty (issue #370).
      return rows.isEmpty() && !remote.modelsIndicated()
          ? ModelState.NO_MODELS
          : ModelState.INCOMPLETE;
    }
    return skus.isEmpty() ? ModelState.NO_MODELS : ModelState.MODELS;
  }

  /**
   * True when the item-level stock applies to a write or push: the system has no model rows and the
   * read carries no models either (explicit empty list or missing {@code skus}).
   */
  static boolean pushesItemStock(RemoteItem remote, List<ProductSkuDO> rows) {
    return rows.isEmpty() && modelState(remote, rows) == ModelState.NO_MODELS;
  }

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final TypeReference<List<String>> IMAGE_LIST = new TypeReference<>() {};

  private ProductSyncSnapshots() {}

  private static final TypeReference<List<DetailContent>> DETAIL_LIST = new TypeReference<>() {};

  static List<DetailContent> detail(String value) {
    return value == null ? null : JSON.readValue(value, DETAIL_LIST);
  }

  static String detailSnapshot(List<DetailContent> blocks) {
    return JSON.writeValueAsString(blocks);
  }

  static boolean detailChanged(String previous, List<DetailContent> blocks) {
    if (blocks == null) {
      return false;
    }
    List<DetailContent> before = detail(previous);
    // No stored snapshot means no known detail yet; only a non-empty detail is a change then.
    return !blocks.equals(before == null ? List.of() : before);
  }

  /** One synchronised model inside the baseline; {@code attrKey} is the matching key (§5.2). */
  record SkuSnapshot(
      String attrKey,
      List<ProductSkuDTO.AttrValue> attrValues,
      String price,
      Integer stock,
      String merchantCode) {}

  /** Image list of the read item; an unreadable list is empty, the same rule as a refresh. */
  static List<String> images(RemoteItem remote) {
    return remote.images() == null ? List.of() : remote.images();
  }

  /** Effective image list of the product: the stored array, or the cover when it was never read. */
  static List<String> images(ProductDO product) {
    List<String> stored =
        product.getImages() == null || product.getImages().isBlank()
            ? List.of()
            : JSON.readValue(product.getImages(), IMAGE_LIST);
    if (!stored.isEmpty() || product.getImageUrl() == null) {
      return stored;
    }
    return List.of(product.getImageUrl());
  }

  /** Item-level price, or the lowest SKU price, the same rule as {@code WeidianItemCopyService}. */
  static BigDecimal effectivePrice(RemoteItem remote) {
    if (remote.price() != null) {
      return remote.price();
    }
    List<RemoteSku> skus = remote.skus();
    if (skus == null) {
      return null;
    }
    BigDecimal lowest = null;
    for (RemoteSku sku : skus) {
      if (sku.price() != null && (lowest == null || sku.price().compareTo(lowest) < 0)) {
        lowest = sku.price();
      }
    }
    return lowest;
  }

  /**
   * Item-level stock of a product without models. A response without the {@code skus} field is a
   * product without models (§6), so its top-level stock is used; a product with SKUs keeps the
   * stock on its SKU rows. A missing top-level stock stays null. Callers that know the system's
   * model rows should use {@link #effectiveStock(RemoteItem, List)} so an incomplete read does not
   * leak the top-level stock.
   */
  static Integer effectiveStock(RemoteItem remote) {
    if (modelState(remote, List.of()) == ModelState.INCOMPLETE) {
      return null;
    }
    List<RemoteSku> skus = remote.skus();
    if (skus != null && !skus.isEmpty()) {
      return null;
    }
    return remote.stock();
  }

  /**
   * Item-level stock that may be written for this read and system model rows: null for an
   * incomplete read (system has rows, response omitted {@code skus}) and for model items; the
   * top-level stock for a model-less item.
   */
  static Integer effectiveStock(RemoteItem remote, List<ProductSkuDO> rows) {
    return modelState(remote, rows) == ModelState.INCOMPLETE ? null : effectiveStock(remote);
  }

  /** 1 for on sale, 0 otherwise, null when Weidian did not return a status. */
  static Integer status(RemoteItem remote) {
    return remote.onSale() == null ? null : remote.onSale() ? 1 : 0;
  }

  /** True when every read model can be keyed and carries a price and a stock. */
  static boolean complete(List<RemoteSku> remoteSkus) {
    if (remoteSkus == null) {
      return false;
    }
    for (RemoteSku sku : remoteSkus) {
      if (!storable(sku) || sku.price() == null || sku.stock() == null) {
        return false;
      }
    }
    return true;
  }

  /**
   * Baseline entries of the models that were read. Null when the list cannot be trusted: Weidian
   * did not return it, or a combination cannot be keyed. A SKU whose price or stock was not read
   * takes the kept row's values when the row is known; without it the entry is left out, the same
   * rule task 168 applies to the product rows.
   */
  static List<SkuSnapshot> skuSnapshots(List<RemoteSku> remoteSkus, List<ProductSkuDO> existing) {
    if (remoteSkus == null) {
      return null;
    }
    Map<String, ProductSkuDO> byKey = new HashMap<>();
    for (ProductSkuDO row : existing) {
      byKey.putIfAbsent(row.getAttrKey(), row);
    }
    List<SkuSnapshot> snapshots = new ArrayList<>();
    for (RemoteSku sku : remoteSkus) {
      if (!storable(sku)) {
        return null;
      }
      String key = ProductSkuKey.of(sku.attributes());
      BigDecimal price = sku.price();
      Integer stock = sku.stock();
      if (price == null || stock == null) {
        ProductSkuDO kept = byKey.get(key);
        if (kept == null) {
          continue;
        }
        price = kept.getPrice();
        stock = kept.getStock();
      }
      snapshots.add(
          new SkuSnapshot(
              key,
              ProductSkuKey.attrValues(sku.attributes()),
              ProductRules.priceText(price),
              stock,
              sku.merchantCode()));
    }
    return snapshots;
  }

  /**
   * The baseline object exactly as confirmed from Weidian, resolving kept model values. Only a
   * field Weidian actually returned is stored: a missing field must not become an empty value that
   * a later comparison treats as a change (ADR-041 §9 row 3).
   */
  static String of(RemoteItem remote, List<ProductSkuDO> existing) {
    Map<String, Object> snapshot = new LinkedHashMap<>();
    if (remote.name() != null) {
      snapshot.put(NAME, remote.name());
    }
    if (remote.images() != null) {
      snapshot.put(IMAGES, images(remote));
    }
    BigDecimal price = effectivePrice(remote);
    if (price != null) {
      snapshot.put(PRICE, ProductRules.priceText(price));
    }
    ModelState models = modelState(remote, existing);
    Integer stock = effectiveStock(remote, existing);
    if (stock != null) {
      snapshot.put(STOCK, stock);
    }
    Integer status = status(remote);
    if (status != null) {
      snapshot.put(STATUS, status);
    }
    List<SkuSnapshot> skus = skuSnapshots(remote.skus(), existing);
    if (models == ModelState.INCOMPLETE) {
      // The product already has models, or the read shows model evidence without a model list;
      // keep the protection instead of treating it as a model-less product.
      snapshot.put("incompleteModels", true);
      if (remote.skus() == null && remote.modelsIndicated()) {
        snapshot.put(MODELS_INDICATED, true);
      }
    } else if (models == ModelState.NO_MODELS) {
      if (remote.skus() == null) {
        // A response without the skus field is a product without models. Store the marker so a
        // later check does not mistake it for an older failed snapshot that lost its model list.
        snapshot.put(SKUS_ABSENT, true);
      } else {
        snapshot.put("incompleteModels", false);
      }
    } else {
      boolean incomplete = !complete(remote.skus());
      snapshot.put("incompleteModels", incomplete);
      if (incomplete) {
        snapshot.put("readCount", remote.skus().size());
        if (remote.skus().stream().allMatch(row -> row.stock() != null)) {
          snapshot.put("readStock", remote.skus().stream().mapToLong(RemoteSku::stock).sum());
        }
      }
    }
    if (skus != null) {
      snapshot.put(SKUS, skus);
    }
    JsonNode attrList = attrList(remote.attrListJson());
    if (attrList != null) {
      snapshot.put(ATTR_LIST, attrList);
    }
    return JSON.writeValueAsString(snapshot);
  }

  record ReadSummary(int count, Long stock) {}

  static ReadSummary incompleteSummary(String snapshot) {
    JsonNode node = JSON.readTree(snapshot);
    return new ReadSummary(
        node.path("readCount").asInt(0),
        node.has("readStock") ? node.path("readStock").asLong() : null);
  }

  static boolean incompleteModels(String snapshot) {
    if (snapshot == null || snapshot.isBlank()) {
      return false;
    }
    JsonNode node = JSON.readTree(snapshot);
    if (node.path(SKUS_ABSENT).asBoolean(false)) {
      return false;
    }
    if (node.has("incompleteModels")) {
      return node.path("incompleteModels").asBoolean();
    }
    // Older failed reads could store no models and a placeholder zero. Re-read once
    // before allowing a write. A verified single product with zero stock is valid.
    return (!node.has(SKUS) && node.has(NAME))
        || (node.path(SKUS).isEmpty() && node.path(STOCK).asInt(-1) == 0);
  }

  /**
   * Operator-facing reason for an incomplete baseline, so the page can tell the two cases apart.
   */
  static String incompleteReason(String snapshot) {
    if (snapshot != null && !snapshot.isBlank()) {
      try {
        JsonNode node = JSON.readTree(snapshot);
        if (node.path(MODELS_INDICATED).asBoolean(false)) {
          return WeidianItemSyncApi.SKUS_READ_ANOMALY;
        }
      } catch (RuntimeException e) {
        // A malformed snapshot falls back to the attribute reason like the legacy fallback.
        return WeidianItemSyncApi.ATTRIBUTE_READ_ANOMALY;
      }
    }
    return WeidianItemSyncApi.ATTRIBUTE_READ_ANOMALY;
  }

  /**
   * Baseline with only its {@code status} replaced. Used by a status-only push so an incomplete
   * baseline keeps its other fields and never gains or loses {@code skus} (issue #370).
   */
  static String withStatus(String baselineJson, int status) {
    JsonNode parsed = null;
    if (baselineJson != null && !baselineJson.isBlank()) {
      parsed = JSON.readTree(baselineJson);
    }
    ObjectNode node =
        parsed != null && parsed.isObject()
            ? ((ObjectNode) parsed).deepCopy()
            : JSON.createObjectNode();
    node.put(STATUS, status);
    return JSON.writeValueAsString(node);
  }

  /** Raw {@code attrList} array of the last read, or null when unavailable/invalid. */
  private static JsonNode attrList(String attrListJson) {
    if (attrListJson == null || attrListJson.isBlank()) {
      return null;
    }
    try {
      JsonNode node = JSON.readTree(attrListJson);
      return node != null && node.isArray() && node.size() > 0 ? node : null;
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** Known {@code attrList} JSON from a stored baseline, or null for old/empty snapshots. */
  static String knownAttrList(String baselineJson) {
    if (baselineJson == null || baselineJson.isBlank()) {
      return null;
    }
    try {
      JsonNode baseline = JSON.readTree(baselineJson);
      JsonNode node = baseline == null ? null : baseline.get(ATTR_LIST);
      return node != null && node.isArray() && node.size() > 0
          ? JSON.writeValueAsString(node)
          : null;
    } catch (RuntimeException e) {
      return null;
    }
  }

  /**
   * True when the read values the baseline holds are unchanged, ignoring every stock (ADR-041 §9
   * row 6): an order may decrease stock and cause a push, while copies must only take stock changes
   * made in the system. Everything else, including model prices and model structure, still counts.
   */
  static boolean matchesBaselineIgnoringStock(String baselineJson, RemoteItem remote) {
    return matchesBaseline(baselineJson, remote, true);
  }

  /** True when the read values the baseline holds are unchanged; absent fields are not compared. */
  static boolean matchesBaseline(String baselineJson, RemoteItem remote) {
    return matchesBaseline(baselineJson, remote, false);
  }

  private static boolean matchesBaseline(
      String baselineJson, RemoteItem remote, boolean ignoreStock) {
    if (baselineJson == null || baselineJson.isBlank()) {
      return true;
    }
    JsonNode baseline = JSON.readTree(baselineJson);
    // A field the read did not carry cannot prove a change, so it is skipped (ADR-041 §9 row 3).
    // A null or an empty array is "not read" as well: snapshots written before task 169 stored
    // those for fields the older read did not return, and treating them as values would report one
    // false change (or conflict) on the first comparison after the upgrade.
    if (baseline.hasNonNull(NAME)
        && remote.name() != null
        && !baseline.get(NAME).asText().equals(remote.name())) {
      return false;
    }
    JsonNode storedImages = baseline.get(IMAGES);
    if (storedImages != null
        && storedImages.isArray()
        && !storedImages.isEmpty()
        && remote.images() != null) {
      List<String> read = new ArrayList<>();
      storedImages.forEach(node -> read.add(node.asText()));
      if (!read.equals(images(remote))) {
        return false;
      }
    }
    JsonNode storedPrice = baseline.get(PRICE);
    BigDecimal price = effectivePrice(remote);
    if (storedPrice != null && !storedPrice.isNull() && price != null) {
      if (!java.util.Objects.equals(storedPrice.asText(), ProductRules.priceText(price))) {
        return false;
      }
    }
    JsonNode storedStock = baseline.get(STOCK);
    Integer stock = effectiveStock(remote);
    if (!ignoreStock && storedStock != null && !storedStock.isNull() && stock != null) {
      if (storedStock.asInt() != stock) {
        return false;
      }
    }
    JsonNode storedStatus = baseline.get(STATUS);
    Integer status = status(remote);
    if (storedStatus != null && !storedStatus.isNull() && status != null) {
      if (storedStatus.asInt() != status) {
        return false;
      }
    }
    JsonNode storedSkus = baseline.get(SKUS);
    List<RemoteSku> readSkus = remote.skus();
    if (storedSkus != null && storedSkus.isArray() && !storedSkus.isEmpty()) {
      if (complete(readSkus)) {
        List<SkuSnapshot> read = skuSnapshots(readSkus, List.of());
        // An incomplete SKU read cannot prove a change; the model dimension stays out (ADR-041 §9
        // 3).
        if (read != null && !sameSkus(baseline.get(SKUS), read, ignoreStock)) {
          return false;
        }
      }
    } else if (baselineModelLess(baseline) && complete(readSkus) && !readSkus.isEmpty()) {
      // A model-less baseline gains models: a real change (an absent or unreadable list is not).
      return false;
    }
    return true;
  }

  /** True when a stored baseline explicitly records that the item had no models. */
  private static boolean baselineModelLess(JsonNode baseline) {
    if (baseline.path(SKUS_ABSENT).asBoolean(false)) {
      return true;
    }
    return baseline.has("incompleteModels")
        && !baseline.path("incompleteModels").asBoolean(true)
        && baseline.path(SKUS).isArray()
        && baseline.path(SKUS).isEmpty();
  }

  static List<String> changedFields(String previousJson, RemoteItem remote, boolean ignoreStock) {
    return changedFields(previousJson, remote, ignoreStock, List.of());
  }

  static List<String> changedFields(
      String previousJson, RemoteItem remote, boolean ignoreStock, List<ProductSkuDO> existing) {
    if (previousJson == null) {
      return List.of();
    }
    JsonNode previous = JSON.readTree(previousJson);
    JsonNode current = JSON.readTree(of(remote, existing));
    List<String> fields = new ArrayList<>();
    for (String key : List.of(NAME, IMAGES, PRICE, STOCK, STATUS)) {
      if ((ignoreStock && STOCK.equals(key))
          || !previous.hasNonNull(key)
          || !current.hasNonNull(key)) {
        continue;
      }
      if (!previous.get(key).equals(current.get(key))) {
        fields.add(key);
      }
    }
    List<RemoteSku> readSkus = remote.skus();
    if (complete(readSkus)) {
      if (baselineModelLess(previous)) {
        if (!readSkus.isEmpty()) {
          fields.add(SKUS);
        }
      } else if (previous.hasNonNull(SKUS)
          && current.hasNonNull(SKUS)
          && !sameSkus(previous.get(SKUS), skuSnapshots(readSkus, List.of()), ignoreStock)) {
        fields.add(SKUS);
      }
    }
    return fields;
  }

  /**
   * True when the system rows differ from the read item on a synchronised field. Used by a refresh
   * to decide whether the copies need a task; a field the read does not carry is not compared.
   */
  static boolean differsFromSystem(ProductDO product, List<ProductSkuDO> skus, RemoteItem remote) {
    if (remote.name() != null
        && !remote.name().isBlank()
        && !remote.name().strip().equals(product.getName())) {
      return true;
    }
    if (remote.images() != null
        && !images(remote).isEmpty()
        && !images(remote).equals(images(product))) {
      return true;
    }
    BigDecimal price = effectivePrice(remote);
    if (price != null && (product.getPrice() == null || price.compareTo(product.getPrice()) != 0)) {
      return true;
    }
    Integer status = status(remote);
    if (status != null && !status.equals(product.getStatus())) {
      return true;
    }
    ModelState models = modelState(remote, skus);
    if (models == ModelState.INCOMPLETE) {
      // The response lost its model list: neither the stock nor the model dimensions are
      // comparable (ADR-041 §9 row 3).
      return false;
    }
    if (models == ModelState.NO_MODELS) {
      Integer stock = effectiveStock(remote, skus);
      if (stock != null && !stock.equals(product.getStock())) {
        return true;
      }
      return !skus.isEmpty();
    }
    List<RemoteSku> remoteSkus = remote.skus();
    if (!complete(remoteSkus)) {
      return false;
    }
    List<SkuSnapshot> read = skuSnapshots(remoteSkus, List.of());
    if (read == null) {
      return false;
    }
    if (read.size() != skus.size()) {
      return true;
    }
    Map<String, SkuSnapshot> byKey = new HashMap<>();
    for (SkuSnapshot snapshot : read) {
      byKey.put(snapshot.attrKey(), snapshot);
    }
    for (ProductSkuDO row : skus) {
      SkuSnapshot snapshot = byKey.remove(row.getAttrKey());
      if (snapshot == null
          || !snapshot.price().equals(ProductRules.priceText(row.getPrice()))
          || !snapshot.stock().equals(row.getStock())
          || (snapshot.merchantCode() != null
              && !snapshot.merchantCode().equals(row.getMerchantCode()))) {
        return true;
      }
    }
    return !byKey.isEmpty();
  }

  private static boolean sameSkus(JsonNode baseline, List<SkuSnapshot> read, boolean ignoreStock) {
    if (!baseline.isArray()) {
      return true;
    }
    Map<String, String[]> stored = new HashMap<>();
    for (JsonNode node : baseline) {
      stored.put(
          node.path("attrKey").asText(),
          new String[] {
            node.path("price").isNull() ? null : node.path("price").asText(),
            node.path("stock").isNull() ? null : node.path("stock").asText(),
            node.path("merchantCode").asText(null)
          });
    }
    if (stored.size() != read.size()) {
      return false;
    }
    for (SkuSnapshot snapshot : read) {
      String[] values = stored.remove(snapshot.attrKey());
      if (values == null || !java.util.Objects.equals(values[0], snapshot.price())) {
        return false;
      }
      if (snapshot.merchantCode() != null
          && values[2] != null
          && !snapshot.merchantCode().equals(values[2])) {
        return false;
      }
      if (!ignoreStock
          && !java.util.Objects.equals(
              values[1], snapshot.stock() == null ? null : snapshot.stock().toString())) {
        return false;
      }
    }
    return stored.isEmpty();
  }

  /**
   * True when the combination can be keyed and stored exactly as read: every attribute id resolved
   * to one non-blank name and one non-blank value, and the key fits the column.
   */
  static boolean storable(RemoteSku sku) {
    if (sku.attributeIds() == null
        || sku.attributes() == null
        || sku.attributes().size() != sku.attributeIds().size()) {
      return false;
    }
    for (ItemAttribute attribute : sku.attributes()) {
      if (attribute == null
          || attribute.name() == null
          || attribute.name().isBlank()
          || attribute.value() == null
          || attribute.value().isBlank()) {
        return false;
      }
    }
    String key = ProductSkuKey.of(sku.attributes());
    return !key.isEmpty() && key.length() <= ProductSkuKey.MAX_LENGTH;
  }
}
