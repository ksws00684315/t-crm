package com.tcrm.admin.product.api;

/**
 * Opaque carry-over of the data Weidian returned for one item (task 166).
 *
 * <p>Holds the read fields that are not synchronised but must be echoed back in {@code
 * vdian.item.update}, so the raw JSON stays inside the {@code integration} module. Callers pass the
 * instance received in {@link WeidianItemSyncApi.RemoteItem#carryOver()} back to {@link
 * WeidianItemSyncApi#update} or {@link WeidianItemSyncApi#addSku}; it has no readable members and
 * must never be constructed or inspected outside {@code integration}.
 */
public interface WeidianItemCarryOver {}
