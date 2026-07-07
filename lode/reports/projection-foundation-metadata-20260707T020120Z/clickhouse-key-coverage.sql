
SELECT 'dex_pool_state_keys' AS metric,
       count() AS rows,
       uniqExact(tuple(network, dex, pool_id)) AS keys
FROM sentry.dex_pool_state FINAL
WHERE network = 'mainnet'
UNION ALL
SELECT 'cnt_asset_keys',
       count(),
       uniqExact(tuple(network, policy_id, asset_name))
FROM sentry.cnt_asset FINAL
WHERE network = 'mainnet'
FORMAT TSV
