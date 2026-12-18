package com.tcrm.admin.order.controller;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;

/** Request to split an abnormal order or re-split its child orders by item line. */
public record OrderSplitRequest(
    @NotBlank @Size(max = 255) String reason, @NotEmpty @Size(max = 200) List<@Valid Item> items) {

  /** Target of one line: either a creator id or the non-creator target. */
  public record Item(@Positive Long orderItemId, @Positive Long kolId, Boolean nonKol) {
    @AssertTrue
    public boolean isSingleTarget() {
      return (kolId != null) != Boolean.TRUE.equals(nonKol);
    }
  }
}
