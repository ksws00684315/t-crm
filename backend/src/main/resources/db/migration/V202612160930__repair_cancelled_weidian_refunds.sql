-- Only repair previously unresolved Weidian cancellations. Let the existing retry worker
-- evaluate other refunds, settlement evidence and withdrawal holds for each paid order.
WITH repaired AS (
    UPDATE crm_refund
       SET refund_status = 'CLOSED'
     WHERE raw_status = '9' AND refund_status = 'UNKNOWN' AND NOT is_deleted
    RETURNING tenant_id, order_id
)
UPDATE crm_order o
   SET settlement_recompute_failures = 1
 WHERE o.settlement_recompute_failures = 0
   AND o.pay_time IS NOT NULL AND NOT o.is_deleted
   AND EXISTS (SELECT 1 FROM repaired r
                WHERE r.tenant_id = o.tenant_id AND r.order_id = o.id);
