package com.tcrm.admin.integration.controller;

import com.tcrm.admin.integration.service.WeidianPushInboxService;
import com.tcrm.admin.shared.PublicEndpoint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Public endpoint Weidian pushes item-change messages to (ADR-041 §5, task 167). The protocol has
 * no signature and no login, so the message is only a trigger and nothing in it is trusted beyond
 * deduplication. The answer is the fixed {@code {"status":"success"}} without the standard
 * envelope; a storage failure answers 500 so Weidian retries.
 */
@RestController
@RequestMapping("/admin-api/integration/weidian")
public class WeidianPushController {
  private static final Logger LOG = LoggerFactory.getLogger(WeidianPushController.class);
  private static final WeidianPushAckVO SUCCESS = new WeidianPushAckVO("success");
  private static final WeidianPushAckVO FAILED = new WeidianPushAckVO("failed");

  private final WeidianPushInboxService inbox;

  public WeidianPushController(WeidianPushInboxService inbox) {
    this.inbox = inbox;
  }

  /** Weidian documents both GET and POST for the push address (ADR-041 §9 row 7). */
  @PublicEndpoint
  @RequestMapping(
      value = "/push",
      method = {RequestMethod.GET, RequestMethod.POST})
  public ResponseEntity<WeidianPushAckVO> push(
      @RequestParam(name = "content", required = false) String content) {
    try {
      inbox.receive(content);
    } catch (RuntimeException e) {
      // No stack trace on purpose: the message is public input and may hold anything, and a
      // database error can echo the failing row (standard 06 §4, task 167 §4).
      LOG.error(
          "Weidian push could not be stored: {} (contentLength={})",
          e.getClass().getSimpleName(),
          content == null ? 0 : content.length());
      return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(FAILED);
    }
    return ResponseEntity.ok(SUCCESS);
  }
}
