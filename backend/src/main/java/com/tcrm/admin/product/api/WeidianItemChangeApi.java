package com.tcrm.admin.product.api;

/**
 * Processes one received Weidian item-change push (ADR-041 §5, task 171). The push worker in {@code
 * integration} claims an inbox row and calls this port with the row id and the company looked up
 * from the shop; the raw message is never passed, because every value is re-read from Weidian
 * (ADR-041 §5 "接收").
 *
 * <p>The implementation runs in the company's scope so the tenant filter applies to every read.
 */
public interface WeidianItemChangeApi {
  int CHANGE_DELETE = 3;

  /**
   * Handles one inbox row inside {@code tenantId} and returns what the push worker must persist on
   * the row.
   */
  ChangeResult handle(long inboxId, long tenantId);

  /**
   * Outcome of one row: the inbox status and its bookkeeping fields.
   *
   * @param status {@code done}, {@code ignored}, {@code deferred} or {@code failed}
   * @param reason {@code result_reason}, only for done/ignored
   * @param taskId task created by this row, when any
   * @param error failure reason for {@code failed}, at most 500 characters
   */
  record ChangeResult(Status status, String reason, Long taskId, String error) {
    /** Inbox status values of the row after one attempt. */
    public enum Status {
      DONE,
      IGNORED,
      DEFERRED,
      FAILED
    }

    public static ChangeResult done(Long taskId) {
      return new ChangeResult(Status.DONE, null, taskId, null);
    }

    public static ChangeResult ignored(String reason) {
      return new ChangeResult(Status.IGNORED, reason, null, null);
    }

    public static ChangeResult deferred() {
      return new ChangeResult(Status.DEFERRED, null, null, null);
    }

    public static ChangeResult failed(String error) {
      return new ChangeResult(Status.FAILED, null, null, error);
    }
  }
}
