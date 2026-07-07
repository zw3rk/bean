
SELECT countIf(decimals IS NOT NULL AND (decimals_source = '' OR decimals_source IS NULL)) AS orphan_decimals
FROM sentry.cnt_asset_metadata
WHERE network = 'mainnet'
FORMAT TSV
