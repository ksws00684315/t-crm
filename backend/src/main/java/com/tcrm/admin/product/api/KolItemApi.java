package com.tcrm.admin.product.api;

import com.tcrm.admin.shared.PageResult;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Read access to kol item mappings for other modules (task 06): the {@code link} module builds the
 * Redis link index and the link list from current mappings, and resolves click events to mappings.
 * Only current mappings ({@code valid_to IS NULL}) of undeleted products and shops are returned by
 * the {@code *CurrentLink*} methods.
 */
public interface KolItemApi {
  /**
   * True when the KOL has at least one open mapping ({@code valid_to IS NULL}) in {@code
   * crm_kol_item}, even if its original product or shop was soft-deleted. Unlike the {@code
   * *CurrentLink*} methods, no product or shop join/filter is applied; this matches the rows that
   * {@link #closeCurrentMappingsForKol} closes. Unknown IDs return false.
   */
  boolean hasOpenMappings(Long kolId);

  /**
   * Returns the latest creation time ({@code MAX(create_time)}) among each requested KOL's current
   * mappings ({@code valid_to IS NULL}, regardless of whether the original product or shop was
   * soft-deleted — the same rows {@link #closeCurrentMappingsForKol} closes). KOLs without any
   * current mapping have no entry in the returned map. An empty collection returns an empty map
   * without querying. Used by idle cleanup so a freshly created mapping restarts the idle clock and
   * KOLs with no current mapping never auto-clean.
   */
  Map<Long, Instant> latestCurrentMappingTimeByKol(Collection<Long> kolIds);

  /**
   * Returns all current mappings of the KOL (at most about 20,000) in no particular order.
   *
   * @param kolId KOL ID; unknown IDs return an empty list
   */
  List<KolItemLinkDTO> listCurrentLinksByKol(Long kolId);

  /**
   * Returns the current mappings of the KOL whose exclusive item belongs to the shop.
   *
   * @param kolId KOL ID
   * @param shopId shop of the exclusive item ({@code crm_kol_item.shop_id})
   */
  List<KolItemLinkDTO> listCurrentLinksByKolAndShop(Long kolId, Long shopId);

  /**
   * Returns all current mappings of the original product (at most about 500).
   *
   * @param productId original product ID
   */
  List<KolItemLinkDTO> listCurrentLinksByProduct(Long productId);

  /**
   * Pages KOL ids that have a current mapping of the original product, in ascending id order. Used
   * to refresh the link index without loading every mapping of a popular product at once.
   *
   * @param productId original product ID
   * @param afterKolId exclusive lower bound; null starts at the first id
   * @param limit maximum number of ids (positive)
   */
  List<Long> pageKolIdsWithCurrentProduct(Long productId, Long afterKolId, int limit);

  /**
   * Pages KOL ids that have a current mapping whose exclusive item belongs to the shop, in
   * ascending id order.
   *
   * @param shopId shop of the exclusive item ({@code crm_kol_item.shop_id})
   * @param afterKolId exclusive lower bound; null starts at the first id
   * @param limit maximum number of ids (positive)
   */
  List<Long> pageKolIdsWithCurrentShop(Long shopId, Long afterKolId, int limit);

  /**
   * Returns the current mapping of the KOL and original product, or null when there is none.
   *
   * @param kolId KOL ID
   * @param productId original product ID
   */
  KolItemLinkDTO getCurrentLink(Long kolId, Long productId);

  /**
   * Pages the current mappings of the KOL ordered by original product code (then ID).
   *
   * @param kolId KOL ID
   * @param productCode exact original product code (case-insensitive), or null for all
   * @param page page number starting at 1
   * @param size page size (1..100)
   */
  PageResult<KolItemLinkDTO> pageCurrentLinksByKol(
      Long kolId, String productCode, int page, int size);

  /**
   * Returns the original product code of an undeleted or deleted product, or null when the ID is
   * unknown. Used to remove the link index field once a mapping is closed.
   *
   * @param productId original product ID
   */
  String getProductCode(Long productId);

  /**
   * Returns the mappings (current or closed) with these IDs; unknown IDs are skipped. An empty
   * collection returns an empty list without querying.
   *
   * @param kolItemIds {@code crm_kol_item.id} values
   */
  List<KolItemRefDTO> listRefsByIds(Collection<Long> kolItemIds);

  /**
   * Exclusive item IDs of every mapping (current and closed) of the KOL and original product (task
   * 11 §4.4). The link index drops a {@code linkitem} field for each of them before writing the
   * current one, so a replaced or closed mapping leaves no stale field.
   */
  List<String> listItemIdsByKolProduct(Long kolId, Long productId);

  /**
   * Exclusive item IDs of every mapping (current and closed) of the KOL (task 11 §4.4). The link
   * index drops all of the KOL's {@code linkitem} fields before rewriting the current ones.
   */
  List<String> listItemIdsByKol(Long kolId);

  /**
   * The subset of exclusive item IDs that still has a current mapping of any KOL (task 11 §4.4).
   * The full rebuild checks every orphan candidate against the database before deleting, so a
   * mapping committed while the rebuild runs is never dropped. An empty collection returns an empty
   * set without querying.
   */
  Set<String> filterCurrentItemIds(Collection<String> weidianItemIds);

  /**
   * Ends every current exclusive-item mapping of the KOL ({@code valid_to = at}). Used by idle-KOL
   * cleanup (task 25a review); does not touch soft-deleted KOLs elsewhere.
   *
   * @param kolId crm_kol.id
   * @param at closing instant written to valid_to / update_time
   * @param actorId update_by; null for system jobs
   * @return number of mappings closed
   */
  int closeCurrentMappingsForKol(Long kolId, Instant at, Long actorId);

  /**
   * Returns the mappings (current and closed) with these IDs, with validity windows and original
   * product fields (task 40: order chain). Unknown IDs are skipped; an empty collection returns an
   * empty list without querying.
   *
   * @param kolItemIds {@code crm_kol_item.id} values
   */
  List<KolMappingEvidenceDTO> listMappingsByIds(Collection<Long> kolItemIds);

  /**
   * Returns every mapping (current and closed) whose exclusive item is this shop's Weidian item
   * (task 40: manual-match evidence). Mappings of other companies are never returned.
   *
   * @param shopId shop of the exclusive item ({@code crm_kol_item.shop_id})
   * @param weidianItemId exclusive item Weidian ID
   */
  List<KolMappingEvidenceDTO> listMappingsByShopItem(Long shopId, String weidianItemId);

  /**
   * Link codes of these mappings, current or closed (task 39, for the order trace page). Unknown
   * ids are skipped. An empty collection returns an empty list without querying.
   *
   * @param kolItemIds {@code crm_kol_item.id} values
   */
  List<KolItemLinkCodeDTO> listLinkCodesByIds(Collection<Long> kolItemIds);
}
