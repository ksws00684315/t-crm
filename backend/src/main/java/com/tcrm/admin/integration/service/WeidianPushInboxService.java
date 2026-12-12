package com.tcrm.admin.integration.service;

import com.tcrm.admin.integration.mapper.WeidianPushInboxMapper;
import com.tcrm.admin.integration.model.WeidianPushInboxDO;
import com.tcrm.admin.product.api.ShopAccessApi;
import com.tcrm.admin.shared.TenantScope;
import java.time.Duration;
import java.time.Instant;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Receives a Weidian push message and stores it in the inbox (ADR-041 §5, task 167). Messages are
 * only a trigger signal: no data is taken from them and nothing is processed here.
 */
@Service
public class WeidianPushInboxService {
  private static final Logger LOG = LoggerFactory.getLogger(WeidianPushInboxService.class);

  /**
   * Debounce window between reception and the first processing attempt. ADR-041 §9 row 7 takes 30
   * seconds until task 165 measures the real retry interval in production.
   */
  static final Duration DEBOUNCE_WINDOW = Duration.ofSeconds(30);

  /** {@code payload} is {@code VARCHAR(4000)}; longer messages are truncated before saving. */
  static final int PAYLOAD_LIMIT = 4000;

  private static final String TEST_TYPE = "weidian.push.test";
  private static final String SOURCE_PUSH = "PUSH";
  private static final String STATUS_RECEIVED = "received";
  private static final int SEQ_LIMIT = 64;
  private static final int MSG_TYPE_LIMIT = 64;
  private static final Pattern WEIDIAN_ID = Pattern.compile("^[0-9]{1,32}$");

  private final WeidianPushInboxMapper inboxes;
  private final ShopAccessApi shops;
  private final ObjectMapper json;

  public WeidianPushInboxService(
      WeidianPushInboxMapper inboxes, ShopAccessApi shops, ObjectMapper json) {
    this.inboxes = inboxes;
    this.shops = shops;
    this.json = json;
  }

  /**
   * Stores one push message. Malformed content and unknown shops are acknowledged without a row; a
   * duplicate {@code seq} is ignored. Only a storage failure is thrown to the caller, which answers
   * 500 so Weidian retries.
   */
  public void receive(String content) {
    int contentLength = content == null ? 0 : content.length();
    JsonNode root = parse(content, contentLength);
    if (root == null) {
      return;
    }
    String type = text(root.get("type"));
    if (type == null || type.length() > MSG_TYPE_LIMIT) {
      LOG.warn("Weidian push ignored: missing or oversized type, contentLength={}", contentLength);
      return;
    }
    if (TEST_TYPE.equals(type)) {
      LOG.info("Weidian push test acknowledged, contentLength={}", contentLength);
      return;
    }
    String shopId = text(root.get("shopId"));
    String seq = text(root.get("seq"));
    if (shopId == null
        || !WEIDIAN_ID.matcher(shopId).matches()
        || seq == null
        || seq.length() > SEQ_LIMIT) {
      LOG.warn(
          "Weidian push ignored: missing or invalid shopId/seq, type={}, contentLength={}",
          type,
          contentLength);
      return;
    }
    Long tenantId = shops.findTenantIdByWeidianShopId(shopId);
    if (tenantId == null) {
      LOG.info(
          "Weidian push ignored: shop is not registered, type={}, shopId={}, seq={},"
              + " contentLength={}",
          type,
          shopId,
          seq,
          contentLength);
      return;
    }
    JsonNode message = root.get("message");
    String itemId = weidianId(message == null ? null : message.get("itemId"));
    Integer changeType = changeType(message == null ? null : message.get("type"));
    Instant now = Instant.now();
    WeidianPushInboxDO row = new WeidianPushInboxDO();
    row.setTenantId(tenantId);
    row.setSeq(seq);
    row.setSource(SOURCE_PUSH);
    row.setMsgType(type);
    row.setWeidianShopId(shopId);
    row.setItemId(itemId);
    row.setChangeType(changeType);
    row.setPayload(truncate(content));
    row.setStatus(STATUS_RECEIVED);
    row.setAttempts(0);
    row.setNextAttemptAt(now.plus(DEBOUNCE_WINDOW));
    row.setReceivedAt(now);
    row.setCreateTime(now);
    row.setUpdateTime(now);
    try {
      // The public endpoint has no company context; the row's company comes from the shop lookup
      // above (standard 06 §2). The tenant line must not filter or fill this insert.
      TenantScope.runSystem(
          "weidian push: the inbox row belongs to the company looked up from the shop",
          () -> inboxes.insert(row));
    } catch (DuplicateKeyException e) {
      LOG.info(
          "Weidian push duplicate seq ignored, type={}, shopId={}, itemId={}, seq={},"
              + " contentLength={}",
          type,
          shopId,
          itemId,
          seq,
          contentLength);
      return;
    }
    LOG.info(
        "Weidian push received: type={}, shopId={}, itemId={}, seq={}, contentLength={}",
        type,
        shopId,
        itemId,
        seq,
        contentLength);
  }

  private JsonNode parse(String content, int contentLength) {
    if (content == null || content.isBlank()) {
      LOG.warn("Weidian push ignored: empty content");
      return null;
    }
    JsonNode root;
    try {
      root = json.readTree(content);
    } catch (JacksonException e) {
      LOG.warn("Weidian push ignored: content is not JSON, contentLength={}", contentLength);
      return null;
    }
    if (root == null || !root.isObject()) {
      LOG.warn(
          "Weidian push ignored: content is not a JSON object, contentLength={}", contentLength);
      return null;
    }
    return root;
  }

  private static String text(JsonNode node) {
    if (node == null || node.isNull() || !node.isValueNode()) {
      return null;
    }
    String value = node.asString().strip();
    return value.isEmpty() ? null : value;
  }

  private static String weidianId(JsonNode node) {
    String value = text(node);
    return value != null && WEIDIAN_ID.matcher(value).matches() ? value : null;
  }

  private static Integer changeType(JsonNode node) {
    if (node == null || !node.isIntegralNumber() || !node.canConvertToInt()) {
      return null;
    }
    int value = node.intValue();
    return value >= 1 && value <= 3 ? value : null;
  }

  private static String truncate(String content) {
    return content.length() <= PAYLOAD_LIMIT ? content : content.substring(0, PAYLOAD_LIMIT);
  }
}
