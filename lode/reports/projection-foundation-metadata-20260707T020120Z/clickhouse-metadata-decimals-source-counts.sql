
SELECT decimals_source AS source, count() AS rows
FROM sentry.cnt_asset_metadata
WHERE network = 'mainnet' AND decimals_source != ''
GROUP BY decimals_source
ORDER BY decimals_source
FORMAT TSV
