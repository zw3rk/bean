
SELECT 'dex_pool_state' AS metric, count() AS rows
FROM sentry.dex_pool_state FINAL
WHERE network = 'mainnet'
UNION ALL
SELECT 'dex_swap', count()
FROM sentry.dex_swap
WHERE network = 'mainnet'
UNION ALL
SELECT 'dex_orderbook_fill', count()
FROM sentry.dex_orderbook_fill
WHERE network = 'mainnet'
UNION ALL
SELECT 'cnt_asset', count()
FROM sentry.cnt_asset FINAL
WHERE network = 'mainnet'
UNION ALL
SELECT 'cnt_cip26', count()
FROM sentry.cnt_asset FINAL
WHERE network = 'mainnet' AND (trim(ticker) != '' OR trim(name) != '' OR decimals != 0)
FORMAT TSV
