package com.tcrm.admin.product.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.tcrm.admin.product.model.KolItemDO;
import com.tcrm.admin.product.model.KolItemLinkRow;
import com.tcrm.admin.product.model.KolItemOwnerRow;
import com.tcrm.admin.product.model.KolItemShopRow;
import com.tcrm.admin.product.model.KolLatestMappingRow;
import com.tcrm.admin.product.model.KolPortalItemRow;
import com.tcrm.admin.product.model.ProductChildRow;
import com.tcrm.admin.product.model.ProductCopyTotal;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface KolItemMapper extends BaseMapper<KolItemDO> {
  /** Explicit columns of {@link KolItemDO} instead of SELECT * (task 145, audit C-02). */
  String SELECT_FROM =
      "SELECT id, kol_id, product_id, shop_id, weidian_item_id, item_name, source, link_code, valid_from, valid_to, create_by, create_time, update_by, update_time, tenant_id FROM crm_kol_item ";

  @Select("SELECT count(*) > 0 FROM crm_mother_item")
  boolean registryEnabled();

  @Select(
      SELECT_FROM
          + "WHERE id IN (SELECT v.link_id FROM crm_verified_target v WHERE v.product_id=#{id}) AND valid_to IS NULL ORDER BY id")
  List<KolItemDO> verifiedCopies(@Param("id") Long id);

  @Select("SELECT count(*) > 0 FROM crm_verified_target WHERE product_id=#{id} AND link_id=#{link}")
  boolean verified(@Param("id") Long id, @Param("link") Long link);

  @Select(
      SELECT_FROM
          + "WHERE kol_id=#{kol} AND valid_to IS NULL AND id IN (SELECT t.link_id FROM crm_mother_target t WHERE t.item_id=#{item}) LIMIT 1")
  KolItemDO pendingOrVerified(@Param("kol") Long kol, @Param("item") String item);

  /** Current mapping that occupies this exclusive item, or null. */
  @Select(
      SELECT_FROM
          + """
      WHERE shop_id = #{shopId} AND weidian_item_id = #{weidianItemId} AND valid_to IS NULL
      """)
  KolItemDO findCurrentByShopItem(
      @Param("shopId") Long shopId, @Param("weidianItemId") String weidianItemId);

  /** Current mapping for this kol + original product, or null. */
  @Select(
      SELECT_FROM
          + """
      WHERE kol_id = #{kolId} AND product_id = #{productId} AND valid_to IS NULL
      """)
  KolItemDO findCurrentByKolProduct(@Param("kolId") Long kolId, @Param("productId") Long productId);

  /** Current exclusive mapping for this Weidian item id (any shop), or null. */
  @Select(
      SELECT_FROM
          + """
      WHERE weidian_item_id = #{weidianItemId} AND valid_to IS NULL
      LIMIT 1
      """)
  KolItemDO findCurrentByWeidianItem(@Param("weidianItemId") String weidianItemId);

  /**
   * Valid copies of one original product: mappings that have no end time (ADR-041 §1). Used by the
   * product detail and by the refresh baseline.
   */
  @Select("SELECT COUNT(*) FROM crm_sync_link WHERE product_id = #{productId}")
  int countCurrentByProduct(@Param("productId") Long productId);

  /**
   * Valid copy counts of the given original products in one grouped query (list pages); {@code ids}
   * must be non-empty.
   */
  @Select(
      """
      <script>
      SELECT product_id, COUNT(*) AS total
      FROM crm_sync_link
      WHERE product_id IN
      <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
      GROUP BY product_id
      </script>
      """)
  List<ProductCopyTotal> countCurrentByProductIds(@Param("ids") Collection<Long> ids);

  // Display current bindings, including those pending approval for writes.
  String CHILD_BINDINGS =
      """
      FROM crm_product p
      <choose>
      <when test="managed">
        JOIN crm_mother_item m ON m.tenant_id=p.tenant_id AND m.shop_id=p.shop_id AND m.item_id=p.weidian_item_id
        JOIN crm_mother_target t ON t.tenant_id=m.tenant_id AND t.item_id=m.item_id
        JOIN crm_kol_item b ON b.tenant_id=t.tenant_id AND b.id=t.link_id
      </when>
      <otherwise>
        JOIN crm_kol_item b ON b.tenant_id=p.tenant_id AND b.product_id=p.id
      </otherwise>
      </choose>
      JOIN crm_kol k ON k.tenant_id=b.tenant_id AND k.id=b.kol_id AND NOT k.is_deleted
      JOIN crm_shop s ON s.tenant_id=b.tenant_id AND s.id=b.shop_id AND NOT s.is_deleted
      WHERE NOT p.is_deleted AND b.valid_from &lt;= CURRENT_TIMESTAMP
        AND (b.valid_to IS NULL OR b.valid_to &gt; CURRENT_TIMESTAMP)
      <if test="owner != null">AND k.bd_user_id=#{owner}</if>
      """;

  @Select(
      "<script>SELECT p.id AS product_id, COUNT(*) AS total "
          + CHILD_BINDINGS
          + """
      AND p.id IN
      <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
      GROUP BY p.id
      </script>
      """)
  List<ProductCopyTotal> childCounts(
      @Param("ids") Collection<Long> ids,
      @Param("managed") boolean managed,
      @Param("owner") Long owner);

  @Select(
      "<script>SELECT b.weidian_item_id AS item_id, k.name AS creator_name, k.kol_code AS creator_code, s.shop_name, s.shop_code "
          + CHILD_BINDINGS
          + " AND p.id=#{id} ORDER BY b.id</script>")
  List<ProductChildRow> children(
      @Param("id") Long id, @Param("managed") boolean managed, @Param("owner") Long owner);

  /** True when any current mapping uses this shop + weidian item as an exclusive item. */
  @Select(
      """
      SELECT EXISTS (
        SELECT 1 FROM crm_kol_item
        WHERE shop_id = #{shopId} AND weidian_item_id = #{weidianItemId} AND valid_to IS NULL
      )
      """)
  boolean existsCurrentShopItem(
      @Param("shopId") Long shopId, @Param("weidianItemId") String weidianItemId);

  /**
   * Current mappings joined with their shop and, when present, the undeleted original product (task
   * 06 link index). The product join is outer since task 26: a promo-sheet mapping may have no
   * original product, yet its {@code linkitem} field must exist for the {@code /i/{id}} redirect; a
   * mapping whose product was deleted keeps the old behaviour and drops out. Every query below
   * starts from an index on crm_kol_item: kol → uk_crm_kol_item_kol_product, product →
   * idx_crm_kol_item_product.
   */
  String LINK_COLUMNS =
      """
      SELECT ki.id AS kol_item_id, ki.kol_id, ki.product_id, p.product_code,
             p.name AS product_name, ki.shop_id, ki.weidian_item_id,
             p.status AS product_status, s.status AS shop_status
      FROM crm_kol_item ki
      LEFT JOIN crm_product p ON p.id = ki.product_id AND p.is_deleted = FALSE
      JOIN crm_shop s ON s.id = ki.shop_id AND s.is_deleted = FALSE
      WHERE (ki.product_id IS NULL OR p.id IS NOT NULL)
      """;

  @Select(LINK_COLUMNS + " AND ki.kol_id = #{kolId} AND ki.valid_to IS NULL")
  List<KolItemLinkRow> listCurrentLinksByKol(@Param("kolId") Long kolId);

  @Select(
      LINK_COLUMNS + " AND ki.kol_id = #{kolId} AND ki.shop_id = #{shopId} AND ki.valid_to IS NULL")
  List<KolItemLinkRow> listCurrentLinksByKolAndShop(
      @Param("kolId") Long kolId, @Param("shopId") Long shopId);

  @Select(LINK_COLUMNS + " AND ki.product_id = #{productId} AND ki.valid_to IS NULL")
  List<KolItemLinkRow> listCurrentLinksByProduct(@Param("productId") Long productId);

  /**
   * Keyset page of distinct KOL ids. The {@code product_id} predicate uses {@code
   * idx_crm_kol_item_product}. A null {@code afterKolId} is the first page.
   */
  @Select(
      """
      SELECT DISTINCT kol_id FROM crm_kol_item
      WHERE product_id = #{productId}
        AND valid_to IS NULL
        AND (CAST(#{afterKolId,jdbcType=BIGINT} AS BIGINT) IS NULL OR kol_id > #{afterKolId,jdbcType=BIGINT})
      ORDER BY kol_id
      LIMIT #{limit}
      """)
  List<Long> pageKolIdsWithCurrentProduct(
      @Param("productId") Long productId,
      @Param("afterKolId") Long afterKolId,
      @Param("limit") int limit);

  /**
   * Keyset page of distinct KOL ids. The shop predicate uses the partial unique index {@code
   * uk_crm_kol_item_shop_item} ({@code shop_id} leading, {@code valid_to IS NULL}).
   */
  @Select(
      """
      SELECT DISTINCT kol_id FROM crm_kol_item
      WHERE shop_id = #{shopId}
        AND valid_to IS NULL
        AND (CAST(#{afterKolId,jdbcType=BIGINT} AS BIGINT) IS NULL OR kol_id > #{afterKolId,jdbcType=BIGINT})
      ORDER BY kol_id
      LIMIT #{limit}
      """)
  List<Long> pageKolIdsWithCurrentShop(
      @Param("shopId") Long shopId,
      @Param("afterKolId") Long afterKolId,
      @Param("limit") int limit);

  @Select(
      LINK_COLUMNS
          + " AND ki.kol_id = #{kolId} AND ki.product_id = #{productId} AND ki.valid_to IS NULL")
  KolItemLinkRow getCurrentLink(@Param("kolId") Long kolId, @Param("productId") Long productId);

  /** Link list page of one KOL ordered by product code; productCode null means all products. */
  @Select(
      "<script>"
          + LINK_COLUMNS
          + " AND ki.kol_id = #{kolId} AND ki.valid_to IS NULL"
          + "<if test='productCode != null'> AND p.product_code = #{productCode}</if>"
          + " ORDER BY p.product_code ASC, ki.id ASC"
          + "</script>")
  IPage<KolItemLinkRow> pageCurrentLinksByKol(
      Page<KolItemLinkRow> page,
      @Param("kolId") Long kolId,
      @Param("productCode") String productCode);

  /**
   * Exclusive item IDs of every mapping (current and closed) of the KOL and original product (task
   * 11 §4.4). Used to drop stale {@code linkitem} fields after a mapping was replaced or closed;
   * uses {@code uk_crm_kol_item_kol_product} (index columns only, so closed rows are covered too).
   */
  @Select(
      """
      SELECT weidian_item_id FROM crm_kol_item
      WHERE kol_id = #{kolId} AND product_id = #{productId}
      """)
  List<String> listItemIdsByKolProduct(
      @Param("kolId") Long kolId, @Param("productId") Long productId);

  /**
   * Exclusive item IDs of every mapping (current and closed) of the KOL. Used to drop the KOL's
   * stale {@code linkitem} fields before rewriting its current ones; uses {@code
   * idx_crm_kol_item_kol}.
   */
  @Select("SELECT weidian_item_id FROM crm_kol_item WHERE kol_id = #{kolId}")
  List<String> listItemIdsByKol(@Param("kolId") Long kolId);

  /**
   * The subset of exclusive item IDs that still has a current mapping of any KOL (task 11 §4.4).
   * The rebuild's orphan sweep checks each candidate before deleting so a mapping added while the
   * rebuild runs is never dropped; uses {@code idx_crm_kol_item_item_shop_from} on the leading
   * {@code weidian_item_id}. The list must be small (one sweep batch).
   */
  @Select(
      "<script>"
          + "SELECT DISTINCT weidian_item_id FROM crm_kol_item"
          + " WHERE valid_to IS NULL AND weidian_item_id IN"
          + " <foreach collection='itemIds' item='itemId' open='(' separator=',' close=')'>"
          + "#{itemId}"
          + "</foreach>"
          + "</script>")
  List<String> filterCurrentItemIds(@Param("itemIds") Collection<String> itemIds);

  /**
   * Owner of each current mapping of these shop items (task 26): {@code weidian_item_id} → KOL id.
   * Uses {@code idx_crm_kol_item_item_shop_from} with the shop prefix.
   */
  @Select(
      "<script>"
          + "SELECT weidian_item_id, kol_id FROM crm_kol_item"
          + " WHERE shop_id = #{shopId} AND valid_to IS NULL AND weidian_item_id IN"
          + " <foreach collection='itemIds' item='itemId' open='(' separator=',' close=')'>"
          + "#{itemId}"
          + "</foreach>"
          + "</script>")
  List<KolItemOwnerRow> listCurrentOwners(
      @Param("shopId") Long shopId, @Param("itemIds") Collection<String> itemIds);

  /**
   * The KOL's current mappings with their shop's Weidian id (task 26): the promo-sheet report
   * counts mappings whose shop item did not appear in the sheet.
   */
  @Select(
      """
      SELECT ki.weidian_item_id, s.weidian_shop_id
      FROM crm_kol_item ki
      JOIN crm_shop s ON s.id = ki.shop_id AND s.is_deleted = FALSE
      WHERE ki.kol_id = #{kolId} AND ki.valid_to IS NULL
      """)
  List<KolItemShopRow> listCurrentItemsWithShop(@Param("kolId") Long kolId);

  /**
   * The KOL's current mappings for the portal item list (task 26), keyword-filtered by display name
   * (original product name first, then the sheet snapshot). Pages by creation time.
   */
  @Select(
      "<script>"
          + "SELECT ki.id, ki.weidian_item_id, p.name AS product_name, ki.item_name,"
          + " p.image_url, ki.create_time"
          + " FROM crm_kol_item ki"
          + " LEFT JOIN crm_product p ON p.id = ki.product_id AND p.is_deleted = FALSE"
          + " WHERE ki.kol_id = #{kolId} AND ki.valid_to IS NULL"
          + "<if test='keyword != null'>"
          + " AND COALESCE(NULLIF(p.name, ''), NULLIF(ki.item_name, '')) ILIKE"
          + " '%' || #{keyword} || '%'"
          + "</if>"
          + " ORDER BY ki.create_time DESC, ki.id DESC"
          + "</script>")
  IPage<KolPortalItemRow> pagePortalItems(
      Page<KolPortalItemRow> page, @Param("kolId") Long kolId, @Param("keyword") String keyword);

  /** Ends current mappings of a KOL (task 25a idle cleanup via product.api). */
  @Update(
      """
      UPDATE crm_kol_item
         SET valid_to = #{at}, update_by = #{actorId}, update_time = #{at}
       WHERE kol_id = #{kolId} AND valid_to IS NULL
      """)
  int closeCurrentByKol(
      @Param("kolId") Long kolId, @Param("at") Instant at, @Param("actorId") Long actorId);

  /** Max create_time of current mappings ({@code valid_to IS NULL}) per KOL. */
  @Select(
      "<script>"
          + "SELECT kol_id, MAX(create_time) AS latest_create_time FROM crm_kol_item"
          + " WHERE valid_to IS NULL AND kol_id IN "
          + "<foreach collection='kolIds' item='id' open='(' separator=',' close=')'>#{id}</foreach>"
          + " GROUP BY kol_id"
          + "</script>")
  List<KolLatestMappingRow> maxCurrentCreateTimeByKol(@Param("kolIds") Collection<Long> kolIds);
}
