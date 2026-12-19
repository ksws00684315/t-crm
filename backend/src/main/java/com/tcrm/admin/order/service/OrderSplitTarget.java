package com.tcrm.admin.order.service;

/** One line's target attribution in a split or re-split request. */
public record OrderSplitTarget(Long orderItemId, Long kolId, boolean nonKol) {}
