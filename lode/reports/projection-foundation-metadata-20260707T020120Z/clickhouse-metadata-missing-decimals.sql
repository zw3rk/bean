
SELECT expanded_source AS source,
       countIf(decimals_source = '' OR decimals_source IS NULL) AS missing_decimals
FROM
(
  SELECT arrayJoin(arrayFilter(x -> x != '', splitByChar('+', source))) AS expanded_source,
         decimals_source
  FROM sentry.cnt_asset_metadata
  WHERE network = 'mainnet'
)
WHERE expanded_source IN ('cip26', 'cip68')
GROUP BY expanded_source
ORDER BY expanded_source
FORMAT TSV
