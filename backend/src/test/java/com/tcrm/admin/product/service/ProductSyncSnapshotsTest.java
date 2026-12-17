package com.tcrm.admin.product.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.tcrm.admin.product.api.WeidianItemSyncApi;
import com.tcrm.admin.product.api.WeidianItemSyncApi.ItemAttribute;
import com.tcrm.admin.product.api.WeidianItemSyncApi.RemoteItem;
import com.tcrm.admin.product.api.WeidianItemSyncApi.RemoteSku;
import com.tcrm.admin.product.model.ProductSkuDO;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The baseline written from a read item, and how a later read compares with it (ADR-041 §9 row 3).
 */
class ProductSyncSnapshotsTest {
  private static final long SHOP_ID = 3L;
  private static final JsonMapper JSON = JsonMapper.builder().build();

  @Test
  void shouldStoreOnlyTheFieldsWeidianReturned() {
    RemoteItem nameOnly = item("t169_只有名称", null, null, null, null, null);

    JsonNode baseline = JSON.readTree(ProductSyncSnapshots.of(nameOnly, List.of()));

    assertThat(baseline.propertyNames())
        .containsExactlyInAnyOrder("name", ProductSyncSnapshots.SKUS_ABSENT);
    assertThat(ProductSyncSnapshots.incompleteModels(baseline.toString())).isFalse();
  }

  @Test
  void shouldMarkAReadWithoutTheSkusFieldAsComplete_forANoModelProduct() {
    RemoteItem noSkus =
        item("t1217_无型号", "20.00", List.of("https://img.test/a.jpg"), 0, true, null);

    String baseline = ProductSyncSnapshots.of(noSkus, List.of());

    assertThat(baseline).contains("\"skusAbsent\":true");
    assertThat(baseline).doesNotContain("\"incompleteModels\"");
    assertThat(ProductSyncSnapshots.incompleteModels(baseline)).isFalse();
  }

  @Test
  void shouldStoreStock_whenTheResponseHasNoSkusFieldAndReturnsStock() {
    RemoteItem noSkus =
        item("t184_无型号有库存", "20.00", List.of("https://img.test/a.jpg"), 7, true, null);

    String baseline = ProductSyncSnapshots.of(noSkus, List.of());

    assertThat(baseline).contains("\"skusAbsent\":true", "\"stock\":7");
    assertThat(baseline).doesNotContain("\"incompleteModels\"");
    assertThat(ProductSyncSnapshots.incompleteModels(baseline)).isFalse();
    assertThat(ProductSyncSnapshots.matchesBaseline(baseline, noSkus)).isTrue();
    assertThat(
            ProductSyncSnapshots.matchesBaseline(
                baseline,
                item("t184_无型号有库存", "20.00", List.of("https://img.test/a.jpg"), 4, true, null)))
        .isFalse();
    assertThat(
            ProductSyncSnapshots.matchesBaselineIgnoringStock(
                baseline,
                item("t184_无型号有库存", "20.00", List.of("https://img.test/a.jpg"), 4, true, null)))
        .isTrue();
  }

  @Test
  void shouldNotStoreStock_whenTheResponseHasNoSkusFieldAndNoStock() {
    RemoteItem noSkus = item("t184_无型号缺库存", "20.00", null, null, true, null);

    String baseline = ProductSyncSnapshots.of(noSkus, List.of());

    assertThat(baseline).contains("\"skusAbsent\":true").doesNotContain("\"stock\"");
    assertThat(ProductSyncSnapshots.incompleteModels(baseline)).isFalse();
  }

  @Test
  void shouldStoreStock_whenAnExplicitEmptySkuListHasStock() {
    RemoteItem empty =
        item("t184_空型号有库存", "20.00", List.of("https://img.test/a.jpg"), 6, true, List.of());

    String baseline = ProductSyncSnapshots.of(empty, List.of());

    assertThat(baseline).contains("\"incompleteModels\":false", "\"skus\":[]", "\"stock\":6");
    assertThat(ProductSyncSnapshots.incompleteModels(baseline)).isFalse();
  }

  @Test
  void shouldNotStoreItemStock_whenTheResponseHasModels() {
    RemoteItem withSkus =
        item(
            "t184_带型号", "20.00", List.of("https://img.test/a.jpg"), 9, true, List.of(sku("红色", 3)));

    String baseline = ProductSyncSnapshots.of(withSkus, List.of());

    assertThat(JSON.readTree(baseline).has("stock")).isFalse();
    assertThat(baseline).contains("\"incompleteModels\":false", "\"attrKey\":\"颜色:红色\"");
  }

  @Test
  void shouldTreatAnExplicitEmptySkuListAsComplete() {
    RemoteItem empty =
        item("t1217_空型号", "20.00", List.of("https://img.test/a.jpg"), 0, true, List.of());

    String baseline = ProductSyncSnapshots.of(empty, List.of());

    assertThat(baseline).contains("\"incompleteModels\":false", "\"skus\":[]");
    assertThat(ProductSyncSnapshots.incompleteModels(baseline)).isFalse();
  }

  @Test
  void shouldMarkModelsIncomplete_whenAttrListCannotNameTheSkus() {
    List<RemoteSku> unresolved = new java.util.ArrayList<>();
    for (int index = 0; index < 24; index++) {
      unresolved.add(
          new RemoteSku(
              9000L + index, List.of(101L + index), List.of(), new BigDecimal("20.00"), 5));
    }
    RemoteItem remote =
        item("t1217_缺属性定义", "20.00", List.of("https://img.test/a.jpg"), null, true, unresolved);

    String baseline = ProductSyncSnapshots.of(remote, List.of());

    assertThat(baseline)
        .contains("\"incompleteModels\":true", "\"readCount\":24", "\"readStock\":120")
        .doesNotContain("\"skus\"");
    assertThat(ProductSyncSnapshots.incompleteModels(baseline)).isTrue();
  }

  @Test
  void shouldKeepModelsComplete_whenTheSkusResolveTheirAttributes() {
    RemoteSku red =
        new RemoteSku(
            9001L,
            List.of(101L),
            List.of(new ItemAttribute("颜色", "红色")),
            new BigDecimal("20.00"),
            3);
    RemoteItem remote =
        item("t1217_正常属性", "20.00", List.of("https://img.test/a.jpg"), null, true, List.of(red));

    String baseline = ProductSyncSnapshots.of(remote, List.of());

    assertThat(baseline).contains("\"incompleteModels\":false", "\"attrKey\":\"颜色:红色\"");
    assertThat(ProductSyncSnapshots.incompleteModels(baseline)).isFalse();
  }

  @Test
  void shouldKeepTheProtection_whenTheResponseOmitsSkusForAnExistingModelProduct() {
    ProductSkuDO existing = new ProductSkuDO();
    existing.setAttrKey("颜色:红色");
    RemoteItem noSkus =
        item("t1217_已有型号", "20.00", List.of("https://img.test/a.jpg"), 0, true, null);

    String baseline = ProductSyncSnapshots.of(noSkus, List.of(existing));

    assertThat(baseline)
        .contains("\"incompleteModels\":true")
        .doesNotContain("\"skusAbsent\"", "\"stock\"");
    assertThat(ProductSyncSnapshots.incompleteModels(baseline)).isTrue();
    assertThat(ProductSyncSnapshots.effectiveStock(noSkus, List.of(existing))).isNull();
  }

  @Test
  void classifiesEverySkusShapeAgainstTheSystemModelRows() {
    ProductSkuDO existing = new ProductSkuDO();
    existing.setAttrKey("颜色:红色");
    RemoteItem absent = item("t184_缺字段", "20.00", null, 7, true, null);
    RemoteItem empty = item("t184_空列表", "20.00", null, 7, true, List.of());
    RemoteItem withModels = item("t184_有型号", "20.00", null, 9, true, List.of(sku("红色", 3)));

    assertThat(ProductSyncSnapshots.modelState(absent, List.of()))
        .isEqualTo(ProductSyncSnapshots.ModelState.NO_MODELS);
    assertThat(ProductSyncSnapshots.modelState(absent, List.of(existing)))
        .isEqualTo(ProductSyncSnapshots.ModelState.INCOMPLETE);
    assertThat(ProductSyncSnapshots.modelState(empty, List.of()))
        .isEqualTo(ProductSyncSnapshots.ModelState.NO_MODELS);
    assertThat(ProductSyncSnapshots.modelState(empty, List.of(existing)))
        .isEqualTo(ProductSyncSnapshots.ModelState.NO_MODELS);
    assertThat(ProductSyncSnapshots.modelState(withModels, List.of()))
        .isEqualTo(ProductSyncSnapshots.ModelState.MODELS);
    assertThat(ProductSyncSnapshots.modelState(withModels, List.of(existing)))
        .isEqualTo(ProductSyncSnapshots.ModelState.MODELS);

    assertThat(ProductSyncSnapshots.pushesItemStock(absent, List.of())).isTrue();
    assertThat(ProductSyncSnapshots.pushesItemStock(absent, List.of(existing))).isFalse();
    assertThat(ProductSyncSnapshots.pushesItemStock(empty, List.of())).isTrue();
    assertThat(ProductSyncSnapshots.pushesItemStock(empty, List.of(existing))).isFalse();
    assertThat(ProductSyncSnapshots.pushesItemStock(withModels, List.of())).isFalse();
    assertThat(ProductSyncSnapshots.effectiveStock(absent, List.of())).isEqualTo(7);
    assertThat(ProductSyncSnapshots.effectiveStock(absent, List.of(existing))).isNull();
    assertThat(ProductSyncSnapshots.effectiveStock(empty, List.of())).isEqualTo(7);
    assertThat(ProductSyncSnapshots.effectiveStock(empty, List.of(existing))).isEqualTo(7);
    assertThat(ProductSyncSnapshots.effectiveStock(withModels, List.of(existing))).isNull();
  }

  @Test
  void shouldTreatAnExplicitEmptySkuListAsNoModelsEvenWhenTheSystemHasRows() {
    ProductSkuDO existing = new ProductSkuDO();
    existing.setAttrKey("颜色:红色");
    RemoteItem empty =
        item("t184_空列表有行", "20.00", List.of("https://img.test/a.jpg"), 6, true, List.of());

    String baseline = ProductSyncSnapshots.of(empty, List.of(existing));

    assertThat(baseline)
        .contains("\"incompleteModels\":false", "\"skus\":[]", "\"stock\":6")
        .doesNotContain("\"skusAbsent\"");
  }

  @Test
  void shouldDetectModelsAppearing_whenTheBaselineWasSkusAbsent() {
    RemoteItem modelLess =
        item("t184_原无型号", "20.00", List.of("https://img.test/a.jpg"), 5, true, null);
    String baseline = ProductSyncSnapshots.of(modelLess, List.of());
    RemoteItem nowWithModels =
        item(
            "t184_原无型号",
            "20.00",
            List.of("https://img.test/a.jpg"),
            null,
            true,
            List.of(sku("红色", 3)));

    assertThat(ProductSyncSnapshots.matchesBaseline(baseline, nowWithModels)).isFalse();
    assertThat(ProductSyncSnapshots.matchesBaselineIgnoringStock(baseline, nowWithModels))
        .isFalse();
    assertThat(ProductSyncSnapshots.changedFields(baseline, nowWithModels, false))
        .containsExactly("skus");
    assertThat(
            ProductSyncSnapshots.matchesBaseline(
                baseline, item("t184_原无型号", "20.00", null, 5, true, List.of())))
        .isTrue();
  }

  @Test
  void shouldNotTreatAMissingSkusFieldAsRemovedModels_whenTheBaselineHadModels() {
    String baseline = ProductSyncSnapshots.of(itemWithSkus(List.of(sku("红色", 10))), List.of());
    RemoteItem noSkus = item("t169_带型号", null, null, null, true, null);

    assertThat(ProductSyncSnapshots.matchesBaseline(baseline, noSkus)).isTrue();
    assertThat(ProductSyncSnapshots.changedFields(baseline, noSkus, false)).isEmpty();
    assertThat(ProductSyncSnapshots.matchesBaseline(baseline, itemWithSkus(List.of()))).isFalse();
    assertThat(ProductSyncSnapshots.changedFields(baseline, itemWithSkus(List.of()), false))
        .containsExactly("skus");
  }

  @Test
  void shouldKeepTheLegacyFallback_whenAnOldSnapshotHasNoNewMarker() {
    assertThat(ProductSyncSnapshots.incompleteModels("{\"name\":\"t1217_旧异常快照\"}")).isTrue();
    assertThat(ProductSyncSnapshots.incompleteModels("{\"stock\":0,\"skus\":[]}")).isTrue();
    assertThat(
            ProductSyncSnapshots.incompleteModels("{\"name\":\"t1217_旧\",\"stock\":0,\"skus\":[]}"))
        .isTrue();
    assertThat(
            ProductSyncSnapshots.incompleteModels("{\"name\":\"t1217_旧\",\"stock\":5,\"skus\":[]}"))
        .isFalse();
  }

  @Test
  void shouldKeepAnEmptyImageList_whenTheItemReallyHasNoImages() {
    RemoteItem noImages = item("t169_无图", null, List.of(), 10, true, List.of());

    JsonNode baseline = JSON.readTree(ProductSyncSnapshots.of(noImages, List.of()));

    assertThat(baseline.get("images").isArray()).isTrue();
    assertThat(baseline.get("images")).isEmpty();
  }

  @Test
  void shouldSkipFieldsTheReadDidNotCarry_whenComparingWithTheBaseline() {
    String baseline =
        ProductSyncSnapshots.of(
            item("t169_系统名", "20.00", List.of("https://img.test/a.jpg"), 10, true, List.of()),
            List.of());
    RemoteItem partial = item(null, null, null, null, null, null);

    assertThat(ProductSyncSnapshots.matchesBaseline(baseline, partial)).isTrue();
  }

  @Test
  void shouldStillDetectAChangeOfAFieldThatWasRead() {
    String baseline =
        ProductSyncSnapshots.of(
            item("t169_系统名", "20.00", List.of("https://img.test/a.jpg"), 10, true, List.of()),
            List.of());

    assertThat(
            ProductSyncSnapshots.matchesBaseline(
                baseline, item("t169_微店名", null, null, null, null, List.of())))
        .isFalse();
    assertThat(
            ProductSyncSnapshots.matchesBaseline(
                baseline,
                item(null, null, List.of("https://img.test/b.jpg"), null, null, List.of())))
        .isFalse();
    assertThat(
            ProductSyncSnapshots.matchesBaseline(
                baseline, item(null, "11.00", null, null, null, List.of())))
        .isFalse();
    assertThat(
            ProductSyncSnapshots.matchesBaseline(
                baseline, item(null, null, null, 11, null, List.of())))
        .isFalse();
    assertThat(
            ProductSyncSnapshots.matchesBaseline(
                baseline, item(null, null, null, null, false, List.of())))
        .isFalse();
  }

  private static RemoteItem item(
      String name,
      String price,
      List<String> images,
      Integer stock,
      Boolean onSale,
      List<RemoteSku> skus) {
    return new RemoteItem(
        SHOP_ID,
        "9001",
        name,
        price == null ? null : new BigDecimal(price),
        images,
        onSale,
        stock,
        skus,
        true,
        null);
  }

  @Test
  void shouldTreatNullAndEmptyArrayFieldsOfAnOlderSnapshotAsNotRead() {
    // Task 168 stored null / [] for fields its read did not return. After the upgrade the first
    // comparison must not report a change that would become a false conflict.
    String legacy =
        "{\"name\":null,\"images\":[],\"price\":null,\"stock\":null,\"status\":null,"
            + "\"skus\":[]}";
    RemoteItem current =
        item("t171_名称", "20.00", List.of("https://img.test/a.jpg"), 4, false, List.of());

    assertThat(ProductSyncSnapshots.matchesBaseline(legacy, current)).isTrue();
    assertThat(ProductSyncSnapshots.matchesBaselineIgnoringStock(legacy, current)).isTrue();
  }

  @Test
  void shouldTreatAStockOnlyChangeAsUnchanged_whenComparingForTheWeidianFlow() {
    RemoteItem before = item("t169_名称", "20.00", null, 10, true, List.of());
    String baseline = ProductSyncSnapshots.of(before, List.of());
    RemoteItem after = item("t169_名称", "20.00", null, 4, true, List.of());

    assertThat(ProductSyncSnapshots.matchesBaseline(baseline, after)).isFalse();
    assertThat(ProductSyncSnapshots.matchesBaselineIgnoringStock(baseline, after)).isTrue();
  }

  @Test
  void shouldTreatASkuStockOnlyChangeAsUnchanged_whenComparingForTheWeidianFlow() {
    String baseline = ProductSyncSnapshots.of(itemWithSku("20.00", 3), List.of());
    RemoteItem stockChanged = itemWithSku("20.00", 1);

    assertThat(ProductSyncSnapshots.matchesBaseline(baseline, stockChanged)).isFalse();
    assertThat(ProductSyncSnapshots.matchesBaselineIgnoringStock(baseline, stockChanged)).isTrue();
  }

  @Test
  void shouldStillDetectASkuPriceChange_whenIgnoringStock() {
    String baseline = ProductSyncSnapshots.of(itemWithSku("20.00", 3), List.of());

    assertThat(ProductSyncSnapshots.matchesBaselineIgnoringStock(baseline, itemWithSku("21.00", 3)))
        .isFalse();
  }

  @Test
  void shouldDetectAddedAndRemovedModelsAsSkusChanged() {
    RemoteSku red = sku("红色", 10);
    RemoteSku blue = sku("蓝色", 11);
    String baseline = ProductSyncSnapshots.of(itemWithSkus(List.of(red)), List.of());

    RemoteItem added = itemWithSkus(List.of(red, blue));
    RemoteItem removed = itemWithSkus(List.of());
    RemoteItem unchanged = itemWithSkus(List.of(red));

    assertThat(ProductSyncSnapshots.matchesBaseline(baseline, added)).isFalse();
    assertThat(ProductSyncSnapshots.matchesBaseline(baseline, removed)).isFalse();
    assertThat(ProductSyncSnapshots.changedFields(baseline, added, false)).containsExactly("skus");
    assertThat(ProductSyncSnapshots.changedFields(baseline, removed, false))
        .containsExactly("skus");
    assertThat(ProductSyncSnapshots.matchesBaseline(baseline, unchanged)).isTrue();
  }

  @Test
  void shouldStoreTheReadAttrList_andReadItBackForTheNextParse() {
    String attrList =
        "[{\"attrTitle\":\"颜色\",\"attrValues\":[{\"attrId\":101,\"attrValue\":\"红色\"}]}]";
    RemoteItem item =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t180_带属性列表",
            null,
            null,
            true,
            null,
            List.of(
                new RemoteSku(
                    9001L,
                    List.of(101L),
                    List.of(new ItemAttribute("颜色", "红色")),
                    new BigDecimal("20.00"),
                    3)),
            true,
            null,
            attrList);

    String baseline = ProductSyncSnapshots.of(item, List.of());

    assertThat(JSON.readTree(baseline).get("attrList").isArray()).isTrue();
    assertThat(ProductSyncSnapshots.knownAttrList(baseline))
        .contains("\"attrId\":101")
        .contains("\"attrValue\":\"红色\"");
  }

  @Test
  void shouldNotTreatAnEmptyDetailAsAChange_whenThereWasNoDetailSnapshot() {
    assertThat(ProductSyncSnapshots.detailChanged(null, List.of())).isFalse();
    assertThat(
            ProductSyncSnapshots.detailChanged(
                null, List.of(new WeidianItemSyncApi.DetailContent(1, null, null, "t", null, 1))))
        .isTrue();
  }

  @Test
  void shouldTreatAnOlderSnapshotWithoutAttrList_asUnknown() {
    assertThat(ProductSyncSnapshots.knownAttrList("{\"name\":\"t168_旧快照\"}")).isNull();
    assertThat(ProductSyncSnapshots.knownAttrList(null)).isNull();
  }

  @Test
  void shouldTreatMissingSkusWithModelEvidenceAsIncomplete() {
    RemoteItem withEvidence =
        new RemoteItem(
            SHOP_ID,
            "9001",
            "t184_缺型号列表",
            null,
            List.of("https://img.test/a.jpg"),
            true,
            96,
            null,
            true,
            null,
            "[{\"attrTitle\":\"颜色\",\"attrValues\":[{\"attrId\":101,\"attrValue\":\"红色\"}]}]",
            null,
            true);

    assertThat(ProductSyncSnapshots.modelState(withEvidence, List.of()))
        .isEqualTo(ProductSyncSnapshots.ModelState.INCOMPLETE);
    assertThat(ProductSyncSnapshots.pushesItemStock(withEvidence, List.of())).isFalse();
    assertThat(ProductSyncSnapshots.effectiveStock(withEvidence, List.of())).isNull();
    String baseline = ProductSyncSnapshots.of(withEvidence, List.of());
    assertThat(baseline)
        .contains("\"incompleteModels\":true", "\"modelsIndicated\":true")
        .doesNotContain("\"skusAbsent\"", "\"stock\"");
    assertThat(ProductSyncSnapshots.incompleteModels(baseline)).isTrue();
    assertThat(ProductSyncSnapshots.incompleteReason(baseline))
        .isEqualTo(WeidianItemSyncApi.SKUS_READ_ANOMALY);
  }

  @Test
  void shouldKeepTrueModelLessItemAsNoModels() {
    RemoteItem plain = item("t184_真无型号", "0.01", List.of("https://img.test/a.jpg"), 9, true, null);

    assertThat(ProductSyncSnapshots.modelState(plain, List.of()))
        .isEqualTo(ProductSyncSnapshots.ModelState.NO_MODELS);
    String baseline = ProductSyncSnapshots.of(plain, List.of());
    assertThat(baseline).contains("\"skusAbsent\":true", "\"stock\":9");
    assertThat(ProductSyncSnapshots.incompleteModels(baseline)).isFalse();
    assertThat(ProductSyncSnapshots.incompleteReason(baseline))
        .isEqualTo(WeidianItemSyncApi.ATTRIBUTE_READ_ANOMALY);
  }

  @Test
  void shouldReplaceOnlyStatusInTheBaseline() {
    String baseline =
        "{\"name\":\"t1217_缺属性\",\"images\":[\"https://img.test/a.jpg\"],"
            + "\"status\":1,\"incompleteModels\":true,\"modelsIndicated\":true}";

    String updated = ProductSyncSnapshots.withStatus(baseline, 0);

    JsonNode node = JSON.readTree(updated);
    assertThat(node.get("status").asInt()).isZero();
    assertThat(node.get("name").asText()).isEqualTo("t1217_缺属性");
    assertThat(node.get("incompleteModels").asBoolean()).isTrue();
    assertThat(node.get("modelsIndicated").asBoolean()).isTrue();
    assertThat(node.has("skus")).isFalse();
    assertThat(node.has("stock")).isFalse();
  }

  private static RemoteSku sku(String color, int stock) {
    return new RemoteSku(
        9000L + stock,
        List.of(stock == 10 ? 101L : 102L),
        List.of(new ItemAttribute("颜色", color)),
        new BigDecimal("20.00"),
        stock);
  }

  private static RemoteItem itemWithSkus(List<RemoteSku> skus) {
    return new RemoteItem(SHOP_ID, "9001", "t169_带型号", null, null, true, null, skus, true, null);
  }

  private static RemoteItem itemWithSku(String price, int stock) {
    RemoteSku sku =
        new RemoteSku(
            null,
            List.of(101L),
            List.of(new ItemAttribute("颜色", "红色")),
            new BigDecimal(price),
            stock);
    return new RemoteItem(
        SHOP_ID, "9001", "t169_带型号", null, null, true, null, List.of(sku), true, null);
  }
}
