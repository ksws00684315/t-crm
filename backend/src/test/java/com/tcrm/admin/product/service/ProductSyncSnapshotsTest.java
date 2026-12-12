package com.tcrm.admin.product.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.tcrm.admin.product.api.WeidianItemSyncApi.RemoteItem;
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

    assertThat(baseline.propertyNames()).containsExactly("name");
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
      List<com.tcrm.admin.product.api.WeidianItemSyncApi.RemoteSku> skus) {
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
}
