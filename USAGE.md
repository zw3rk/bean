# USAGE

Program invocations, flags and runtime paths that agents and operators need. Add a section per
program. This file starts with the Mithril signer; other programs are documented in their own
runbooks under `lode/runbooks/`.

## Mithril full signer (optional entities)

Full runbook: `lode/runbooks/mithril-full-signer.md`. Properties:
`lode/research/multi-network/system-properties.md`.

The signer starts with `--mithril-sign --mithril-aggregator <url> --mithril-party-id <id>
--pool-keys <dir>` (`NodeConfig.java`). The three optional entities are JVM system properties,
read once at start:

```
-Dcardano.bean.mithril.csd.mode=off|shadow|sign     # CardanoStakeDistribution, default off
-Dcardano.bean.mithril.ctx.mode=off|shadow|sign     # CardanoTransactions, default off
-Dcardano.bean.mithril.cdb.mode=off|shadow|sign     # CardanoDatabase, default off (off = legacy path)
-Dcardano.bean.mithril.msd.mode=sign|shadow         # MithrilStakeDistribution, default sign, never off
-Dcardano.bean.mithril.<csd|ctx|cdb>.reenable=true  # one boot: clear that entity's persisted disable
-Dcardano.bean.mithril.csd.guard-blocks=5           # CSD waits this many blocks past the epoch start
-Dcardano.bean.mithril.metrics.timers.enabled=true  # phase timers incl. BEACON_VISIBLE_TO_POST
```

Runtime paths under `<db>/mithril` (`<db>` is `--db-dir`): `ledger/entries.log`,
`policy/state.log`, `held/<Kind>.held`, `ctx-ranges.bin`, `ctx-ranges.ckpt`, `cdb-digests.bin`,
`cdb-digests.bin.crc`. A refused store disables only its entity; copy the two stores again from
the off-box backfill.

Off-box history backfill (never on a producer; about 56 GB download on mainnet):

```
nix develop -c gradle :node-app:installDist -PbeanCutSha=<40-hex commit>
java -Xmx2g -cp 'node-app/build/install/node-app/lib/*' \
  com.zw3rk.bean.node.mithril.history.MithrilHistoryBackfillMain \
  --network mainnet --from-chunk 0 --to-chunk <N> --work-dir <dir> \
  --digests-file <certified digests list JSON>      # or --digests-url <url>
```

`--to-chunk` is inclusive and must reach `chunkNoOfSlot(db.firstSlot())` of the producer. Run the
same command again to resume. Output: `ctx-ranges.bin/.ckpt`, `cdb-digests.bin/.crc`,
`backfill.cursor` (do not copy the cursor to the producer).

Metrics on `/metrics` (`--metrics-bind <addr>` for an off-box scrape): `bean_mithril_shadow_total`,
`bean_mithril_responses_total`, `bean_mithril_entity_enabled`, `bean_mithril_timer_seconds`,
`bean_mithril_entity_events_total`.
