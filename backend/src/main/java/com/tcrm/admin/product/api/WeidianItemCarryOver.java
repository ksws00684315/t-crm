package com.tcrm.admin.product.api;

/**
 * Opaque carry-over of the data Weidian returned for one item (task 166).
 *
 * <p>Holds the read fields that are not synchronised but must be echoed back in {@code
 * vdian.item.update}, so the raw JSON stays inside the {@code integration} module. Callers pass the
 * instance received in {@link WeidianItemSyncApi.RemoteItem#carryOver()} back to {@link
 * WeidianItemSyncApi#update} or {@link WeidianItemSyncApi#addSku}; it has no readable members and
 * must never be constructed or inspected outside {@code integration}. The separately exposed {@code
 * attrList} JSON on {@link WeidianItemSyncApi.RemoteItem} is the task-180 baseline carry-over and
 * contains only that array.
 */
public interface WeidianItemCarryOver {}
