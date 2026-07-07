
SELECT 'metadata_keys' AS metric,
       count() AS rows,
       uniqExact(tuple(network, policy_id, asset_name)) AS keys
FROM sentry.cnt_asset_metadata
WHERE network = 'mainnet'
FORMAT TSV
