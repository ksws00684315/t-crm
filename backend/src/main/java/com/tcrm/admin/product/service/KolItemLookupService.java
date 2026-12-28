package com.tcrm.admin.product.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.tcrm.admin.product.api.KolItemApi;
import com.tcrm.admin.product.api.KolItemLinkCodeDTO;
import com.tcrm.admin.product.api.KolItemLinkDTO;
import com.tcrm.admin.product.api.KolItemRefDTO;
import com.tcrm.admin.product.api.KolMappingEvidenceDTO;
import com.tcrm.admin.product.mapper.KolItemMapper;
import com.tcrm.admin.product.mapper.ProductMapper;
import com.tcrm.admin.product.model.KolItemDO;
import com.tcrm.admin.product.model.KolItemLinkRow;
import com.tcrm.admin.product.model.KolLatestMappingRow;
import com.tcrm.admin.product.model.ProductDO;
import com.tcrm.admin.shared.PageResult;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** Kol item mapping facade for other modules (task 06 link index, link list, click attribution). */
@Service
public class KolItemLookupService implements KolItemApi {
  /** Exclusive-item ID lookups per query; a rebuild sweep bucket can hold tens of thousands. */
  private static final int ITEM_CHECK_BATCH = 500;

  private final KolItemMapper items;
  private final ProductMapper products;

  public KolItemLookupService(KolItemMapper items, ProductMapper products) {
    this.items = items;
    this.products = products;
  }

  @Override
  public List<KolItemLinkDTO> listCurrentLinksByKol(Long kolId) {
    return toDtos(items.listCurrentLinksByKol(kolId));
  }

  @Override
  public List<KolItemLinkDTO> listCurrentLinksByKolAndShop(Long kolId, Long shopId) {
    return toDtos(items.listCurrentLinksByKolAndShop(kolId, shopId));
  }

  @Override
  public List<KolItemLinkDTO> listCurrentLinksByProduct(Long productId) {
    return toDtos(items.listCurrentLinksByProduct(productId));
  }

  @Override
  public List<Long> pageKolIdsWithCurrentProduct(Long productId, Long afterKolId, int limit) {
    return items.pageKolIdsWithCurrentProduct(productId, afterKolId, limit);
  }

  @Override
  public List<Long> pageKolIdsWithCurrentShop(Long shopId, Long afterKolId, int limit) {
    return items.pageKolIdsWithCurrentShop(shopId, afterKolId, limit);
  }

  @Override
  public KolItemLinkDTO getCurrentLink(Long kolId, Long productId) {
    KolItemLinkRow row = items.getCurrentLink(kolId, productId);
    return row == null ? null : toDto(row);
  }

  @Override
  public PageResult<KolItemLinkDTO> pageCurrentLinksByKol(
      Long kolId, String productCode, int page, int size) {
    String code =
        productCode == null || productCode.isBlank()
            ? null
            : productCode.strip().toUpperCase(Locale.ROOT);
    var result = items.pageCurrentLinksByKol(new Page<>(page, size), kolId, code);
    return new PageResult<>(toDtos(result.getRecords()), result.getTotal(), page, size);
  }

  @Override
  public String getProductCode(Long productId) {
    ProductDO product = products.selectById(productId);
    return product == null ? null : product.getProductCode();
  }

  @Override
  public List<String> listItemIdsByKolProduct(Long kolId, Long productId) {
    return items.listItemIdsByKolProduct(kolId, productId);
  }

  @Override
  public List<String> listItemIdsByKol(Long kolId) {
    return items.listItemIdsByKol(kolId);
  }

  @Override
  public Set<String> filterCurrentItemIds(Collection<String> weidianItemIds) {
    if (weidianItemIds == null || weidianItemIds.isEmpty()) {
      return Set.of();
    }
    Set<String> current = new HashSet<>();
    List<String> all = List.copyOf(weidianItemIds);
    for (int from = 0; from < all.size(); from += ITEM_CHECK_BATCH) {
      current.addAll(
          items.filterCurrentItemIds(
              all.subList(from, Math.min(all.size(), from + ITEM_CHECK_BATCH))));
    }
    return current;
  }

  @Override
  public List<KolItemRefDTO> listRefsByIds(Collection<Long> kolItemIds) {
    if (kolItemIds == null || kolItemIds.isEmpty()) {
      return List.of();
    }
    return items
        .selectList(
            new LambdaQueryWrapper<KolItemDO>()
                .select(
                    KolItemDO::getId,
                    KolItemDO::getKolId,
                    KolItemDO::getProductId,
                    KolItemDO::getTenantId)
                .in(KolItemDO::getId, kolItemIds))
        .stream()
        .map(
            row ->
                new KolItemRefDTO(
                    row.getId(), row.getKolId(), row.getProductId(), row.getTenantId()))
        .toList();
  }

  private static List<KolItemLinkDTO> toDtos(List<KolItemLinkRow> rows) {
    return rows.stream().map(KolItemLookupService::toDto).toList();
  }

  static KolItemLinkDTO toDto(KolItemLinkRow row) {
    // A null product status means the mapping has no original product (task 26): there is no
    // on-shelf state to check, so only the KOL and the shop decide usability.
    boolean productOnSale =
        row.getProductStatus() == null || Integer.valueOf(1).equals(row.getProductStatus());
    return new KolItemLinkDTO(
        row.getKolItemId(),
        row.getKolId(),
        row.getProductId(),
        row.getProductCode(),
        row.getProductName(),
        row.getShopId(),
        row.getWeidianItemId(),
        productOnSale,
        Integer.valueOf(1).equals(row.getShopStatus()));
  }

  @Override
  public List<KolItemLinkCodeDTO> listLinkCodesByIds(Collection<Long> kolItemIds) {
    if (kolItemIds == null || kolItemIds.isEmpty()) {
      return List.of();
    }
    return items
        .selectList(
            new LambdaQueryWrapper<KolItemDO>()
                .select(KolItemDO::getId, KolItemDO::getLinkCode)
                .in(KolItemDO::getId, kolItemIds))
        .stream()
        .map(row -> new KolItemLinkCodeDTO(row.getId(), row.getLinkCode()))
        .toList();
  }

  @Override
  public boolean hasOpenMappings(Long kolId) {
    return items.exists(
        new LambdaQueryWrapper<KolItemDO>()
            .eq(KolItemDO::getKolId, kolId)
            .isNull(KolItemDO::getValidTo));
  }

  @Override
  public Map<Long, Instant> latestCurrentMappingTimeByKol(Collection<Long> kolIds) {
    if (kolIds == null || kolIds.isEmpty()) {
      return Map.of();
    }
    return items.maxCurrentCreateTimeByKol(kolIds).stream()
        .collect(
            Collectors.toMap(
                KolLatestMappingRow::getKolId, KolLatestMappingRow::getLatestCreateTime));
  }

  /**
   * Every open mapping ({@code valid_to IS NULL}) of the KOL, including mappings whose original
   * product or shop was soft-deleted. Package-private: used by cleanup detail creation so the
   * detail rows match {@link #closeCurrentMappingsForKol} one-to-one.
   */
  List<KolItemDO> listOpenItemsByKol(long kolId) {
    return items.selectList(
        new LambdaQueryWrapper<KolItemDO>()
            .select(KolItemDO::getId, KolItemDO::getShopId, KolItemDO::getWeidianItemId)
            .eq(KolItemDO::getKolId, kolId)
            .isNull(KolItemDO::getValidTo));
  }

  @Override
  public int closeCurrentMappingsForKol(Long kolId, Instant at, Long actorId) {
    if (kolId == null || at == null) {
      return 0;
    }
    return items.closeCurrentByKol(kolId, at, actorId);
  }

  @Override
  public List<KolMappingEvidenceDTO> listMappingsByIds(Collection<Long> kolItemIds) {
    if (kolItemIds == null || kolItemIds.isEmpty()) {
      return List.of();
    }
    return withProducts(
        items
            .selectList(new LambdaQueryWrapper<KolItemDO>().in(KolItemDO::getId, kolItemIds))
            .stream()
            .toList());
  }

  @Override
  public List<KolMappingEvidenceDTO> listMappingsByShopItem(Long shopId, String weidianItemId) {
    if (shopId == null || weidianItemId == null || weidianItemId.isBlank()) {
      return List.of();
    }
    return withProducts(
        items
            .selectList(
                new LambdaQueryWrapper<KolItemDO>()
                    .eq(KolItemDO::getShopId, shopId)
                    .eq(KolItemDO::getWeidianItemId, weidianItemId))
            .stream()
            .toList());
  }

  /** Attaches original-product code and name; a deleted product leaves them null. */
  private List<KolMappingEvidenceDTO> withProducts(List<KolItemDO> rows) {
    Set<Long> productIds = new HashSet<>();
    for (var row : rows) {
      if (row.getProductId() != null) {
        productIds.add(row.getProductId());
      }
    }
    Map<Long, ProductDO> byId =
        productIds.isEmpty()
            ? Map.of()
            : products
                .selectList(new LambdaQueryWrapper<ProductDO>().in(ProductDO::getId, productIds))
                .stream()
                .collect(Collectors.toMap(ProductDO::getId, Function.identity()));
    return rows.stream()
        .map(
            row -> {
              ProductDO product = row.getProductId() == null ? null : byId.get(row.getProductId());
              return new KolMappingEvidenceDTO(
                  row.getId(),
                  row.getKolId(),
                  row.getProductId(),
                  product == null ? null : product.getProductCode(),
                  product == null ? null : product.getName(),
                  row.getShopId(),
                  row.getWeidianItemId(),
                  row.getValidFrom(),
                  row.getValidTo());
            })
        .toList();
  }
}
