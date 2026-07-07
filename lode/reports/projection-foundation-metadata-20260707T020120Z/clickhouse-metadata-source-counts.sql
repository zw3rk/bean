
SELECT expanded_source AS source, count() AS rows
FROM
(
  SELECT arrayJoin(arrayFilter(x -> x != '', splitByChar('+', source))) AS expanded_source
  FROM sentry.cnt_asset_metadata
  WHERE network = 'mainnet'
)
GROUP BY expanded_source
ORDER BY expanded_source
FORMAT TSV
