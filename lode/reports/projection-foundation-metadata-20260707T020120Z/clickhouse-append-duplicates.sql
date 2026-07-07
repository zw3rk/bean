
SELECT 'dex_swap_duplicate_groups' AS metric, count() AS groups
FROM
(
  SELECT network, dex, pool_id, tx_id, slot_no, order_ref
  FROM sentry.dex_swap
  WHERE network = 'mainnet'
  GROUP BY network, dex, pool_id, tx_id, slot_no, order_ref
  HAVING count() > 1
)
UNION ALL
SELECT 'dex_orderbook_fill_duplicate_groups', count()
FROM
(
  SELECT network, dex, tx_id, order_ref, fill_index
  FROM sentry.dex_orderbook_fill
  WHERE network = 'mainnet'
  GROUP BY network, dex, tx_id, order_ref, fill_index
  HAVING count() > 1
)
FORMAT TSV
