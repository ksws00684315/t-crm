package com.tcrm.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.RoundingMode;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Local Weidian stand-in for the business-chain tests. One JDK HTTP server, no extra dependency.
 * Responses are full envelopes ({@code status} + {@code result}); an unstubbed method returns a
 * non-retryable error and fails {@link #assertProtocol()}.
 */
public final class FakeWeidian {
  static final String TRADE = "shop.order.trade.detail";
  private static final String ERROR =
      "{\"status\":{\"status_code\":10003,\"status_reason\":\"unstubbed\"}}";
  private static final Set<String> WRITE_METHODS =
      Set.of(
          "vdian.item.add",
          "vdian.item.delete",
          "vdian.item.saveItemDetail",
          "weidian.item.onSale",
          "vdian.item.update",
          "vdian.item.stock.update",
          "vdian.item.sku.add",
          "vdian.item.sku.delete");
  private static final Set<String> SECRET_QUERY =
      Set.of(
          "code",
          "access_token",
          "refresh_token",
          "appsecret",
          "app_secret",
          "secret",
          "sign",
          "signature");
  private static final long MAX_WINDOW_MILLIS = Duration.ofDays(89).toMillis();

  private final HttpServer server;
  private final ExecutorService executor;
  private final JsonMapper json = JsonMapper.builder().build();
  private final Map<String, String> sticky = new ConcurrentHashMap<>();
  private final Map<String, ConcurrentLinkedDeque<String>> once = new ConcurrentHashMap<>();
  private final List<Call> calls = new CopyOnWriteArrayList<>();
  private final Set<String> unexpected = ConcurrentHashMap.newKeySet();
  private final Set<String> allowedWrites = ConcurrentHashMap.newKeySet();
  private final Map<String, ObjectNode> items = new ConcurrentHashMap<>();
  private volatile String openid = "0";
  private volatile Runnable updateHook;

  private FakeWeidian(HttpServer server, ExecutorService executor) {
    this.server = server;
    this.executor = executor;
  }

  /** Binds {@code 127.0.0.1} on an ephemeral port and starts. */
  public static FakeWeidian start() {
    try {
      HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
      FakeWeidian fake = new FakeWeidian(server, executor);
      server.setExecutor(executor);
      server.createContext("/oauth2/authorize", fake::respond);
      server.createContext("/oauth2/access_token", fake::respond);
      server.createContext("/oauth2/refresh_token", fake::respond);
      server.createContext("/token", fake::respond);
      server.createContext("/api", fake::respond);
      server.start();
      return fake;
    } catch (IOException e) {
      throw new IllegalStateException("Unable to start the fake Weidian server", e);
    }
  }

  public String baseUrl() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  public void stop() {
    server.stop(0);
    executor.shutdownNow();
  }

  /** Drops recorded calls and stubs. The server keeps listening. */
  public void reset() {
    sticky.clear();
    once.clear();
    calls.clear();
    unexpected.clear();
    items.clear();
    allowedWrites.clear();
    updateHook = null;
    openid = "0";
  }

  /** Runs once per allowed {@code vdian.item.update}, the way a concurrent edit would land. */
  public void onUpdate(Runnable hook) {
    updateHook = hook;
  }

  /**
   * Registers the {@code vdian.item.get} result (the business object, not the envelope) for one
   * item id. Registered items answer before the repeating {@code vdian.item.get} stub.
   *
   * @return the registered object, so a test can change its fields between calls
   */
  public ObjectNode item(String itemId, String resultJson) {
    ObjectNode item = (ObjectNode) json.readTree(resultJson);
    items.put(itemId, item);
    return item;
  }

  /**
   * Registers a no-SKU item sample and returns its mutable result, so a test can change fields
   * between calls. Images are https and the delivery method is 快递发货.
   */
  public ObjectNode simpleItem(
      String itemId, String sellerId, String name, String price, int stock, boolean onSale) {
    ObjectNode item = json.createObjectNode();
    item.put("itemid", itemId);
    item.put("item_name", name);
    item.put("seller_id", sellerId);
    item.put("price", price);
    item.put("stock", stock);
    item.put("status", onSale ? "onsale" : "instock");
    item.putArray("imgs").add("https://wd-test.geilicdn.com/" + itemId + "-a.jpg");
    item.putArray("itemDeliveryDTOs").addObject().put("deliveryId", 4).put("deliveryName", "快递发货");
    item.putObject("itemTemplateInfo").put("template_id", 0).put("template_name", "默认运费模版");
    items.put(itemId, item);
    return item;
  }

  /**
   * Registers an item with two specification groups ({@code 颜色} and {@code 尺寸}) and two SKUs, the
   * read-back sample shared by the source-product sync tasks (task 166). Returns its mutable
   * result.
   */
  public ObjectNode skuItem(String itemId, String sellerId) {
    ObjectNode item = simpleItem(itemId, sellerId, "t166_带型号商品", "20.00", 7, true);
    ArrayNode attrList = item.putArray("attrList");
    ArrayNode colors = attrList.addObject().put("attrTitle", "颜色").putArray("attrValues");
    colors.addObject().put("attrId", 101).put("attrValue", "红色").put("img", "");
    colors.addObject().put("attrId", 102).put("attrValue", "蓝色").put("img", "");
    ArrayNode sizes = attrList.addObject().put("attrTitle", "尺寸").putArray("attrValues");
    sizes.addObject().put("attrId", 201).put("attrValue", "S").put("img", "");
    sizes.addObject().put("attrId", 202).put("attrValue", "M").put("img", "");
    ArrayNode skus = item.putArray("skus");
    skus.addObject()
        .put("id", "9001")
        .put("attr_ids", "101-201")
        .put("price", "20.00")
        .put("stock", 3);
    skus.addObject()
        .put("id", "9002")
        .put("attr_ids", "102-202")
        .put("price", "25.00")
        .put("stock", 4);
    return item;
  }

  /** Serves {@code vdian.item.list.get} for every registered item of {@code sellerId}. */
  public void stubItemList(String sellerId) {
    ObjectNode result = json.createObjectNode();
    var rows = result.putArray("items");
    int count = 0;
    for (ObjectNode item : items.values()) {
      if (!sellerId.equals(item.path("seller_id").asText())) {
        continue;
      }
      rows.addObject()
          .put("itemid", item.path("itemid").asText())
          .put("item_name", item.path("item_name").asText())
          .put("seller_id", sellerId)
          .put("price", item.path("price").asText())
          .put("stock", item.path("stock").asInt())
          .put("status", "onsale".equals(item.path("status").asText()) ? 1 : 2)
          .put("add_time", "2026-01-01 00:00:00")
          .put("update_time", "2026-01-01 00:00:00");
      count++;
    }
    result.put("item_num", count);
    result.put("total_num", count);
    sticky.put("vdian.item.list.get", ok(result.toString()));
  }

  /** Openid returned by the token endpoint. It must equal the shop's Weidian id. */
  public void openid(String value) {
    openid = value;
  }

  /** Repeating envelope for a business method. */
  public void stub(String method, String envelope) {
    sticky.put(method, envelope);
  }

  /** Repeating envelope for one {@code shop.order.trade.detail} query type. */
  public void stubTrade(String queryType, String envelope) {
    sticky.put(TRADE + "|" + queryType, envelope);
  }

  /** One-shot envelope consumed before the repeating trade stub. */
  public void onceTrade(String queryType, String envelope) {
    once.computeIfAbsent(TRADE + "|" + queryType, key -> new ConcurrentLinkedDeque<>())
        .add(envelope);
  }

  public List<Call> calls() {
    return List.copyOf(calls);
  }

  public long count(String method) {
    return calls.stream().filter(call -> method.equals(call.method())).count();
  }

  /**
   * Allows these write methods and simulates them on the registered items, for the source-product
   * sync task whose whole job is to push items. Without it {@link #assertProtocol()} still rejects
   * every write, so a copy or cleanup flow cannot write by accident.
   */
  public void allowWrite(String... methods) {
    allowedWrites.addAll(List.of(methods));
  }

  /**
   * Fails when an unstubbed method was called, a write method that was not allowed was called,
   * {@code ctx} was sent, a page was larger than 100, or a settlement window was longer than 89
   * days.
   */
  public void assertProtocol() {
    assertThat(unexpected).as("unstubbed Weidian methods").isEmpty();
    for (Call call : calls) {
      if (!"/api".equals(call.path()) || call.param() == null) {
        continue;
      }
      if (!allowedWrites.contains(call.method())) {
        assertThat(call.method()).isNotIn(WRITE_METHODS);
      }
      assertThat(call.param().toString()).doesNotContain("\"ctx\"");
      assertPage(call);
      assertWindow(call);
    }
  }

  private void assertPage(Call call) {
    for (String key : List.of("pageSize", "page_size")) {
      JsonNode node = call.param().get(key);
      if (node != null && !node.isNull()) {
        long size = node.isNumber() ? node.longValue() : Long.parseLong(node.asText());
        assertThat(size).as(call.method() + " " + key).isLessThanOrEqualTo(100);
      }
    }
  }

  private void assertWindow(Call call) {
    JsonNode start = call.param().get("startTime");
    JsonNode end = call.param().get("endTime");
    if (start == null || end == null || start.isNull() || end.isNull()) {
      return;
    }
    long span = end.longValue() - start.longValue();
    assertThat(span)
        .as(call.method() + " settlement window")
        .isLessThanOrEqualTo(MAX_WINDOW_MILLIS);
  }

  private void respond(HttpExchange exchange) throws IOException {
    String path = exchange.getRequestURI().getPath();
    String body;
    try {
      body = bodyFor(exchange, path);
    } catch (RuntimeException e) {
      unexpected.add(path + ":handler");
      body = ERROR;
    }
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(200, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }

  private String bodyFor(HttpExchange exchange, String path) throws IOException {
    if ("/api".equals(path)) {
      return apiBody(exchange);
    }
    Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
    calls.add(new Call(path, path, null, safeQuery(query)));
    if ("/oauth2/access_token".equals(path) || "/oauth2/refresh_token".equals(path)) {
      return token(openid);
    }
    if ("/token".equals(path)) {
      return token(openid);
    }
    return "{\"status\":{\"status_code\":0},\"result\":{}}";
  }

  private String apiBody(HttpExchange exchange) throws IOException {
    String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    Map<String, String> fields = query(form);
    JsonNode pub = json.readTree(fields.getOrDefault("public", "{}"));
    String method = pub.path("method").asText();
    JsonNode param = json.readTree(fields.getOrDefault("param", "{}"));
    calls.add(new Call("/api", method, pub.path("version").asText(), param.deepCopy()));
    if ("vdian.item.get".equals(method)) {
      ObjectNode registered = items.get(param.path("itemid").asText());
      if (registered != null) {
        return ok(registered.toString());
      }
    }
    String key = TRADE.equals(method) ? TRADE + "|" + param.path("queryType").asText() : method;
    String body = poll(key);
    if (body == null) {
      body = sticky.get(key);
    }
    if (body == null) {
      body = sticky.get(method);
    }
    if (body == null && "vdian.item.getItemDetail".equals(method)) {
      // Detail is a separate read from item.get; items without a registered detail return an
      // empty block list, like Weidian does for a product with no rich-text detail.
      ObjectNode result = json.createObjectNode();
      ObjectNode item = items.get(param.path("item_id").asText());
      ArrayNode detail =
          item != null && item.path("detail_content").isArray()
              ? (ArrayNode) item.get("detail_content")
              : json.createArrayNode();
      result.set("detail_content", detail);
      return ok(result.toString());
    }
    if (body == null && allowedWrites.contains(method)) {
      return simulateWrite(method, param);
    }
    if (body == null) {
      unexpected.add(method);
      return ERROR;
    }
    if ("vdian.order.get".equals(method)) {
      String expected = json.readTree(body).at("/result/order_id").asText();
      String requested = param.path("order_id").asText();
      if (!expected.isEmpty() && !expected.equals(requested)) {
        unexpected.add("vdian.order.get:" + requested);
        return ERROR;
      }
    }
    return body;
  }

  /**
   * Applies an allowed write to the registered item so a follow-up {@code vdian.item.get} reads
   * what was pushed, the way the real API behaves. Unknown write methods still fail the protocol.
   */
  private String simulateWrite(String method, JsonNode param) {
    switch (method) {
      case "vdian.item.update" -> {
        Runnable hook = updateHook;
        if (hook != null) {
          hook.run();
        }
        ObjectNode item = items.get(param.path("itemId").asText());
        if (item != null) {
          if (param.hasNonNull("itemName")) {
            item.put("item_name", param.get("itemName").asText());
          }
          if (param.hasNonNull("price")) {
            item.put("price", param.get("price").asText());
          }
          if (param.hasNonNull("status")) {
            item.put("status", param.get("status").asInt() == 1 ? "onsale" : "instock");
          }
          if (param.path("imgs").isArray() && !param.path("imgs").isEmpty()) {
            ArrayNode imgs = item.putArray("imgs");
            param.path("imgs").forEach(image -> imgs.add(image.path("url").asText()));
          }
          applySkuUpdates(item, param.path("skus"));
        }
        return "{\"status\":{\"status_code\":0},\"result\":{}}";
      }
      case "weidian.item.onSale" -> {
        // Real Weidian: opt "1" on sale, "2" off sale; anything else is error 10007, and success
        // answers with an empty-string result (verified 2026-12-17, issue #370).
        String opt = param.path("opt").asText();
        if (!"1".equals(opt) && !"2".equals(opt)) {
          return "{\"status\":{\"status_code\":10007,\"status_reason\":\"参数错误\"}}";
        }
        ObjectNode item = items.get(param.path("itemid").asText());
        if (item != null) {
          item.put("status", "1".equals(opt) ? "onsale" : "instock");
        }
        return "{\"status\":{\"status_code\":0,\"status_reason\":\"OK\"},\"result\":\"\"}";
      }
      case "vdian.item.stock.update" -> {
        for (JsonNode row : param.path("items")) {
          ObjectNode item = items.get(row.path("item_id").asText());
          if (item != null && row.hasNonNull("stock")) {
            item.put("stock", row.get("stock").asInt());
          }
        }
        // doc 108 answers with no result on success.
        return "{\"status\":{\"status_code\":0}}";
      }
      case "vdian.item.sku.add" -> {
        ObjectNode item = items.get(param.path("itemid").asText());
        if (item != null) {
          ArrayNode skus =
              item.path("skus").isArray() ? (ArrayNode) item.get("skus") : item.putArray("skus");
          for (JsonNode added : param.path("skus")) {
            ObjectNode sku = skus.addObject();
            sku.put("id", nextSkuId(skus));
            sku.put("attr_ids", attrIds(added.path("attr_ids")));
            sku.put("price", added.path("price").asText());
            sku.put("stock", added.path("stock").asInt());
          }
        }
        return "{\"status\":{\"status_code\":0},\"result\":{}}";
      }
      case "vdian.item.sku.delete" -> {
        ObjectNode item = items.get(param.path("itemid").asText());
        if (item != null && item.path("skus").isArray()) {
          Set<String> removed = ConcurrentHashMap.newKeySet();
          param.path("skus").forEach(id -> removed.add(id.asText()));
          ArrayNode kept = json.createArrayNode();
          for (JsonNode sku : item.path("skus")) {
            String id = sku.path("id").asText();
            if (!removed.contains(id)) {
              kept.add(sku);
            }
          }
          item.set("skus", kept);
        }
        return "{\"status\":{\"status_code\":0},\"result\":{}}";
      }
      default -> {
        unexpected.add(method);
        return ERROR;
      }
    }
  }

  /** Applies the update's per-SKU price and stock by SKU id, the way vdian.item.update does. */
  private static void applySkuUpdates(ObjectNode item, JsonNode values) {
    if (!values.isArray() || !item.path("skus").isArray()) {
      return;
    }
    java.util.Map<String, JsonNode> byId = new java.util.HashMap<>();
    for (JsonNode sku : item.path("skus")) {
      byId.put(sku.path("id").asText(), sku);
    }
    for (JsonNode value : values) {
      JsonNode sku = byId.get(value.path("skuId").asText());
      if (sku == null || !(sku instanceof ObjectNode node)) {
        continue;
      }
      if (value.hasNonNull("price")) {
        // Money is two decimals on both sides; a request number may have lost its trailing zeros.
        node.put(
            "price",
            value.get("price").decimalValue().setScale(2, RoundingMode.HALF_UP).toPlainString());
      }
      if (value.hasNonNull("stock")) {
        node.put("stock", value.get("stock").asInt());
      }
      if (value.path("attrIds").isArray()) {
        node.put("attr_ids", attrIds(value.path("attrIds")));
      }
    }
  }

  private static String attrIds(JsonNode ids) {
    if (!ids.isArray()) {
      return "";
    }
    StringBuilder out = new StringBuilder();
    for (JsonNode id : ids) {
      if (!out.isEmpty()) {
        out.append('-');
      }
      out.append(id.asText());
    }
    return out.toString();
  }

  /** A fresh SKU id above every registered one, like Weidian's own numbering. */
  private static Long nextSkuId(ArrayNode skus) {
    long highest = 0;
    for (JsonNode sku : skus) {
      try {
        highest = Math.max(highest, Long.parseLong(sku.path("id").asText("0")));
      } catch (NumberFormatException e) {
        // A non-numeric id cannot be compared; keep looking.
        continue;
      }
    }
    return highest + 1;
  }

  private String poll(String key) {
    ConcurrentLinkedDeque<String> queue = once.get(key);
    return queue == null ? null : queue.poll();
  }

  private JsonNode safeQuery(Map<String, String> query) {
    ObjectNode node = json.createObjectNode();
    query.forEach(
        (key, value) -> {
          if (!SECRET_QUERY.contains(key)) {
            node.put(key, value);
          }
        });
    return node;
  }

  private static String ok(String resultJson) {
    return "{\"status\":{\"status_code\":0},\"result\":" + resultJson + "}";
  }

  private static String token(String shopOpenid) {
    return "{\"status\":{\"status_code\":0},\"result\":{"
        + "\"access_token\":\"t79-access\",\"expire_in\":14400,"
        + "\"refresh_token\":\"t79-refresh\",\"refreshExpireTime\":2592000000,"
        + "\"openid\":\""
        + shopOpenid
        + "\"}}";
  }

  private static Map<String, String> query(String raw) {
    Map<String, String> result = new ConcurrentHashMap<>();
    if (raw == null || raw.isEmpty()) {
      return result;
    }
    String text = raw.startsWith("?") ? raw.substring(1) : raw;
    for (String pair : text.split("&")) {
      if (pair.isEmpty()) {
        continue;
      }
      String[] parts = pair.split("=", 2);
      result.put(decode(parts[0]), parts.length == 1 ? "" : decode(parts[1]));
    }
    return result;
  }

  private static String decode(String value) {
    return URLDecoder.decode(value, StandardCharsets.UTF_8);
  }

  /**
   * One recorded call. Business params only; tokens and signatures are not stored. {@code version}
   * is the {@code public.version} of an {@code /api} call and null for token calls.
   */
  public record Call(String path, String method, String version, JsonNode param) {}
}
