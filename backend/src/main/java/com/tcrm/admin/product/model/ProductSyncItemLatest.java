package com.tcrm.admin.product.model;

import java.time.Instant;

/**
 * Latest sync detail of one copy, for the creator-item list filtered by source item (design §6.2):
 * status, terminal time and failure reason of the copy's most recent attempt.
 */
public class ProductSyncItemLatest {
  private Long kolItemId;
  private String status;
  private Instant finishedAt;
  private String errorMessage;

  public Long getKolItemId() {
    return kolItemId;
  }

  public void setKolItemId(Long value) {
    kolItemId = value;
  }

  public String getStatus() {
    return status;
  }

  public void setStatus(String value) {
    status = value;
  }

  public Instant getFinishedAt() {
    return finishedAt;
  }

  public void setFinishedAt(Instant value) {
    finishedAt = value;
  }

  public String getErrorMessage() {
    return errorMessage;
  }

  public void setErrorMessage(String value) {
    errorMessage = value;
  }
}
