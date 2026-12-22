package com.tcrm.admin.system.controller;

import com.tcrm.admin.shared.ClientIpResolver;
import com.tcrm.admin.shared.PublicEndpoint;
import com.tcrm.admin.shared.R;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Anonymous, untrusted browser reports. Never accept exception messages, request data or URLs. */
@RestController
public class ClientErrorController {
  private static final Logger LOG = LoggerFactory.getLogger(ClientErrorController.class);
  private final ClientIpResolver clients;
  private final Map<Integer, Integer> counts = new HashMap<>();
  private long window;
  private int total;

  public ClientErrorController(ClientIpResolver clients) {
    this.clients = clients;
  }

  public record Report(
      @NotNull @Pattern(regexp = "[a-f0-9]{32}") String eventId,
      @Pattern(regexp = "[a-f0-9]{32}") String requestTrace,
      @NotNull @Pattern(regexp = "vue|script|resource|promise|router|http|network|timeout")
          String kind,
      @NotNull @Pattern(regexp = "[a-z0-9-]{1,32}") String build,
      @NotNull @Pattern(regexp = "[a-zA-Z0-9_-]{1,64}") String page,
      @NotNull @Pattern(regexp = "TypeError|RangeError|ReferenceError|SyntaxError|Error|Other")
          String errorType,
      @NotNull @Pattern(regexp = "edge|firefox|chrome|safari|other") String browser,
      @NotNull @Pattern(regexp = "(?:[a-zA-Z0-9_-]{1,80}\\.js:[0-9]{1,8}:[0-9]{1,8})?")
          String frame,
      @Min(0) @Max(599) int status) {}

  @PublicEndpoint
  @PostMapping("/kol-api/public/client-errors")
  public R<Void> kol(@Valid @RequestBody Report report, HttpServletRequest request) {
    return report(report, request);
  }

  @PublicEndpoint
  @PostMapping("/admin-api/public/client-errors")
  public R<Void> report(@Valid @RequestBody Report report, HttpServletRequest request) {
    if (accept(clients.resolve(request).hashCode(), System.currentTimeMillis() / 60000)) {
      LOG.warn(
          "Browser event={} app={} build={} page={} browser={} kind={} type={} frame={} status={} requestTrace={}",
          report.eventId(),
          request.getRequestURI().startsWith("/kol-api/") ? "kol" : "admin",
          report.build(),
          report.page(),
          report.browser(),
          report.kind(),
          report.errorType(),
          report.frame(),
          report.status(),
          report.requestTrace());
    }
    return R.ok(null);
  }

  // Per-process upper bound also limits memory when many different IPs connect.
  synchronized boolean accept(int client, long minute) {
    if (window != minute) {
      counts.clear();
      total = 0;
      window = minute;
    }
    if (total >= 600 || counts.merge(client, 1, Integer::sum) > 30) {
      return false;
    }
    total++;
    return true;
  }
}
