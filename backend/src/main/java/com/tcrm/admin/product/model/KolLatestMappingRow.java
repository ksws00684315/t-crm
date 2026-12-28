package com.tcrm.admin.product.model;

import java.time.Instant;

/** Latest current-mapping creation time of one KOL (idle cleanup gate, ADR-043). */
public class KolLatestMappingRow {
  private Long kolId;
  private Instant latestCreateTime;

  public Long getKolId() {
    return kolId;
  }

  public void setKolId(Long value) {
    this.kolId = value;
  }

  public Instant getLatestCreateTime() {
    return latestCreateTime;
  }

  public void setLatestCreateTime(Instant value) {
    this.latestCreateTime = value;
  }
}
