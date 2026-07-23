---
type: Report
title: "PKG-07B-R3 exact API-remediation fan-out at b3acb8fae"
date: 2026-07-23
---

# PKG-07B-R3 exact API-remediation fan-out at `b3acb8fae`

## Result and authority

This documentation-only regeneration assigns all **1,189** non-`PROPOSED` rows in
[`bean-supported-api.tsv`](../../config/architecture/bean-supported-api.tsv) exactly once to 84
bounded child cards: 17 Bitgongjakso code cards, 52 Kalxas code cards, and 15
closure/build/runtime evidence cards. No card has more than 14 current consumer paths. The input is
pinned by:

- fan-out base: `b3acb8fae738d23c82a07e0f0378cab2031fe963`;
- census base carried by every table row:
  `c3a432a6d9665e097225efc276faf43e27dddd35`;
- table SHA-256:
  `771a9db80f1b3ca7f88d07853c6bc4f395b6b4ef3152f3c213e2640d8755505f`;
- exact sorted `(child_id, row_id)` map SHA-256:
  `59f76de2d52121c622bbf1ff01ad7c3b0a33cf9e91b020ab47319799e9c132fd`; and
- complete Appendix B hash-block SHA-256:
  `653eeed34ff0bf95b5e31fdd28e7c7aaeb5a1f99e6bad2b500e755d761a072f1`.

This report grants no product lease and changes no API classification. `D-02B`, `D-06`, and both
repository-specific `D-01B` tuples remain blocked. Publication, source cuts, remote repository
creation, deployment, and live-system work are also blocked.

The final R3 table has 1,706 data rows: the 1,189-row remediation domain is exact, and its 517
`PROPOSED` provider-signature rows are excluded. The domain is every table row whose `status` is not
`PROPOSED`. It contains 1,110 code-remediation rows and 79 closure/build/runtime evidence rows. A
metadata row is not code work and cannot be made green merely by removing an import.

## Exact-row and exact-path semantics

Appendix A is the normative row map. Current `consumer_path` and `provider_source` sets derived from
it are **candidates only**, never write authority. Before any child starts, the coordinator must
record one literal lease containing all of:

1. the card's complete exact mapped row-ID set and a literal subset of existing consumer/provider
   paths;
2. every absent-at-base new production path, with owner, project/module, source set, Java package,
   and seam/facade/projection role;
3. literal positive and negative test paths;
4. every build, configuration, documentation, or evidence path; and
5. the explicit lanes, branch, worktree, base, quiet-window assertion, and owner-manifest
   compatibility check.

No directory, prefix, or glob grants recursive authority. Every new production file requires
coordinator review and an explicit product lane. Immediately before issuance, the coordinator must
assert that every path listed as new production is absent at the exact lease base. Shared existing
or proposed paths serialize. Discovering another path stops the child until the ledger is amended;
it does not widen the lease.

The following commands materialize exact paths after extracting the map:

```sh
report=lode/reports/2026-07-23-pkg-07b-api-remediation-fanout-b3acb8fae.md
table=config/architecture/bean-supported-api.tsv
spec_file=$(mktemp)
map_file=$(mktemp)
trap 'rm -f "$spec_file" "$map_file"' EXIT
awk '/^PKG07B_ROW_MAP_BEGIN$/{in_map=1;next}
     /^PKG07B_ROW_MAP_END$/{in_map=0}
     in_map{print}' "$report" >"$spec_file"
awk -F '\t' '
  {
    n=split($3, token, ",")
    for (i=1; i<=n; i++) {
      if (token[i] ~ /^API-[0-9][0-9][0-9][0-9]\.\.API-[0-9][0-9][0-9][0-9]$/) {
        first=substr(token[i], 5, 4)+0
        last=substr(token[i], length(token[i])-3, 4)+0
        for (id=first; id<=last; id++) printf "%s\tAPI-%04d\n", $1, id
      } else {
        print $1 "\t" token[i]
      }
    }
  }
' "$spec_file" >"$map_file"

child_id=B02-FUZZER-N2C
awk -F '\t' -v c="$child_id" '
  NR==FNR { if ($1 == c) wanted[$2]=1; next }
  FNR > 1 && ($1 in wanted) && $6 != "-" { paths[$6]=1 }
  END { for (path in paths) print path }
' "$map_file" "$table" | LC_ALL=C sort
awk -F '\t' -v c="$child_id" '
  NR==FNR { if ($1 == c) wanted[$2]=1; next }
  FNR > 1 && ($1 in wanted) && $9 != "-" { paths[$9]=1 }
  END { for (path in paths) print path }
' "$map_file" "$table" | LC_ALL=C sort
```

## Normative card contract

The tables below plus this section constitute the complete child cards. Exact child prerequisites
are **only** the third field of the normative DAG; card tables name external gates, lanes, focused
tests, and module gates without introducing shorthand prerequisites.

All code cards additionally require:

1. TDD on literal, separately leased test files: demonstrate a negative import/API/behavior failure,
   make the narrow seam or consumer migration green, and retain positive and negative coverage.
2. `nix develop --accept-flake-config -c gradle <gate modules> --offline --console=plain
   --max-workers=1`, followed by `nix develop --accept-flake-config -c bash
   scripts/check-bean-supported-api.sh`.
3. Acceptance only when a fresh census contains none of the card's mapped rows as
   `adapter-needed`, `prohibited`, blocked, or overapproximated, and introduces no replacement
   remediation row. Removal, a narrow supported projection/facade, or an owner-approved exception
   recorded in the table are the only valid dispositions.
4. Stop when the work would revise D-02A, expose a current implementation because it is `public`,
   suppress `jdeps`/metadata, broaden a facade to application state, cross an unleased path or active
   hot lane, change behavior/wire bytes without an accepted contract, or fail to define a stable
   lockstep seam. Return evidence; keep D-02B/publication/cut blocked.

Concrete gate codes retain their R2 meanings: `N2C` requires the accepted session facade and
loopback lifecycle tests; `LEDGER` requires an owner-approved immutable projection and byte/rollback
tests; `OBS` permits immutable observation DTOs only; `STORAGE` requires a read-only storage seam;
`INTERNAL` relocates or retires operational consumers rather than exporting node internals; and
`META` requires measured resolved artifacts/configurations on the named platforms.

## Child dependency order

The R3 order is fail-closed. PKG-13A and the completed PKG-13B/B01 and PKG-13C/K01 migrations are
already present at the frozen base; completed cards do not remain in the active DAG. The ledger,
observation, storage, internal-removal, artifact, D-02B, D-06, distribution, and final-freeze order
otherwise remains the R2 contract.

The following tab-separated DAG is normative. The first column is a stable topological rank; the
third column is `-` or a comma-separated list of child prerequisites.

PKG07B_CHILD_ORDER_BEGIN
20	B02-FUZZER-N2C	-
20	B03-WALLET-LEDGER	-
20	B04-NODE-LEDGER-CORE	B10-NODE-STORAGE
20	B05-NODE-LEDGER-REPLAY	B08-NODE-CONSENSUS-OBS
20	B06-NODE-LEDGER-RELAY	B09-RELAY-SIGNATURE
30	B07-FUZZER-LEDGER	B02-FUZZER-N2C
10	B08-NODE-CONSENSUS-OBS	-
10	B09-RELAY-SIGNATURE	-
10	B10-NODE-STORAGE	-
20	B11A-RELAY-RESPONDER-INTERNAL	B09-RELAY-SIGNATURE
30	B11B-RELAY-BLOCK-PUSH-INTERNAL	B11A-RELAY-RESPONDER-INTERNAL
40	B11C-RELAY-FOLLOW-SWARM-INTERNAL	B11B-RELAY-BLOCK-PUSH-INTERNAL
50	B11D-RELAY-OPS-INTERNAL	B11C-RELAY-FOLLOW-SWARM-INTERNAL
30	B12-NODE-ROOT-INTERNAL	B04-NODE-LEDGER-CORE,B10-NODE-STORAGE
40	B13-NODE-REPLAY-INTERNAL	B05-NODE-LEDGER-REPLAY,B08-NODE-CONSENSUS-OBS,B10-NODE-STORAGE
20	B14-NODE-AUX-INTERNAL	B09-RELAY-SIGNATURE
50	B15-BENCHMARK-INTERNAL	B12-NODE-ROOT-INTERNAL
10	K02A-INDEX-ACCOUNTING-BOOTSTRAP-CHECKPOINT	-
20	K02B-INDEX-ACCOUNTING-CORE	K02A-INDEX-ACCOUNTING-BOOTSTRAP-CHECKPOINT
70	K02C-INDEX-ACCOUNTING-GOV-RATIFY	K02B-INDEX-ACCOUNTING-CORE,K03F-INDEX-GOV-RATIFY-ENACTMENT
60	K02D-INDEX-ACCOUNTING-SEED	K02B-INDEX-ACCOUNTING-CORE,K03D-INDEX-GOV-TRACKER
10	K02E-INDEX-LEDGER-PROJECTION-CERTS	-
20	K02F-INDEX-LEDGER-PROJECTION-CORE	K02E-INDEX-LEDGER-PROJECTION-CERTS
70	K02G-INDEX-LEDGER-PROJECTION-GOV	K02E-INDEX-LEDGER-PROJECTION-CERTS,K02F-INDEX-LEDGER-PROJECTION-CORE,K03F-INDEX-GOV-RATIFY-ENACTMENT
30	K03A-INDEX-GOV-RATIFY-INPUTS	K02B-INDEX-ACCOUNTING-CORE
40	K03B-INDEX-GOV-COMMITTEE	K03A-INDEX-GOV-RATIFY-INPUTS
20	K03C-INDEX-GOV-EPOCH-SCHEDULE	K02A-INDEX-ACCOUNTING-BOOTSTRAP-CHECKPOINT
50	K03D-INDEX-GOV-TRACKER	K03A-INDEX-GOV-RATIFY-INPUTS,K03B-INDEX-GOV-COMMITTEE
30	K03E-INDEX-GOV-PRECONWAY-UPDATES	K03C-INDEX-GOV-EPOCH-SCHEDULE
60	K03F-INDEX-GOV-RATIFY-ENACTMENT	K03A-INDEX-GOV-RATIFY-INPUTS,K03D-INDEX-GOV-TRACKER
30	K03G-INDEX-GOV-WITHDRAWALS	K02F-INDEX-LEDGER-PROJECTION-CORE
90	K04A-INDEX-LEDGER-PROJECTION	K02A-INDEX-ACCOUNTING-BOOTSTRAP-CHECKPOINT,K02B-INDEX-ACCOUNTING-CORE,K02C-INDEX-ACCOUNTING-GOV-RATIFY,K02D-INDEX-ACCOUNTING-SEED,K02E-INDEX-LEDGER-PROJECTION-CERTS,K02F-INDEX-LEDGER-PROJECTION-CORE,K02G-INDEX-LEDGER-PROJECTION-GOV,K03A-INDEX-GOV-RATIFY-INPUTS,K03B-INDEX-GOV-COMMITTEE,K03C-INDEX-GOV-EPOCH-SCHEDULE,K03D-INDEX-GOV-TRACKER,K03E-INDEX-GOV-PRECONWAY-UPDATES,K03F-INDEX-GOV-RATIFY-ENACTMENT,K03G-INDEX-GOV-WITHDRAWALS
100	K04B-INDEX-LEDGER-ASSET	K04A-INDEX-LEDGER-PROJECTION
100	K04C1-INDEX-LEDGER-DOMAIN-CORE	K04A-INDEX-LEDGER-PROJECTION
110	K04C2-INDEX-LEDGER-DOMAIN-STORAGE	K04C1-INDEX-LEDGER-DOMAIN-CORE
120	K05A-INDEX-HTTP-CARDANOSCAN	K04B-INDEX-LEDGER-ASSET,K04C2-INDEX-LEDGER-DOMAIN-STORAGE
120	K05B-INDEX-HTTP-ENTITY-KUPO	K04B-INDEX-LEDGER-ASSET,K04C2-INDEX-LEDGER-DOMAIN-STORAGE
120	K05C-INDEX-HTTP-DEX-RICH	K04B-INDEX-LEDGER-ASSET,K04C2-INDEX-LEDGER-DOMAIN-STORAGE
120	K05D-INDEX-HTTP-LEDGER-ENTITY	K04B-INDEX-LEDGER-ASSET,K04C2-INDEX-LEDGER-DOMAIN-STORAGE
120	K05E-INDEX-HTTP-OGMIOS-CODEC	K04B-INDEX-LEDGER-ASSET,K04C2-INDEX-LEDGER-DOMAIN-STORAGE
130	K05F-INDEX-HTTP-OGMIOS-VALUE-TX	K05E-INDEX-HTTP-OGMIOS-CODEC
120	K06A-INDEX-SCAN-FOUNDATION	K04C2-INDEX-LEDGER-DOMAIN-STORAGE
130	K06B-INDEX-SCAN-BLOCK-NETWORK	K06A-INDEX-SCAN-FOUNDATION,K13-INDEX-CONSENSUS-OBS
140	K06C-INDEX-SCAN-GOV	K06B-INDEX-SCAN-BLOCK-NETWORK
150	K06D-INDEX-SCAN-JSON	K06C-INDEX-SCAN-GOV
160	K06E-INDEX-SCAN-POOL	K06D-INDEX-SCAN-JSON
170	K06F-INDEX-SCAN-TX	K06E-INDEX-SCAN-POOL
120	K07A1-INDEX-DEX-CORE-TRADE	K04C1-INDEX-LEDGER-DOMAIN-CORE
130	K07A2-INDEX-DEX-PENDING-POOL	K07A1-INDEX-DEX-CORE-TRADE
140	K07B-INDEX-LEDGER-DEX-MIN-MUESLI	K07A2-INDEX-DEX-PENDING-POOL
140	K07C-INDEX-LEDGER-DEX-SPLASH-SUNDAE	K07A2-INDEX-DEX-PENDING-POOL
120	K08-INDEX-LEDGER-BACKEND	K02G-INDEX-LEDGER-PROJECTION-GOV,K04C2-INDEX-LEDGER-DOMAIN-STORAGE,K18-INDEX-STORAGE-CORE
120	K09A-INDEX-CNT	K04B-INDEX-LEDGER-ASSET
130	K09B-INDEX-POOL	K09A-INDEX-CNT
140	K09C-INDEX-DEFI	K07A2-INDEX-DEX-PENDING-POOL,K09A-INDEX-CNT
120	K09D-INDEX-UTXORPC	K04C2-INDEX-LEDGER-DOMAIN-STORAGE
120	K10-INDEX-LEDGER-INGEST	K04A-INDEX-LEDGER-PROJECTION,K04C2-INDEX-LEDGER-DOMAIN-STORAGE,K13-INDEX-CONSENSUS-OBS
130	K11-SENTRY-LEDGER-VALIDATOR	K10-INDEX-LEDGER-INGEST
130	K12-SENTRY-LEDGER-PIPE	K10-INDEX-LEDGER-INGEST
10	K13-INDEX-CONSENSUS-OBS	-
10	K14-SENTRY-PROTOCOL-SIGNATURE	-
10	K15-ROLLBACK-SIGNATURE	-
10	K16-LEIOS-OBS-INTERNAL	-
20	K17-LEIOS-WIRE	K16-LEIOS-OBS-INTERNAL
10	K18-INDEX-STORAGE-CORE	-
20	K19-INDEX-STORAGE-PIPE	K15-ROLLBACK-SIGNATURE,K18-INDEX-STORAGE-CORE
20	K20-SENTRY-STORAGE	K18-INDEX-STORAGE-CORE
10	K21-FROM-GENESIS-D04B	-
140	K22-VALIDATION-INTERNAL	K10-INDEX-LEDGER-INGEST,K11-SENTRY-LEDGER-VALIDATOR
100	M01-NODE-APP-ARTIFACT	B11A-RELAY-RESPONDER-INTERNAL,B11B-RELAY-BLOCK-PUSH-INTERNAL,B11C-RELAY-FOLLOW-SWARM-INTERNAL,B11D-RELAY-OPS-INTERNAL,B12-NODE-ROOT-INTERNAL,B13-NODE-REPLAY-INTERNAL,B14-NODE-AUX-INTERNAL,B15-BENCHMARK-INTERNAL,K21-FROM-GENESIS-D04B,M07-TXFUZZER-INTEGRATION
190	M02-CORE-ARTIFACT-D06	M11-RESOLVED-CLOSURE
190	M03-NETWORK-ARTIFACT-D06	M11-RESOLVED-CLOSURE
190	M04-ADAPTER-ARTIFACT-D06	M11-RESOLVED-CLOSURE
180	M05-BITGONG-CONFIG	B02-FUZZER-N2C,B03-WALLET-LEDGER,B04-NODE-LEDGER-CORE,B05-NODE-LEDGER-REPLAY,B06-NODE-LEDGER-RELAY,B07-FUZZER-LEDGER,M07-TXFUZZER-INTEGRATION
180	M06-BITGONG-MIXED-CONFIG	B11A-RELAY-RESPONDER-INTERNAL,B11B-RELAY-BLOCK-PUSH-INTERNAL,B11C-RELAY-FOLLOW-SWARM-INTERNAL,B11D-RELAY-OPS-INTERNAL,B12-NODE-ROOT-INTERNAL,B13-NODE-REPLAY-INTERNAL,B14-NODE-AUX-INTERNAL,B15-BENCHMARK-INTERNAL,M01-NODE-APP-ARTIFACT
90	M07-TXFUZZER-INTEGRATION	B02-FUZZER-N2C,B07-FUZZER-LEDGER
180	M08A-KALXAS-INDEX-CONFIG	K02A-INDEX-ACCOUNTING-BOOTSTRAP-CHECKPOINT,K02B-INDEX-ACCOUNTING-CORE,K02C-INDEX-ACCOUNTING-GOV-RATIFY,K02D-INDEX-ACCOUNTING-SEED,K02E-INDEX-LEDGER-PROJECTION-CERTS,K02F-INDEX-LEDGER-PROJECTION-CORE,K02G-INDEX-LEDGER-PROJECTION-GOV,K03A-INDEX-GOV-RATIFY-INPUTS,K03B-INDEX-GOV-COMMITTEE,K03C-INDEX-GOV-EPOCH-SCHEDULE,K03D-INDEX-GOV-TRACKER,K03E-INDEX-GOV-PRECONWAY-UPDATES,K03F-INDEX-GOV-RATIFY-ENACTMENT,K03G-INDEX-GOV-WITHDRAWALS,K04A-INDEX-LEDGER-PROJECTION,K04B-INDEX-LEDGER-ASSET,K04C1-INDEX-LEDGER-DOMAIN-CORE,K04C2-INDEX-LEDGER-DOMAIN-STORAGE,K05A-INDEX-HTTP-CARDANOSCAN,K05B-INDEX-HTTP-ENTITY-KUPO,K05C-INDEX-HTTP-DEX-RICH,K05D-INDEX-HTTP-LEDGER-ENTITY,K05E-INDEX-HTTP-OGMIOS-CODEC,K05F-INDEX-HTTP-OGMIOS-VALUE-TX,K06A-INDEX-SCAN-FOUNDATION,K06B-INDEX-SCAN-BLOCK-NETWORK,K06C-INDEX-SCAN-GOV,K06D-INDEX-SCAN-JSON,K06E-INDEX-SCAN-POOL,K06F-INDEX-SCAN-TX,K07A1-INDEX-DEX-CORE-TRADE,K07A2-INDEX-DEX-PENDING-POOL,K07B-INDEX-LEDGER-DEX-MIN-MUESLI,K07C-INDEX-LEDGER-DEX-SPLASH-SUNDAE,K08-INDEX-LEDGER-BACKEND,K09A-INDEX-CNT,K09B-INDEX-POOL,K09C-INDEX-DEFI,K09D-INDEX-UTXORPC,K10-INDEX-LEDGER-INGEST,K13-INDEX-CONSENSUS-OBS,K15-ROLLBACK-SIGNATURE,K16-LEIOS-OBS-INTERNAL,K17-LEIOS-WIRE,K18-INDEX-STORAGE-CORE,K19-INDEX-STORAGE-PIPE,K22-VALIDATION-INTERNAL
180	M08B-KALXAS-SENTRY-CONFIG	K11-SENTRY-LEDGER-VALIDATOR,K12-SENTRY-LEDGER-PIPE,K14-SENTRY-PROTOCOL-SIGNATURE,K20-SENTRY-STORAGE
180	M10-FROMGEN-CONFIG-D04B	K21-FROM-GENESIS-D04B
185	M11-RESOLVED-CLOSURE	M01-NODE-APP-ARTIFACT,M05-BITGONG-CONFIG,M06-BITGONG-MIXED-CONFIG,M07-TXFUZZER-INTEGRATION,M08A-KALXAS-INDEX-CONFIG,M08B-KALXAS-SENTRY-CONFIG,M10-FROMGEN-CONFIG-D04B
200	M12-BITGONG-DIST	M05-BITGONG-CONFIG,M06-BITGONG-MIXED-CONFIG,M07-TXFUZZER-INTEGRATION,M11-RESOLVED-CLOSURE
200	M13-KALXAS-DIST	M08A-KALXAS-INDEX-CONFIG,M08B-KALXAS-SENTRY-CONFIG,M10-FROMGEN-CONFIG-D04B,M11-RESOLVED-CLOSURE
200	M14-CRYPTO-NATIVE-D06	M02-CORE-ARTIFACT-D06,M11-RESOLVED-CLOSURE
200	M15-STORAGE-NATIVE-D06	M04-ADAPTER-ARTIFACT-D06,M11-RESOLVED-CLOSURE
PKG07B_CHILD_ORDER_END

Three prerequisite sets deserve explicit human reconciliation:

- `M01` retains exactly its ten R2 internal prerequisites.
- `M08A` has exactly 47 bean-index cards: it includes `K22`, excludes the sentry-only `K11`,
  `K12`, `K14`, and `K20`, excludes blocked from-genesis `K21`, and no longer includes completed
  `K01`.
- `K12` has exactly `K10` as its child prerequisite. LP-DEC and PKG-15 are external gates.

## Bitgongjakso code child cards

| Child | Owner / consumers | Classification / family | Prerequisites and order | Proposed lanes | Concrete gate modules / code |
|---|---|---|---|---|---|
| `B02-FUZZER-N2C` | Bitgongjakso / `tx-fuzzer` | adapter-needed / raw N2C session + lifecycle | PKG-13A and accepted PKG-13B feedback are present at base; before M07 | B+F | `:network-mux:check :network-protocols:check :tx-fuzzer:check`; N2C |
| `B03-WALLET-LEDGER` | Bitgongjakso / `bean-wallet` | adapter-needed / wallet transaction read model | LP-DEC; PKG-13B is present at base so session and domain changes do not mix | B+F | `:ledger-conway:check :bean-wallet:check`; LEDGER |
| `B04-NODE-LEDGER-CORE` | Bitgongjakso / node operational root | adapter-needed / checkpoint/operational ledger projection | LP-DEC; LEAN-01 quiet B/F window | B+F | `:ledger-byron:check :ledger-conway:check :node-app:check`; LEDGER |
| `B05-NODE-LEDGER-REPLAY` | Bitgongjakso / replay tools | adapter-needed / replay ledger projection | LP-DEC; after B08 observation contract | B+F | `:ledger-conway:check :node-app:check`; LEDGER |
| `B06-NODE-LEDGER-RELAY` | Bitgongjakso / relay + sync tools | adapter-needed / relay/sync ledger projection | LP-DEC and B09 contract; quiet B/F | B+F | `:ledger-conway:check :node-app:check`; LEDGER |
| `B07-FUZZER-LEDGER` | Bitgongjakso / `tx-fuzzer` | adapter-needed / fuzzer transaction projection | LP-DEC; after B02; before M07 | B+F | `:ledger-conway:check :tx-fuzzer:check`; LEDGER |
| `B08-NODE-CONSENSUS-OBS` | Bitgongjakso / replay tools | adapter-needed / consensus observation | accepted immutable replay-observation contract; before B05/B13 | B+F | `:consensus:check :node-app:check`; OBS |
| `B09-RELAY-SIGNATURE` | Bitgongjakso / relay tools | adapter-needed / provider-signature adapter | accepted relay/follow SPI and quiet B/F; child order only from DAG | B+F | `:network-protocols:check :node-app:check`; OBS |
| `B10-NODE-STORAGE` | Bitgongjakso / operational/replay/relay tools | adapter-needed / settled-block/storage seam | accepted read-only storage seam; before B12/B13 | B+F | `:storage:check :node-app:check`; STORAGE |
| `B11A-RELAY-RESPONDER-INTERNAL` | Bitgongjakso / relay responders | prohibited / responder, mempool, Leios internals | LEAN-01 quiet window | B+F | `:network-protocols:check :node-app:check`; INTERNAL; responder/mempool/Leios negative boundary |
| `B11B-RELAY-BLOCK-PUSH-INTERNAL` | Bitgongjakso / relay block push | prohibited / block-push and storage internals | LEAN-01 quiet window | B+F | `:storage:check :node-app:check`; INTERNAL; block-push rollback and corruption |
| `B11C-RELAY-FOLLOW-SWARM-INTERNAL` | Bitgongjakso / relay follow/swarm | prohibited / follower, peer, swarm internals | LEAN-01 quiet window | B+F | `:network-protocols:check :node-app:check`; INTERNAL; follow duplicate/out-of-order |
| `B11D-RELAY-OPS-INTERNAL` | Bitgongjakso / relay operations | prohibited / probe, health, service internals | LEAN-01 quiet window | B+F | `:node-app:check`; INTERNAL; health/probe failure paths |
| `B12-NODE-ROOT-INTERNAL` | Bitgongjakso / operational root tools | prohibited / node/checkpoint/Mempool/ChainDb internals | B04+B10, then LEAN-01 relocation/retirement | B+F | `:node-app:check`; INTERNAL |
| `B13-NODE-REPLAY-INTERNAL` | Bitgongjakso / replay tools | prohibited / active node internals | B05+B08+B10, then LEAN-01 relocation | B+F | `:consensus:check :node-app:check`; INTERNAL |
| `B14-NODE-AUX-INTERNAL` | Bitgongjakso / Leios/localclient/sync/forge tools | prohibited / node-app and ForgeLoop internals | matching supported seam or retirement; quiet B/F | B+F | `:network-protocols:check :node-app:check`; INTERNAL |
| `B15-BENCHMARK-INTERNAL` | Bitgongjakso / operational benchmarks | prohibited / Mempool and node-app internals | LEAN-05 executable disposition; after B12 | B+F | `:benchmark:check :node-app:check`; INTERNAL |

## Kalxas code child cards

| Child | Owner / consumers | Classification / family | Prerequisites and order | Proposed lanes | Concrete gate modules / code |
|---|---|---|---|---|---|
| `K02A-INDEX-ACCOUNTING-BOOTSTRAP-CHECKPOINT` | Kalxas / accounting bootstrap | adapter-needed / checkpoint and accounting bootstrap | LP-DEC; child order only from DAG | B+C | `:ledger-conway:check :bean-index:check`; LEDGER; checkpoint/bootstrap vectors |
| `K02B-INDEX-ACCOUNTING-CORE` | Kalxas / accounting history and projection | adapter-needed / accounting core | LP-DEC; child order only from DAG | B+C | same modules; LEDGER; accounting history/projection replay |
| `K02C-INDEX-ACCOUNTING-GOV-RATIFY` | Kalxas / governance accounting | adapter-needed / governance, enactment, ratification, and proposal projection | LP-DEC; after K03 ratify/enactment shapes | B+C | same modules; LEDGER; governance-state and proposal-update vectors |
| `K02D-INDEX-ACCOUNTING-SEED` | Kalxas / accounting seed | adapter-needed / seed projection | LP-DEC; after governance tracker shapes | B+C | same modules; LEDGER; seed creation and replay identity |
| `K02E-INDEX-LEDGER-PROJECTION-CERTS` | Kalxas / certificate projection | adapter-needed / certificates and credential changes | LP-DEC; independent projection foundation | B+C | same modules; LEDGER; certificate apply/rollback vectors |
| `K02F-INDEX-LEDGER-PROJECTION-CORE` | Kalxas / ledger projection core | adapter-needed / core ledger projection | LP-DEC; after certificate projection | B+C | same modules; LEDGER; projection transition/rollback identity |
| `K02G-INDEX-LEDGER-PROJECTION-GOV` | Kalxas / governance ledger projection | adapter-needed / governance projection | LP-DEC; after certificate/core and K03 ratify/enactment shapes | B+C | same modules; LEDGER; governance projection equivalence |
| `K03A-INDEX-GOV-RATIFY-INPUTS` | Kalxas / ratify inputs | adapter-needed / ratify projection | LP-DEC | B+C | `:ledger-conway:check :bean-index:check`; LEDGER; ratify input vectors |
| `K03B-INDEX-GOV-COMMITTEE` | Kalxas / committee state | adapter-needed / committee projection | LP-DEC; after ratify inputs | B+C | same modules; LEDGER; committee authorization/expiry |
| `K03C-INDEX-GOV-EPOCH-SCHEDULE` | Kalxas / epoch schedule | adapter-needed / epoch-boundary governance scheduling | LP-DEC; after accounting bootstrap | B+C | same modules; LEDGER; epoch transition/schedule vectors |
| `K03D-INDEX-GOV-TRACKER` | Kalxas / governance tracker | adapter-needed / tracked governance state | LP-DEC; after ratify inputs and committee shapes | B+C | same modules; LEDGER; tracker transition/replay identity |
| `K03E-INDEX-GOV-PRECONWAY-UPDATES` | Kalxas / pre-Conway governance | adapter-needed / legacy update fold | LP-DEC; after epoch schedule | B+C | same modules; LEDGER; era-transition and update vectors |
| `K03F-INDEX-GOV-RATIFY-ENACTMENT` | Kalxas / ratification and enactment | adapter-needed / ratify/enact projection | LP-DEC; after ratify inputs and governance tracker | B+C | same modules; LEDGER; accepted/rejected/enacted actions |
| `K03G-INDEX-GOV-WITHDRAWALS` | Kalxas / withdrawals | adapter-needed / withdrawal projection | LP-DEC; after projection core | B+C | same modules; LEDGER; credential/withdrawal vectors |
| `K04A-INDEX-LEDGER-PROJECTION` | Kalxas / projector/bootstrap | adapter-needed / block and bootstrap projection | LP-DEC; after K02/K03 shape decisions | B+C | `:ledger-byron:check :ledger-conway:check :bean-index:check`; LEDGER |
| `K04B-INDEX-LEDGER-ASSET` | Kalxas / asset/CNT/handle projection | adapter-needed / asset projection | LP-DEC; after K04A block projection | B+C | `:ledger-conway:check :bean-index:check`; LEDGER |
| `K04C1-INDEX-LEDGER-DOMAIN-CORE` | Kalxas / domain core | adapter-needed / model/query/mutation DTO | LP-DEC | B+C | `:ledger-conway:check :bean-index:check`; LEDGER; value/transaction mutation |
| `K04C2-INDEX-LEDGER-DOMAIN-STORAGE` | Kalxas / domain storage implementations | adapter-needed / storage-facing DTO | LP-DEC | B+C | same modules; LEDGER; persistence/rollback |
| `K05A-INDEX-HTTP-CARDANOSCAN` | Kalxas / Cardanoscan | adapter-needed / HTTP projection | LP-DEC; public JSON contract | B+C+E | `:ledger-conway:check :bean-index:check`; LEDGER; Cardanoscan goldens |
| `K05B-INDEX-HTTP-ENTITY-KUPO` | Kalxas / entity and Kupo | adapter-needed / HTTP projection | LP-DEC; public JSON contract | B+C+E | same modules; LEDGER; entity/Kupo goldens |
| `K05C-INDEX-HTTP-DEX-RICH` | Kalxas / DEX and rich HTTP | adapter-needed / HTTP projection | LP-DEC; public JSON contract | B+C+E | same modules; LEDGER; DEX/rich goldens |
| `K05D-INDEX-HTTP-LEDGER-ENTITY` | Kalxas / ledger entities | adapter-needed / entity projection | LP-DEC; public JSON contract | B+C+E | same modules; LEDGER; entity pagination/errors |
| `K05E-INDEX-HTTP-OGMIOS-CODEC` | Kalxas / Ogmios codec | adapter-needed / error and codec projection | LP-DEC; Ogmios schema | B+C+E | same modules; LEDGER; malformed/error/schema vectors |
| `K05F-INDEX-HTTP-OGMIOS-VALUE-TX` | Kalxas / Ogmios values/transactions | adapter-needed / value and tx projection | LP-DEC; Ogmios schema | B+C+E | same modules; LEDGER; value/tx serialization |
| `K06A-INDEX-SCAN-FOUNDATION` | Kalxas / scan foundation | adapter-needed / scan base projection | LP-DEC; scan contract | B+C+E | `:ledger-conway:check :bean-index:check`; LEDGER; base routes |
| `K06B-INDEX-SCAN-BLOCK-NETWORK` | Kalxas / block/network scan | adapter-needed / block projection | LP-DEC; scan contract | B+C+E | `:consensus:check :ledger-conway:check :bean-index:check`; LEDGER; block/network |
| `K06C-INDEX-SCAN-GOV` | Kalxas / governance scan | adapter-needed / governance projection | LP-DEC; scan contract | B+C+E | same modules; LEDGER; governance endpoints |
| `K06D-INDEX-SCAN-JSON` | Kalxas / scan JSON | adapter-needed / JSON codec projection | LP-DEC; scan contract | B+C+E | same modules; LEDGER; malformed/round-trip JSON |
| `K06E-INDEX-SCAN-POOL` | Kalxas / pool scan | adapter-needed / pool projection | LP-DEC; scan contract | B+C+E | same modules; LEDGER; pool lifecycle |
| `K06F-INDEX-SCAN-TX` | Kalxas / transaction scan | adapter-needed / transaction projection | LP-DEC; scan contract | B+C+E | same modules; LEDGER; multi-era tx vectors |
| `K07A1-INDEX-DEX-CORE-TRADE` | Kalxas / DEX core/trades | adapter-needed / DEX transaction projection | LP-DEC and PKG-08A/B | B+C | `:ledger-conway:check :bean-index:check`; LEDGER; trade vectors |
| `K07A2-INDEX-DEX-PENDING-POOL` | Kalxas / pending orders/pools | adapter-needed / pending/pool projection | LP-DEC and PKG-08A/B | B+C | same modules; LEDGER; pending lifecycle |
| `K07B-INDEX-LEDGER-DEX-MIN-MUESLI` | Kalxas / Genius/Minswap/Muesli adapters | adapter-needed / protocol-specific DEX projection | PKG-08A/B; child order only from DAG | B+C | `:ledger-conway:check :bean-index:check`; LEDGER; protocol vectors |
| `K07C-INDEX-LEDGER-DEX-SPLASH-SUNDAE` | Kalxas / Spectrum/Splash/Sundae/Wing adapters | adapter-needed / protocol-specific DEX projection | PKG-08A/B; child order only from DAG | B+C | `:ledger-conway:check :bean-index:check`; LEDGER; protocol vectors |
| `K08-INDEX-LEDGER-BACKEND` | Kalxas / index backends + anchors | adapter-needed / checkpoint/backend projection | LP-DEC; child order only from DAG | B+C | `:ledger-conway:check :bean-index:check`; LEDGER; storage behavior |
| `K09A-INDEX-CNT` | Kalxas / CNT | adapter-needed / asset metadata projection | LP-DEC; API contract | B+C+E | `:ledger-conway:check :bean-index:check`; LEDGER; CIP/asset vectors |
| `K09B-INDEX-POOL` | Kalxas / pools | adapter-needed / pool analytics projection | LP-DEC; API contract | B+C+E | same modules; LEDGER; pool metadata |
| `K09C-INDEX-DEFI` | Kalxas / DeFi | adapter-needed / DeFi projection | LP-DEC; API contract | B+C+E | same modules; LEDGER; invariant and malformed pools |
| `K09D-INDEX-UTXORPC` | Kalxas / UTxO RPC | adapter-needed / UTxO projection | LP-DEC; RPC contract | B+C+E | same modules; LEDGER; stream/resume vectors |
| `K10-INDEX-LEDGER-INGEST` | Kalxas / ingest/validation/node adapter | adapter-needed / ingest validation projection | LP-DEC; child order only from DAG | B+C+D | `:consensus:check :ledger-conway:check :bean-index:check`; LEDGER; ingest validation |
| `K11-SENTRY-LEDGER-VALIDATOR` | Kalxas / `sentry-validator` | adapter-needed / validation projection | LP-DEC; after K10 defines shared validation projection | B+D | `:ledger-conway:check :sentry-validator:check`; LEDGER |
| `K12-SENTRY-LEDGER-PIPE` | Kalxas / `sentry-enricher`, `sentry-ingest` | adapter-needed / event enrichment projection | LP-DEC and PKG-15; exact child prerequisite K10 | B+C+D | `:ledger-conway:check :sentry-enricher:check :sentry-ingest:check`; LEDGER; event enrichment |
| `K13-INDEX-CONSENSUS-OBS` | Kalxas / scan + ingest | adapter-needed / immutable consensus observation | accepted observation DTO; before K06/K10 | B+C | `:consensus:check :bean-index:check`; OBS |
| `K14-SENTRY-PROTOCOL-SIGNATURE` | Kalxas / `sentry-protocol` | adapter-needed + prohibited / narrow protocol DTO signatures | PKG-04 wire contract; no protocol server/internal signature | B+D | `:network-protocols:check :sentry-protocol:check`; OBS+INTERNAL |
| `K15-ROLLBACK-SIGNATURE` | Kalxas / index rollback | adapter-needed / rollback-follow signature | accepted follow SPI; before K19 | B+C | `:network-protocols:check :bean-index:check`; OBS |
| `K16-LEIOS-OBS-INTERNAL` | Kalxas / Leios index | adapter-needed + prohibited / observation seam and demo retirement | Leios quiet window; demo bridge/follower retire; before K17 | B+C | `:network-protocols:check :bean-index:check`; OBS+INTERNAL |
| `K17-LEIOS-WIRE` | Kalxas / `LeiosWireAdapter` | adapter-needed / non-demo wire projection | PKG-14 neutral reference + K16; golden bytes unchanged | B+C+H | `:ledger-conway:check :network-protocols:check :bean-index:check`; LEDGER |
| `K18-INDEX-STORAGE-CORE` | Kalxas / core index | adapter-needed / settled-block and UTxO read seam | accepted storage read SPI; before K08/K19 | B+C | `:storage:check :bean-index:check`; STORAGE |
| `K19-INDEX-STORAGE-PIPE` | Kalxas / ingest/rollback/backfill/DEX | adapter-needed / immutable DB read seam | K15+K18; rollback/corruption vectors | B+C+D | `:storage:check :bean-index:check`; STORAGE |
| `K20-SENTRY-STORAGE` | Kalxas / `sentry-validator` | adapter-needed / validator UTxO read seam | accepted storage read SPI; after K18 shape decision | B+D | `:storage:check :sentry-validator:check`; STORAGE |
| `K21-FROM-GENESIS-D04B` | Kalxas / `from-genesis-indexer` | adapter-needed + prohibited / unresolved sync-or-retire seam | **BLOCKED on D-04B**; then PKG-10B; no node-app artifact | B+C | `:storage:check :from-genesis-indexer:check`; STORAGE+INTERNAL |
| `K22-VALIDATION-INTERNAL` | Kalxas / index validation | prohibited / node validation internals | K10/K11 projection first; remove internal import | B+C | `:bean-index:check :node-app:check`; INTERNAL |

## Closure, build, native, and distribution child cards

These 79 rows are deliberately separate from code remediation. Their common META acceptance requires
machine-resolved evidence, not a source scan or declared graph.

| Child | Owners / cells | Classification / family | Prerequisites and order | Proposed lanes | Concrete gate / acceptance / stop |
|---|---|---|---|---|---|
| `M01-NODE-APP-ARTIFACT` | both / `node-app` artifact | prohibited / application artifact | exact children in DAG | A+B | dependency graph proves zero downstream artifact edge; never publish node-app |
| `M02-CORE-ARTIFACT-D06` | both / core artifacts | proposed-supported but `BLOCKED-D06` | zero code rows, D-02B, D-06, D-08 | A+B | artifact, ABI, SBOM, checksum, three-platform retrieval; META |
| `M03-NETWORK-ARTIFACT-D06` | both / network-protocols | proposed-supported but `BLOCKED-D06` | D-02B/D-06; child order only from DAG | A+B | API-only `jdeps`, no demo/server leaks; META |
| `M04-ADAPTER-ARTIFACT-D06` | both / consensus, ledgers, storage | adapter-needed + `BLOCKED-D06` | D-02B/D-06; child order only from DAG | A+B | accepted projections and resolved native closure; META |
| `M05-BITGONG-CONFIG` | Bitgongjakso / production configs | overapproximation / compile/runtime/AP | PKG-16D; exact seven-child set in DAG | A+B+F | resolve configurations without zw3rk source checkout; META |
| `M06-BITGONG-MIXED-CONFIG` | Bitgongjakso / mixed configs | overapproximation / mixed path closure | LEAN-01/05; child order only from DAG | A+B+F | path-selected builds, zero node-app artifact; META |
| `M07-TXFUZZER-INTEGRATION` | Bitgongjakso / fuzzer test family | overapproximation / used `integrationTest -> node-app` | PKG-07C2; child order only from DAG | A+B+F+H | supported harness with no coverage loss; META |
| `M08A-KALXAS-INDEX-CONFIG` | Kalxas / bean-index configs | overapproximation / compile/runtime/AP/test | exact 47-card bean-index subset in DAG; PKG-16C | A+C | resolved reports, no retained fixture edge; META |
| `M08B-KALXAS-SENTRY-CONFIG` | Kalxas / sentry configs | overapproximation / compile/runtime/AP/test | PKG-15/PKG-16C; exact four-child set in DAG | A+C+D | per-project resolved reports; META |
| `M10-FROMGEN-CONFIG-D04B` | Kalxas / from-genesis configs | overapproximation + `BLOCKED-D04B` | D-04B/PKG-16C; child order only from DAG | A+B+C+D | selected disposition, no node-app/testkit edge; META |
| `M11-RESOLVED-CLOSURE` | both / current configurations | overapproximation / declared-only closure | PKG-16C/D; child order only from DAG | A+B+C+D+F+H | resolve every configuration twice byte-identically; META |
| `M12-BITGONG-DIST` | Bitgongjakso / distributions | overapproximation / unsliced distribution | LEAN-05/PKG-16D; child order only from DAG | A+B+F | exact runtime/native closure; META |
| `M13-KALXAS-DIST` | Kalxas / distributions | overapproximation / unmeasured distribution | PKG-16C; child order only from DAG | A+C+D | exact runtime/native closure; META |
| `M14-CRYPTO-NATIVE-D06` | both / crypto native | required + `BLOCKED-D06` / native runtime | D-06/D-08; child order only from DAG | A+B | three-platform load, conformance, SBOM; META |
| `M15-STORAGE-NATIVE-D06` | both / storage FFM | required + `BLOCKED-D06` / native access | D-06/D-08; child order only from DAG | A+B | three-platform startup and packaged flags; META |

## Required aggregate reconciliation

| Dimension | Value | Rows |
|---|---|---:|
| owner | `bitgongjakso` | 233 |
| owner | `kalxas` | 944 |
| owner | `bitgongjakso+kalxas` | 9 |
| owner | `kalxas+bitgongjakso` | 2 |
| owner | `-` | 1 |
| classification | `adapter-needed` | 980 |
| classification | `prohibited` | 135 |
| classification | `overapproximation` | 67 |
| classification | `proposed-supported` | 5 |
| classification | `required` | 2 |
| kind | `type` | 1,110 |
| kind | `artifact` | 10 |
| kind | `configuration` | 64 |
| kind | `closure` | 1 |
| kind | `distribution` | 2 |
| kind | `native` | 2 |

The remediation-column totals are:

| Remediation cell | Rows |
|---|---:|
| `LEAN-01` | 119 |
| `LEAN-01,LEAN-05,PKG-16D` | 9 |
| `PKG-07B` | 67 |
| `PKG-07B,PKG-16B` | 3 |
| `PKG-07C2,PKG-16C,PKG-16D` | 1 |
| `PKG-07C2,PKG-16D` | 1 |
| `PKG-10B` | 66 |
| `PKG-10B,LEAN-01` | 1 |
| `PKG-10B,PKG-16C` | 5 |
| `PKG-13A` | 10 |
| `PKG-14` | 848 |
| `PKG-14,PKG-16B` | 2 |
| `PKG-16` | 1 |
| `PKG-16,PKG-16B` | 1 |
| `PKG-16B` | 4 |
| `PKG-16C` | 40 |
| `PKG-16D` | 11 |

The aggregate count files have SHA-256 values:

- kind: `0d1fc99214cca24b9a3dba04ec6503ef391fee82e77922d4374d9e2924b479a2`;
- owner: `2f5d5f8caeab83b63e96cc802eacb5e5d367eac8cd8f4cb5fe5295c45ea057f8`;
- classification: `bcb73ba5f0374b45ed5bd3515c85f310a7c6b064be63c36984d509cd8894a954`;
  and
- remediation: `8f3a54bc244039f5090a98a0b1afcce943c0c6a98c1c26c93b963aaa7a1cba13`.

The 848 `PKG-14` rows remain intentionally fanned out: 838 ledger-signature rows go to the bounded
LEDGER cards, while ten non-demo Leios wire rows go to `K17`.

## Appendix A — exact row-to-child map

The block is tab-separated with `child_id`, declared expanded count, and an exact comma-separated ID
specification. `API-nnnn..API-mmmm` is an inclusive range; every other token is one literal row ID.

PKG07B_ROW_MAP_BEGIN
B02-FUZZER-N2C	10	API-0498..API-0501,API-0503..API-0508
B03-WALLET-LEDGER	14	API-0029,API-0041..API-0047,API-0050..API-0055
B04-NODE-LEDGER-CORE	13	API-0133..API-0145
B05-NODE-LEDGER-REPLAY	30	API-0388..API-0389,API-0410,API-0435,API-0444..API-0469
B06-NODE-LEDGER-RELAY	8	API-0276..API-0277,API-0299..API-0300,API-0304..API-0305,API-0326,API-0475
B07-FUZZER-LEDGER	2	API-0494..API-0495
B08-NODE-CONSENSUS-OBS	6	API-0407..API-0409,API-0434,API-0441..API-0442
B09-RELAY-SIGNATURE	15	API-0200,API-0208..API-0211,API-0220,API-0253..API-0254,API-0272,API-0294,API-0313,API-0330,API-0350,API-0359..API-0360
B10-NODE-STORAGE	7	API-0167..API-0168,API-0173..API-0174,API-0193,API-0432..API-0433
B11A-RELAY-RESPONDER-INTERNAL	12	API-0194,API-0202..API-0203,API-0212..API-0218,API-0221,API-0260
B11B-RELAY-BLOCK-PUSH-INTERNAL	9	API-0242,API-0246..API-0247,API-0257..API-0259,API-0385..API-0387
B11C-RELAY-FOLLOW-SWARM-INTERNAL	17	API-0284..API-0288,API-0311,API-0316..API-0317,API-0321..API-0324,API-0331,API-0342..API-0344,API-0363
B11D-RELAY-OPS-INTERNAL	11	API-0273..API-0275,API-0279..API-0280,API-0295,API-0297,API-0302..API-0303,API-0307..API-0308
B12-NODE-ROOT-INTERNAL	28	API-0129..API-0132,API-0146..API-0166,API-0169..API-0170,API-0172
B13-NODE-REPLAY-INTERNAL	10	API-0406,API-0429..API-0431,API-0436..API-0438,API-0471..API-0473
B14-NODE-AUX-INTERNAL	11	API-0175,API-0185..API-0188,API-0190..API-0192,API-0488..API-0490
B15-BENCHMARK-INTERNAL	8	API-0111..API-0118
K02A-INDEX-ACCOUNTING-BOOTSTRAP-CHECKPOINT	14	API-0511..API-0512,API-0628..API-0637,API-0668..API-0669
K02B-INDEX-ACCOUNTING-CORE	17	API-0683..API-0686,API-0698..API-0703,API-0708..API-0714
K02C-INDEX-ACCOUNTING-GOV-RATIFY	17	API-0687..API-0697,API-0704..API-0707,API-0715..API-0716
K02D-INDEX-ACCOUNTING-SEED	11	API-0717..API-0727
K02E-INDEX-LEDGER-PROJECTION-CERTS	14	API-0728..API-0741
K02F-INDEX-LEDGER-PROJECTION-CORE	4	API-0742..API-0744,API-0765
K02G-INDEX-LEDGER-PROJECTION-GOV	20	API-0745..API-0764
K03A-INDEX-GOV-RATIFY-INPUTS	25	API-0540..API-0564
K03B-INDEX-GOV-COMMITTEE	17	API-0607..API-0623
K03C-INDEX-GOV-EPOCH-SCHEDULE	3	API-0624..API-0626
K03D-INDEX-GOV-TRACKER	15	API-0638..API-0652
K03E-INDEX-GOV-PRECONWAY-UPDATES	12	API-0797..API-0808
K03F-INDEX-GOV-RATIFY-ENACTMENT	9	API-0811..API-0819
K03G-INDEX-GOV-WITHDRAWALS	5	API-0858..API-0862
K04A-INDEX-LEDGER-PROJECTION	74	API-0520..API-0538,API-0566..API-0593,API-0604,API-0786,API-0788..API-0789,API-0832..API-0854
K04B-INDEX-LEDGER-ASSET	24	API-0513..API-0519,API-0595..API-0598,API-0653..API-0661,API-0782,API-0855..API-0857
K04C1-INDEX-LEDGER-DOMAIN-CORE	24	API-0664..API-0667,API-0670..API-0675,API-0678..API-0680,API-0766,API-0769..API-0770,API-0790..API-0795,API-0809..API-0810
K04C2-INDEX-LEDGER-DOMAIN-STORAGE	13	API-0681..API-0682,API-0771..API-0774,API-0820..API-0824,API-0827..API-0828
K05A-INDEX-HTTP-CARDANOSCAN	13	API-1059..API-1071
K05B-INDEX-HTTP-ENTITY-KUPO	7	API-1075..API-1081
K05C-INDEX-HTTP-DEX-RICH	4	API-1074,API-1103,API-1188..API-1189
K05D-INDEX-HTTP-LEDGER-ENTITY	21	API-1082..API-1102
K05E-INDEX-HTTP-OGMIOS-CODEC	78	API-1107..API-1184
K05F-INDEX-HTTP-OGMIOS-VALUE-TX	4	API-1106,API-1185..API-1187
K06A-INDEX-SCAN-FOUNDATION	8	API-1190..API-1197
K06B-INDEX-SCAN-BLOCK-NETWORK	10	API-1202..API-1207,API-1209,API-1237..API-1239
K06C-INDEX-SCAN-GOV	25	API-1210..API-1234
K06D-INDEX-SCAN-JSON	2	API-1235..API-1236
K06E-INDEX-SCAN-POOL	7	API-1240..API-1246
K06F-INDEX-SCAN-TX	17	API-1247..API-1263
K07A1-INDEX-DEX-CORE-TRADE	15	API-0948..API-0962
K07A2-INDEX-DEX-PENDING-POOL	17	API-1000..API-1009,API-1011..API-1017
K07B-INDEX-LEDGER-DEX-MIN-MUESLI	33	API-0963..API-0967,API-0969..API-0980,API-0982..API-0985,API-0987..API-0992,API-0994..API-0999
K07C-INDEX-LEDGER-DEX-SPLASH-SUNDAE	35	API-1018..API-1022,API-1024..API-1033,API-1035..API-1036,API-1038..API-1046,API-1048..API-1056
K08-INDEX-LEDGER-BACKEND	49	API-0863..API-0879,API-0883..API-0890,API-0893..API-0916
K09A-INDEX-CNT	12	API-0919,API-0921,API-0923,API-0928..API-0935,API-0940
K09B-INDEX-POOL	6	API-0937..API-0939,API-1379..API-1381
K09C-INDEX-DEFI	7	API-0941..API-0947
K09D-INDEX-UTXORPC	5	API-1422..API-1426
K10-INDEX-LEDGER-INGEST	27	API-1269..API-1270,API-1279..API-1290,API-1358,API-1427..API-1428,API-1431..API-1440
K11-SENTRY-LEDGER-VALIDATOR	37	API-1573..API-1588,API-1590..API-1592,API-1594..API-1603,API-1611..API-1617,API-1621
K12-SENTRY-LEDGER-PIPE	14	API-1457..API-1459,API-1462..API-1466,API-1469,API-1478..API-1482
K13-INDEX-CONSENSUS-OBS	5	API-1198..API-1201,API-1277
K14-SENTRY-PROTOCOL-SIGNATURE	15	API-1497,API-1521..API-1522,API-1525..API-1526,API-1530,API-1542..API-1543,API-1552..API-1553,API-1560,API-1563,API-1565,API-1567..API-1568
K15-ROLLBACK-SIGNATURE	3	API-1398,API-1412,API-1416
K16-LEIOS-OBS-INTERNAL	27	API-1314..API-1328,API-1335..API-1346
K17-LEIOS-WIRE	10	API-1347..API-1356
K18-INDEX-STORAGE-CORE	27	API-0510,API-0539,API-0594,API-0599..API-0603,API-0605..API-0606,API-0662..API-0663,API-0775..API-0781,API-0783..API-0785,API-0787,API-0825..API-0826,API-0829..API-0830
K19-INDEX-STORAGE-PIPE	15	API-0917..API-0918,API-1057..API-1058,API-1267..API-1268,API-1273..API-1274,API-1294..API-1295,API-1383..API-1384,API-1389..API-1390,API-1421
K20-SENTRY-STORAGE	9	API-1606..API-1610,API-1622..API-1625
K21-FROM-GENESIS-D04B	15	API-1441..API-1455
K22-VALIDATION-INTERNAL	2	API-1429..API-1430
M01-NODE-APP-ARTIFACT	1	ARTIFACT-NODE.APP
M02-CORE-ARTIFACT-D06	4	ARTIFACT-CBOR,ARTIFACT-CRYPTO,ARTIFACT-CRYPTO.FFI.SODIUM,ARTIFACT-NETWORK.MUX
M03-NETWORK-ARTIFACT-D06	1	ARTIFACT-NETWORK.PROTOCOLS
M04-ADAPTER-ARTIFACT-D06	4	ARTIFACT-CONSENSUS,ARTIFACT-LEDGER.BYRON,ARTIFACT-LEDGER.CONWAY,ARTIFACT-STORAGE
M05-BITGONG-CONFIG	11	CONFIG-BEAN.COMMONS-ANNOTATIONPROCESSOR,CONFIG-BEAN.COMMONS-COMPILECLASSPATH,CONFIG-BEAN.COMMONS-RUNTIMECLASSPATH,CONFIG-BEAN.COMMONS-TEST.FAMILY,CONFIG-BEAN.WALLET-ANNOTATIONPROCESSOR,CONFIG-BEAN.WALLET-COMPILECLASSPATH,CONFIG-BEAN.WALLET-RUNTIMECLASSPATH,CONFIG-BEAN.WALLET-TEST.FAMILY,CONFIG-TX.FUZZER-ANNOTATIONPROCESSOR,CONFIG-TX.FUZZER-COMPILECLASSPATH,CONFIG-TX.FUZZER-RUNTIMECLASSPATH
M06-BITGONG-MIXED-CONFIG	8	CONFIG-BENCHMARK-ANNOTATIONPROCESSOR,CONFIG-BENCHMARK-COMPILECLASSPATH,CONFIG-BENCHMARK-RUNTIMECLASSPATH,CONFIG-BENCHMARK-TEST.FAMILY,CONFIG-NODE.APP-ANNOTATIONPROCESSOR,CONFIG-NODE.APP-COMPILECLASSPATH,CONFIG-NODE.APP-RUNTIMECLASSPATH,CONFIG-NODE.APP-TEST.FAMILY
M07-TXFUZZER-INTEGRATION	1	CONFIG-TX.FUZZER-TEST.FAMILY
M08A-KALXAS-INDEX-CONFIG	4	CONFIG-BEAN.INDEX-ANNOTATIONPROCESSOR,CONFIG-BEAN.INDEX-COMPILECLASSPATH,CONFIG-BEAN.INDEX-RUNTIMECLASSPATH,CONFIG-BEAN.INDEX-TEST.FAMILY
M08B-KALXAS-SENTRY-CONFIG	36	CONFIG-SENTRY.AGENT-ANNOTATIONPROCESSOR,CONFIG-SENTRY.AGENT-COMPILECLASSPATH,CONFIG-SENTRY.AGENT-RUNTIMECLASSPATH,CONFIG-SENTRY.AGENT-TEST.FAMILY,CONFIG-SENTRY.COORDINATOR-ANNOTATIONPROCESSOR,CONFIG-SENTRY.COORDINATOR-COMPILECLASSPATH,CONFIG-SENTRY.COORDINATOR-RUNTIMECLASSPATH,CONFIG-SENTRY.COORDINATOR-TEST.FAMILY,CONFIG-SENTRY.ENRICHER-ANNOTATIONPROCESSOR,CONFIG-SENTRY.ENRICHER-COMPILECLASSPATH,CONFIG-SENTRY.ENRICHER-RUNTIMECLASSPATH,CONFIG-SENTRY.ENRICHER-TEST.FAMILY,CONFIG-SENTRY.EVENT-ANNOTATIONPROCESSOR,CONFIG-SENTRY.EVENT-COMPILECLASSPATH,CONFIG-SENTRY.EVENT-RUNTIMECLASSPATH,CONFIG-SENTRY.EVENT-TEST.FAMILY,CONFIG-SENTRY.FORKTRACKER-ANNOTATIONPROCESSOR,CONFIG-SENTRY.FORKTRACKER-COMPILECLASSPATH,CONFIG-SENTRY.FORKTRACKER-RUNTIMECLASSPATH,CONFIG-SENTRY.FORKTRACKER-TEST.FAMILY,CONFIG-SENTRY.INGEST-ANNOTATIONPROCESSOR,CONFIG-SENTRY.INGEST-COMPILECLASSPATH,CONFIG-SENTRY.INGEST-RUNTIMECLASSPATH,CONFIG-SENTRY.INGEST-TEST.FAMILY,CONFIG-SENTRY.PROTOCOL-ANNOTATIONPROCESSOR,CONFIG-SENTRY.PROTOCOL-COMPILECLASSPATH,CONFIG-SENTRY.PROTOCOL-RUNTIMECLASSPATH,CONFIG-SENTRY.PROTOCOL-TEST.FAMILY,CONFIG-SENTRY.SPOOL-ANNOTATIONPROCESSOR,CONFIG-SENTRY.SPOOL-COMPILECLASSPATH,CONFIG-SENTRY.SPOOL-RUNTIMECLASSPATH,CONFIG-SENTRY.SPOOL-TEST.FAMILY,CONFIG-SENTRY.VALIDATOR-ANNOTATIONPROCESSOR,CONFIG-SENTRY.VALIDATOR-COMPILECLASSPATH,CONFIG-SENTRY.VALIDATOR-RUNTIMECLASSPATH,CONFIG-SENTRY.VALIDATOR-TEST.FAMILY
M10-FROMGEN-CONFIG-D04B	4	CONFIG-FROM.GENESIS.INDEXER-ANNOTATIONPROCESSOR,CONFIG-FROM.GENESIS.INDEXER-COMPILECLASSPATH,CONFIG-FROM.GENESIS.INDEXER-RUNTIMECLASSPATH,CONFIG-FROM.GENESIS.INDEXER-TEST.FAMILY
M11-RESOLVED-CLOSURE	1	CLOSURE-CURRENT
M12-BITGONG-DIST	1	DIST-BITGONG
M13-KALXAS-DIST	1	DIST-KALXAS
M14-CRYPTO-NATIVE-D06	1	NATIVE-CRYPTO
M15-STORAGE-NATIVE-D06	1	NATIVE-STORAGE
PKG07B_ROW_MAP_END

## Appendix B — exact set hashes

Each machine row has ten tab-separated fields: child ID, row count, row-ID SHA-256, unique consumer
path count, consumer-path SHA-256, unique provider-source-path count, provider-path SHA-256,
canonical-full-row SHA-256, prerequisite-set SHA-256, and lane-set SHA-256. Row IDs, paths,
prerequisites, and lanes are each sorted uniquely in `LC_ALL=C` byte order and joined with exactly
one trailing LF per value. The canonical-full-row input is the card's complete raw 18-field TSV rows,
including `base_sha`, sorted in `LC_ALL=C` byte order with exactly one trailing LF per row. The empty
set is SHA-256 of zero bytes. The audit command below independently recomputes every field.

```text
PKG07B_SET_HASHES_BEGIN
B02-FUZZER-N2C	10	87a82a73e80f177d0d751617a9658be369e10ba617acae546106271739252632	1	f84743be8b98c2a1398e4895868140febf4c970261deceb0128cb58d11f033ce	7	8dcc1256b2b25b13b4fa4bf0a94a55ca16815c6a130d780f43384aa5a594c736	f9761d910998733e1d29fc3fe88067e6f56c26457dccbaa86ec6d49af8332606	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	62d7d2ff06cc502110aa64a09a7d4011ab70496f221a58f99e255734bea47f29
B03-WALLET-LEDGER	14	f22ae8145bf48760bbb9b29d8c8b427639ce5b8f863c1777d2b8db1e2b193605	3	3187eb427a74d608078fb785e877669b13f497b1bfb2cccbb1515c87223ec08c	3	11e4052410082a036b06a89cd2114a7df60e07b670e4dea1e1d3e9352ff75016	c37f95d0bd57f0cf7d4aa50c38e9cb9f7dec58212c96e2bda57f779e7d88e723	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	62d7d2ff06cc502110aa64a09a7d4011ab70496f221a58f99e255734bea47f29
B04-NODE-LEDGER-CORE	13	779f53d37c5ff879d25127e352ffb039561b300d6b9598aa793918338bc6f31d	1	a56a39d0aa0140b81f53f9ee4fbe637559319810838c0bf6c5336a092626b25a	10	d4083e183aa3a96f10b24bc3a281d14b85c33367820f2575ed64a38a6dfec9da	51384a52e4be73ee641b48ed97e1f839b82eb87810699b603cdb60c3c5ace0fd	001e877890806b5bfe79ada7faa2b623be2001403cd83538dfcfc5b42eb7814e	62d7d2ff06cc502110aa64a09a7d4011ab70496f221a58f99e255734bea47f29
B05-NODE-LEDGER-REPLAY	30	21be290e91311489ab09ae56435573479a6f519a2a1d9bf885c24d7907e07cc7	4	c7f71aa45b3874be9ec18833580d27de52ea4bc28559f1abb36c774a214e3f9a	18	da5658f84c3b8d663310f77158f6698d6703b18408aa6960f2e080d501325153	9acee61451a0ecc68b475e091df55df0fb22118f159ecdf61f3f8e3ad75ceba1	b1286dddbb9b703abb543ee7659985d307fc3d547a725dcb546043c62568d7d6	62d7d2ff06cc502110aa64a09a7d4011ab70496f221a58f99e255734bea47f29
B06-NODE-LEDGER-RELAY	8	465c25d26dd6ed26e60d645bcd6f52bfdd0c59dd373764b54bd7b7ad41f4308d	5	d4eec7afc66976f29a779db6cf032da8a95e7d173a098bf92302c85f0fd9cfda	3	c15e2bbb614e2f2fea9cc77fe90acc07f787ad8217327a9defb2a5811894a05f	0092dc8651f0e5dc634d95f090323337cdc480390947d299693c465fb19ca061	e25302b806981f48534f09972d914d1dd4514c9d5e22810c16355365a054a7a5	62d7d2ff06cc502110aa64a09a7d4011ab70496f221a58f99e255734bea47f29
B07-FUZZER-LEDGER	2	df9186ff5ff52216b894f3a8effacb1eb30c7e880ba3629b9cfa39523f829e24	1	8bebb4066fc6ca8579564119dd23ca1cca5bbdb7a59748bc5a65a2cafb26cb2d	1	01c0e4c4eb08ff6f1e3bdf33522a3914e0f8057fb3698ced24d081a9579471b9	33ecf8d718f5d133009e79b3e2fcc20f8987ac18446b498a07e3cf9d65201691	ebbc4c3dde386661b5605da822edc007a3bfd1367641cce856969cdceb1bda79	62d7d2ff06cc502110aa64a09a7d4011ab70496f221a58f99e255734bea47f29
B08-NODE-CONSENSUS-OBS	6	fa7e917e4637cdfa7170d092095459d792fd150c96cd992366b91facb6d692b9	3	d4d74058f296e84fe52e83d98b9107b13815e738ac50686e2d3ebc0ca49edf65	6	8546a5f74931a566bd63a093c4cd9ef0938ac3c2e61392705822da48428e6ce5	4a23a269fe47430802b2fc5f579f210a93b8730f1d4f3f48ec7581b0cabfd681	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	62d7d2ff06cc502110aa64a09a7d4011ab70496f221a58f99e255734bea47f29
B09-RELAY-SIGNATURE	15	8c8ee922c402e457f27c3d9443266af1c43e19b680a25655f183029ab2b72b7a	8	eab62cbd35d83b36f2f6902b867a0d282ed0e36214f688c20de555eee4b26630	9	2f67d03818b4e556dd8f2e3bfa4cc7901bb7165f63bf93c3093ecdeb915e0b07	b252ed7a5c4a6ca5075ac67467f4ecbcfbb0d128dc562956a4e96c219869666e	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	62d7d2ff06cc502110aa64a09a7d4011ab70496f221a58f99e255734bea47f29
B10-NODE-STORAGE	7	31ad539d97e3a87a1ab2d83834666e272c080df82a5b904deccd463a0e959369	4	7c731dc2bfb5f831bfdbb5105980ebd7652e4b50679ebbcf84ed445bc18f7bb3	2	bb134e3f1cddca5c0d82bdb1ef93e5eb3fd48ac7c1b52e0fce3a108e5fc44e87	58d748dfab9a62e4affa175b1e82ffec5013a3ba6311d26653baad091cef2609	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	62d7d2ff06cc502110aa64a09a7d4011ab70496f221a58f99e255734bea47f29
B11A-RELAY-RESPONDER-INTERNAL	12	d2d997fb697c1cd7ef50db306a2715dd43bd7efbcd0bf144848c4aaf27f3d889	3	501f2ba31f6d0faeaebca8f2f4b425fd0dfad77b3ac3c737ea972d0177e26909	8	7640500003f07e7ec2920b0796ec77aa8d7501d800dce9bda219aafa268362c6	af44895bb678848a391aa723f3d8a29dabddebee123bec03523c5f0a41ff7ac1	e25302b806981f48534f09972d914d1dd4514c9d5e22810c16355365a054a7a5	62d7d2ff06cc502110aa64a09a7d4011ab70496f221a58f99e255734bea47f29
B11B-RELAY-BLOCK-PUSH-INTERNAL	9	fdd41844b64bb71fc321baf54b90ce57cc486d7ecbdc60470c44df02339b6cb2	4	adfc133fffd8e36f9fbc89c806e8c3adf504cb8b59d2071dfd2f84d5d12c7bdc	3	7259df93aaee9da03a5fe52e0e09d439f529742e7716ccbd665c4ccb8d8fcde2	d67f57a7beab6ac568d3320bb991341d392c3271bda07ae50eb947e6e6e3f1d9	90a0fc0521403da79167ad4b8d03a7da0bc05ddce633e54b7bcb4d0ae098ffc8	62d7d2ff06cc502110aa64a09a7d4011ab70496f221a58f99e255734bea47f29
B11C-RELAY-FOLLOW-SWARM-INTERNAL	17	633ce2c823d4022a8cca91d354c26855f9b614a0ae65dc55c7e90a07ddaf73f4	5	3d529b9d8a80d5b7d369f06d4c775b57ae78d3566cf7035ee618ccc5b05983fb	10	611cb7857b281fd39f503691b966892938fa19d54b60ab651279e7249fcef301	7b9684b8c4cf9ac4ceec10d762dd01cd9f1ced3e4fde84ef796283208d422f30	333e9316e386fdceebaa1dd9d7f88438545f9759db7d82dd92b2ac5674066b6a	62d7d2ff06cc502110aa64a09a7d4011ab70496f221a58f99e255734bea47f29
B11D-RELAY-OPS-INTERNAL	11	43fe30d8cedeacbc83d20d90425cfabca5fd5b61580039d2409d55b4fb964981	6	72eaa4c4bd0d6a1af37773927245020fab4147377110e3fee9f058e4856fd757	6	8356da90b9dbdbbb9cb3693cd5467c1fc1bd46718301f271c1b05ffca9629fce	cd68a6029b9b4e4308ab7a3a8bd08dcc3b4558803e715fab739d05c0bcf39d6d	93ca86a5f530b63a818010ddb4f0e497bdab9ff6b49cd824664f16a9f87ee899	62d7d2ff06cc502110aa64a09a7d4011ab70496f221a58f99e255734bea47f29
B12-NODE-ROOT-INTERNAL	28	97af577176ab3e513f0a07d10b39358f253a14227bf4360a106cf9044539bf33	4	8a7cb39f2b83e9243ec6063dba450ceac03e6dac1160f1f44df386158b5e0d90	19	71238c429d65f300f85241017ca5589b7227c5bca075b5cc2697d9384f465e20	f8ee005e55dcc1379bae9f9e4e8bf60bf2ffab0a2f6912d2b5051811127115b3	7ad7c08f7b33a768353e4f2efe30eac8360a58fe115130e39d8a83efabb1b162	62d7d2ff06cc502110aa64a09a7d4011ab70496f221a58f99e255734bea47f29
B13-NODE-REPLAY-INTERNAL	10	9dcbc1fbdbac88919a51f274eebad93f5a6a9aac637be37933ae919b697553c2	4	9ff1c03b010d064be29a93695339ad02fc1716b7724c96cf6672c1a609356404	8	42d310452383aaf35c9dd2a495c1e11a602e4523f1901a8a65101544a6ef0500	d06f87368343c1e76377b68a24f0ea6e752771f90d5caa2cf0e6f7a275d22af7	36d78b12a56d863cd87780be5ff74d10569a5ad2ebfc7be5a208573f4ace5392	62d7d2ff06cc502110aa64a09a7d4011ab70496f221a58f99e255734bea47f29
B14-NODE-AUX-INTERNAL	11	752719632eb4650cb384fbdd60fcb2c498ccb8896f9ecb1bb1a307a2a8b29152	5	5c9574f7f30a9704bcc1daf252194301b415b68dcecfdad7d4cd1bd705ddb585	7	c7b5d2aa3376d943c05ba981320690944a0caa95df20387fe8480da8cad4d8f5	e771123ba713e205980bc97894d7efc7447701b192365d07933de1d26c1aa888	e25302b806981f48534f09972d914d1dd4514c9d5e22810c16355365a054a7a5	62d7d2ff06cc502110aa64a09a7d4011ab70496f221a58f99e255734bea47f29
B15-BENCHMARK-INTERNAL	8	95453e36cb8ae5e205df3c6035215bc9b8529f651ff0a83393059995b86e88b4	4	fd5f584101792b170940226c24af698a5c7a6ae3ad19c04aa5fe5f8d305bd2b8	2	6f54e430c9baa2bd84c95a349150bf1f47bae3a5a892c61c4ebd374d3e5e0752	16dae5e75498e1552673edb34c7b3b333cf715e21894e814f46274bf940244df	c5b747158be9d066fe4adbd12478e15aa8fcc13fda4b13b9a56d2bb2c82e7001	62d7d2ff06cc502110aa64a09a7d4011ab70496f221a58f99e255734bea47f29
K02A-INDEX-ACCOUNTING-BOOTSTRAP-CHECKPOINT	14	673198f830a35787db900469a304f03ca63f6bceff52623406038c5bbdb669e5	3	94b76a24c201653c821e35e19b88d703b90182cdc2010171071728dd622aa3de	9	0703c62b32ddfd5165718da6a3deec86e1f96eb62c5c40fed7a68c4816b18fe6	af8053f5d2bb660e60b182698db16475f7d335342e7cc68eeb5e0b527811c6ac	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K02B-INDEX-ACCOUNTING-CORE	17	c2a83a7d600a7aaf4d81ba450cf6748f4746d0c81234160f2e5e105f07135446	2	d5454614cfdd2c505a09c2873f4196e77762d7665747d10be087b301b5c8185a	12	1418f62199c987cd3066bed0c1cbd8014aaa1f74eef21ed3780b59b3f7fb68e6	1cb00a20dc039f9f228d034b66717e8d52c7829b41916a73e19e13f5be6d4410	42722865519faf86eb6e23288cd833fb6ad20185eeff6cf86f33a8b3c549b88e	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K02C-INDEX-ACCOUNTING-GOV-RATIFY	17	017ed6eaf1ebb23f1139a3994f137fca8a696570ffc281ce720c289f2d047c58	1	3e1a072a5c56bfc7740739a9da6f390d412120d0a3fa50593e4cb482b3e31515	7	084d59a86a341411ce8861f9c4a07b77c6f848a763fdab16c00d5d7772dd0542	574ec2ce78af1b04888f93351f233fb8e701c93c70c33231c9c41f510a1b18eb	2caab8de6f098ac554f2d4a35c5abde80fe4aae9a2a90ffd508e8f0cb258872a	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K02D-INDEX-ACCOUNTING-SEED	11	c650693db5c713a16dfbc8efd325b0f1e643bd361ea8c40469c127b990966501	1	56b950b53f4c0709607ea1088239aa0b82fa85d53fdfa847b377c7a6110c8d3d	10	4cfbf9f2ac9f4c608e2cc7ec28fec1d14dd77d1669d48bc80f2a482eabf0f0d0	2124a3781244a51a1bd4a3a8766ae032972d21e5bbfd54700225e0f87b467c6c	0f152bd15ff3b388f7787aa9e6ba5d76c133fd5a79ff4aa7661fa8f9fd4ac260	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K02E-INDEX-LEDGER-PROJECTION-CERTS	14	e5829aa7aafa4e2b4ef5718d6d7648ea2fe915ba478b40d2d35028f5d5451b39	1	59c699f98149468c7baef4f7a3366e89b41b8d5da83908476c30cd5c33a4a57e	2	425759ea5578cf8b62e0b842f8ce0a89cdb0fdcc1ae7d91b611b145c9496d20e	686a93a186e3fb62fb8a1f6628fc1b6822b2de029c5b049485b8ab8e035c7910	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K02F-INDEX-LEDGER-PROJECTION-CORE	4	5ccf79f6d133e85d3a6acbe91ab1f404274204ae1a0720408eac55d26099b3e3	1	59c699f98149468c7baef4f7a3366e89b41b8d5da83908476c30cd5c33a4a57e	3	17168afc5ca9ce1e6a3e72fc02f4d6a33a20374ac8fd034274421ef1df2f42d2	3fddfe51bba13c25c60e389446fefffd015be5a7ed681b6240a1a82be78b4698	2a284eb1cc1e89925d4a32a9e1a2b9e2ffd9f045568e5df9b958aff46c4b9eaf	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K02G-INDEX-LEDGER-PROJECTION-GOV	20	4470563becf4b0ed3cf80be8cafa8d0b5c7792364d2df059c6e68cdb9d1f3c45	1	59c699f98149468c7baef4f7a3366e89b41b8d5da83908476c30cd5c33a4a57e	2	7b150fb4c388839a9ed403bbaf1dd13ffc25b40979b4250bc8617d4eda9409f7	9e53e40a39fbf8d02dabec4f9fe262b6653a6b4c8cfb1674a9509523c57785fa	1682fc6b5b7e0288c832976e332194755deec397dfa8a368be113fc88c5b7578	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K03A-INDEX-GOV-RATIFY-INPUTS	25	cb6d40c73a614226fbaa6c62d4514a2a9052ccfc88deb41c9d3ebb18aaf01d6f	1	a56a1e079e2ef47a44a60d6ff1b20e68300d4df8dc793e95af324222379e9005	10	e889f7fa50d4ee9b7d174baa329d4f1405010091b9156f63b1105c75d96dd97e	671a43c1227df68c0197e2850eaeeb665d959f1c0674666bc5ca4a174350bea5	ca6769347c6f9fc8fcaeaf18ea41fd21df7565fb31333d5811b14393f210cd8f	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K03B-INDEX-GOV-COMMITTEE	17	7347fa0265c2b89e4e106030ee3f12780854b85dc0f3997ea72d22144447c418	2	47e05546f4eb2bf68c769ec69eae22248b6e061ce71d2ad83405b27b79ad8f04	7	32cf0e20b6272025fd1c381a462398eba45fc605792508f7514b13bf129cf552	4bb4301ca85dfa966acf061080203c4d12f447cb378fef964d56753b631ba946	615c90702931847bccb85b44db2e40cdb55195ba7d65d44dcb7f9165184f345b	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K03C-INDEX-GOV-EPOCH-SCHEDULE	3	c1dd63165fd47985b05bac405870020e308496609f0deb073e477662067ed64e	3	69892741da5461af26efdecb97f4bf0d832222cb86f21c3d6ac8196c85703661	3	91b58de7f0c89ea62655b4cc1e8f108069b16c1c940a0669c3e8077da2a0ded7	26915bf42b204e1d0b74f6bfe4b7570ada7b3a28317ff614e148f83844c9e301	42722865519faf86eb6e23288cd833fb6ad20185eeff6cf86f33a8b3c549b88e	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K03D-INDEX-GOV-TRACKER	15	77d97f168770a1bd3abee3e6e62f239e64ed86dae1e09d21c6e57ed682cb1acc	1	98c561e5ffc4c9f3b52059238e51eb157106dd221652778fed83ca59236acc26	5	370119e6707146e58333c5668173453f7ec93320b1e236ea874717ad4f3500d3	9bb2cc52eea51ad71aca7b1e1ce427bb426afcd6c4054c0c494faf799195a80d	747d407ecdcb5b4afd2ee55e2de2d306367497e2e0b3e64f633c56c1a6ac70cc	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K03E-INDEX-GOV-PRECONWAY-UPDATES	12	b52e15a137b5554701b9c622c8c57b471bd9044a8814776e53608a33b17f9d5c	1	5c7d2191141bf9d18b0377b70e4e25bb106b0d2adcc7fc0f2bd7e635b7bbcf6d	5	cb1395364b077bc566ab198060b7158b37318b23918bedd613f506264f0cf458	ea53190f84d550a59069cfbea528aa535d0b34a4e3ecbfbcd058914b3a0be640	f1c8dcab914718730821e7129d98fc238962cd6eabd8f86c85ed0197e4cdeeaa	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K03F-INDEX-GOV-RATIFY-ENACTMENT	9	e2c74350085f356ed6755333b74e03ce69d3ddba7e73a494e94c71202cadd41d	1	b1a971dbb50309deb75a24c22825121af5835ca1d4a996a7429f63c66ee7a04f	5	c18f50b4e08c62814f24544aaa9e0943c4195d0eda3e4fb5b9bff0a481634cad	f21ad88445646cf27aec713d0f9ca2dfdb1f3060b961c07e4077a779c1aa1d2e	3c65c089549df4c7cd5a2f5a0588b5f0a5a2c5043c426b6c8c9221a2b3f96377	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K03G-INDEX-GOV-WITHDRAWALS	5	c3218b2a744dbfd268fce6beccaa94b9fe1820e308f39acac41c0f37d8e2ce1e	1	471d775ae2c20b0335b190deb8addb11660444009d5735f6931faf45a1fba1d8	3	17168afc5ca9ce1e6a3e72fc02f4d6a33a20374ac8fd034274421ef1df2f42d2	92de7e79a24864cf8afaedf24d016e912951d1dbcaa86e29a1050d47b1f9b13b	231131a4b498d0c36bfe36f56cce918297d557cefb35ec075b33921d86f74525	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K04A-INDEX-LEDGER-PROJECTION	74	f4ce86282eea4c74fff9f1916b9a4b1ad7f87032153bb4ddd3cb79ac3553ac5f	7	3a2e43dd4472a8d9533a642a4bb01ab5d9c15af31f5c1ee66f1ce5a7b9fc4455	22	d339325051e13bd2d772bd4ea52161b16ff7ee6485c2202f34ece22ae33f0628	056a2aac627ca4623b7018e64fdf680364068dcd0002a1fde7cbe649354bba3b	930c6c379175847e9c4076144cfb59bbb26f8c064246ca945e8f8b0c3c0518d9	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K04B-INDEX-LEDGER-ASSET	24	a38c9344ac8ca833c5eab2a140463b6ff24e58bc14038f5be06061e797fd59cc	9	1b91f43099ce03e45b584d4a0b8f678479b117066c7a0164d19f202d0a07d790	4	254c6390cae2e4ffda328285ef4039344033926b6e77641ab95c2b8e59fad1d5	3d442f713a0ee2f773630d3c96297d563b5b94663d86730b2c435c05959ab995	8847b67a82f83df18b559751b47569d2dd41dfcb3137118947d05251a357d22a	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K04C1-INDEX-LEDGER-DOMAIN-CORE	24	dfc84b79748b6de7b01f1c6d1fcf1efa32a575cf666bfcbae37b639b60ef901c	11	ef28a4daffe6cd46ccb30ef01ee46c6ea8c87e02230ca990a23d8345ee64a886	6	247a2a158bb1bd93658a0bcd5b5f09cc5eaf98b84c2b6114a4f4efa94d562e06	d8ad1b1db3b4727b4c95d3a9c5a28bbeaeb087d2418e662f7c074871d87bdf12	8847b67a82f83df18b559751b47569d2dd41dfcb3137118947d05251a357d22a	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K04C2-INDEX-LEDGER-DOMAIN-STORAGE	13	30df0c9d58fcc3c8f1f66fd6f0a5c1e79abb907b3b481baf717e321b008251a2	5	663b0fb13ed1763450c7623d7e952745a04ad24d5cb9b65041427f09bcf54e25	5	fa5190d6428e1e86b0186b4e228ceb33ca85334c664777b52c51cfba7dc7e7fe	0ca63b3962aa17d92f5ce6ed4eab1a2b6a95e4b2c24e80c80c60a57380137ff0	a4b7d1f1295955241be237e7b525605ead602d384b7b7b6d6b121000f3a097dd	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K05A-INDEX-HTTP-CARDANOSCAN	13	ed79b4828c0e8d996e30efc7ea9accbafc4788a10846d736cad020c94b806e3a	1	6ef085797024ee8cca94065c3d0627cfcffd6e5db03ed22aaaa4e5b35f50693f	10	db07ac45ee1b1707af12e6f3e97e43c363b7b3cd0cef95828f3d0f908a2f5e57	e77a39b1dc4620447049319e699230bf28720de0df34684399f0b02a0e77323b	f687aaaa6b293022b28c6ee9c14c2b11e9a88259cbb497a0be924f1bbdbc362b	23fee58de97ace7c2d22eb1544f07e9b05092c2f9ae5cb122a823be21c0380cd
K05B-INDEX-HTTP-ENTITY-KUPO	7	99a99150ad2edf5092e0014ee4efcf290ba8c6f49d309824b5a3767b355c59c8	3	b2afcebb9754d62e9b96e9b29c08b509797ed7a085fd352c02c00cbbee9fdb88	4	8f754c492e9dafec3358ae282a1a8712959d5e2cb6f891ef3b75ed7082c847d7	4aceadfe46564b9098a487a1acab6a58c6b23493f73c764cfdc3f4cdb62ebe04	f687aaaa6b293022b28c6ee9c14c2b11e9a88259cbb497a0be924f1bbdbc362b	23fee58de97ace7c2d22eb1544f07e9b05092c2f9ae5cb122a823be21c0380cd
K05C-INDEX-HTTP-DEX-RICH	4	54663b61123d4ce5d4be6cf1c82b72505a98fc07b737f77c392ae203b6f15f64	3	77e994782b1c316776e83849e1f98d680439ec823b39cdc549447672f53693a3	2	cb1d0f41a731294798644e299751db63345f7b62aaa1769773924e3f5a8048ff	7ccee6c6ae7b156ab80e30f2d1a679b111910a63769c501cd1de658a2ed318c5	f687aaaa6b293022b28c6ee9c14c2b11e9a88259cbb497a0be924f1bbdbc362b	23fee58de97ace7c2d22eb1544f07e9b05092c2f9ae5cb122a823be21c0380cd
K05D-INDEX-HTTP-LEDGER-ENTITY	21	e07b05662f30135eae90e03edb1d3009f4f5b41271c24562d3d8ce22eca58c42	1	8018bda074f616c48d273f8f8f7ca0758851c060df481c48e9eec8d00997cd2f	4	5bf722dadad3a2ffdd025633a1b53b8f1c764fadbc17a2b732ffcc83e783120c	bce3a052ebd79fe581761000cc8c839ef12e904b23984f39e3a49b4d956e2c49	f687aaaa6b293022b28c6ee9c14c2b11e9a88259cbb497a0be924f1bbdbc362b	23fee58de97ace7c2d22eb1544f07e9b05092c2f9ae5cb122a823be21c0380cd
K05E-INDEX-HTTP-OGMIOS-CODEC	78	12bfd602ef8dac27bc7825aec90b8a5c05091119155d75d22f7d7802a984c845	1	c46661ca70dd691915dc3002ba66525e2916310d9052ccc01df3a728058b414a	2	1c1e4600aeea189e10055f36767db5cb03090170d664237b6dfdf8f2bb8781a2	384bbbbf880e7cb930e950d8efac87f58175c7bd14f544da6885bc5604418433	f687aaaa6b293022b28c6ee9c14c2b11e9a88259cbb497a0be924f1bbdbc362b	23fee58de97ace7c2d22eb1544f07e9b05092c2f9ae5cb122a823be21c0380cd
K05F-INDEX-HTTP-OGMIOS-VALUE-TX	4	38bf9a459cb29b545de43cbb3c2f68da9ef802b54b004e31e49d60fc28443012	1	c46661ca70dd691915dc3002ba66525e2916310d9052ccc01df3a728058b414a	3	86cc9d2cc2ab4303b13717e32e3fb33ea99d79ac4f2952c26550705d8ada02b0	14114cad8560e9901e9a9d06a9e5c3f21deed177dcd70629d7d65078d12fc9d4	d13e4653bf9d24649506deac6652f0437b4422201e04575eb5e4dde78f278325	23fee58de97ace7c2d22eb1544f07e9b05092c2f9ae5cb122a823be21c0380cd
K06A-INDEX-SCAN-FOUNDATION	8	ae95258bdcb06a789e9cb7f5103892453cf0fb0c59d08c9c3f6b77686101c67e	3	5d22c4c755f5d4a6c228dd3337219566d34e1a85769269ffa58b044dfec6df78	5	5b6f013a3d0aea0721bf59100b11bda2c85e2e288821101d253809b6124b2ae0	00db1863357bb3a0f486ec6433ec03ccae2153bc22aec1553ae3e4318c127277	d5ff639af867bb68c07252739eeabcc2aeee420c91397907adde011d7f6de168	23fee58de97ace7c2d22eb1544f07e9b05092c2f9ae5cb122a823be21c0380cd
K06B-INDEX-SCAN-BLOCK-NETWORK	10	60d795c3ed1951811e223ea06954696b23a238463f3eeb5f8b5b304da91c5729	3	545548d55a512dcb5d21ca339a9b70ea4684b507b899f476ea4acef77009ea24	8	6e45d14020152620a85f3c5e82be226c41e9907449158305411761ef3350b499	69273fc807757be62c99bc85e6113352855f9a5a6bb9e05a286019f3b3b80cf3	336b177e992ec943157966d9303e84951c1844e5a64d2ff32e4113cee6ce8e0b	23fee58de97ace7c2d22eb1544f07e9b05092c2f9ae5cb122a823be21c0380cd
K06C-INDEX-SCAN-GOV	25	3d4238a6952fc52b2b8191d8caf9bb4346560ac09e93d64c4b6d4b925cec7f84	1	dded81de2095fb8a4752dc423f5f920444f64fea1a29982053823ae412284832	10	2a12f6c56494c1f9bd3f90b8cec2ecd09f257101302869937e786907bf9125d2	567850e7aeb25176d1280702f8698fe9b8eba5246f2d61b449e390ecb288bcac	2e6922a3ad1c8a28cd9ae09f3d454fba1b1a57544101688d9d429665eb066883	23fee58de97ace7c2d22eb1544f07e9b05092c2f9ae5cb122a823be21c0380cd
K06D-INDEX-SCAN-JSON	2	a955792f95f3439c2bb45ad847907ac83e831f8ecfdc6b30725f33b1ba8a3cd2	1	1e2cf242056da756659a730eef5c39ce163056e35325b624afc9651444f09c90	2	a2c1b3ea3873c371d9f4eb56973335ecf8ae39c3705d328c696d1f65e06a9436	c3cbcf5d1b11cf877a350af196057ebfcb9b4c55196734c4ec384ff9581994ed	8229bfcd36f89853098a1adf7f256d5b8a95da00e6d99315186b2f6a4cb2b77d	23fee58de97ace7c2d22eb1544f07e9b05092c2f9ae5cb122a823be21c0380cd
K06E-INDEX-SCAN-POOL	7	f22418d02e192155110a441d5774190d50caa689da92ffb4109ca8a86d5b793c	1	2212ad9d524e9474506c2e720fce9a6bd1cea0c9590dc4fe0a02d951fa011ec8	4	5b2a64a37bf28c1502c0f685c2c925f7d4a1f43b13514be5aab54d2b9ecf2ae5	9deb1f55c05d80a236bab3508d110c30a21f971584c4c84a41cd4639ed345f06	621a37abdfdc3e56ad392ab2443d703912c6d0d44cad4796655f105e8ba595ab	23fee58de97ace7c2d22eb1544f07e9b05092c2f9ae5cb122a823be21c0380cd
K06F-INDEX-SCAN-TX	17	3c5ac426d2c93e1b8e38a354b4058da55c723cc5971ae1de71dd0d0f6779ba9b	1	5301c26ee260c4830af31d1a8178781a90d5380dfcfa0faa239517504b519d75	7	2f3cf2275beee793d4b46372c9e2b7768617d783a017338ea5a17c81834fdf8d	0ed6d422831dc5daa314083159201415f9a1d34b56e055cc7c45ff1cb873a2af	8af3b919ad5325fe2553ebdbc7bd6029eb3c4ebea90b52090f360ea5159751f4	23fee58de97ace7c2d22eb1544f07e9b05092c2f9ae5cb122a823be21c0380cd
K07A1-INDEX-DEX-CORE-TRADE	15	e9ae5c0de4710376c181cbdcd3396bfe804b5937c3862f8f8cacc7ac9dfd56f0	12	4b8f3a42c3f87efb938c8854103534be15156e997c57967e5199f6b453b7fe74	4	254c6390cae2e4ffda328285ef4039344033926b6e77641ab95c2b8e59fad1d5	73b0e2d5f4874fc36a4a268c3ee80b888e6671171db443acdc601a683158d339	a4b7d1f1295955241be237e7b525605ead602d384b7b7b6d6b121000f3a097dd	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K07A2-INDEX-DEX-PENDING-POOL	17	f836a1a719b826446e948c15e852f24beeb737af735c26afa7a5a1b1ae1332fb	5	c45b37c2a098e460148a95638a1347b3466c85b08949ef0d9880a4a8f50b7d10	4	254c6390cae2e4ffda328285ef4039344033926b6e77641ab95c2b8e59fad1d5	a205468ed29db48bb5c6dabe5eb0dc5ff442b1347f57670761b187d945d6d374	f85e1d902d46d71db15f6302bb373c79e63d2ac0dee0ae9bb37794d0f3d29f47	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K07B-INDEX-LEDGER-DEX-MIN-MUESLI	33	2c153edc0ded908955f4e7fe16629058fae8fb805986d37f49e2ebae99ff7f36	13	0fc52045773cc2e8d848625391d288ece086ace3a3660bec63a6046c7bb0a320	4	b6bd1722df500ed0546baed6fc9541f86cb0ec44944e01e1227be16bea6ce959	0f0eed12f6125a597b511e8c86234ef9c0d25267b63101d5861b04e13c368eef	1e71d16b26ee8e203f31e5ed2fbf95455d1286407ca4127295607d77038232af	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K07C-INDEX-LEDGER-DEX-SPLASH-SUNDAE	35	6a224c8395b1fa8abdb1988f8c509992f27c331dea8beb0f9f774e39cb0f667e	14	e4e308ad26c1e9d737719b502d49d026bc2c7afa0472516db604006f7b39e750	6	1f3d3f0a8c82c1db43486f039c34c2060eef0562de076a4bedfa745090b5dc65	6f93df7a2a9faaa9ad638df419b01ea8bc4d578edc5a5c24a21dc5cbeb1bba73	1e71d16b26ee8e203f31e5ed2fbf95455d1286407ca4127295607d77038232af	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K08-INDEX-LEDGER-BACKEND	49	915757ade901bc1ab4ddc0e58102162cd5467567a0b13b84dd5509b650a6da41	3	985f3a3a8fe0266742dabc4b957c38ab7b625118a496a64e1d7e9266567cdf12	11	f31fc04dc877a1e1d68eee529b0d0a1c02ecc61cfc9ae47a44725f7565bbb283	536f32ad152ab72f81b300f6d1d5f05cf85933447320345ad5ce979a7b586347	d266da696b2c4bb75cb5a54cc00d00c4efc036b9f1bb73c6cc908162041eb762	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K09A-INDEX-CNT	12	12d81115c0598821582f030c3cba9fdaca695884c403848bfc5152687c5e2df5	12	7d0a0cdff208c2f8d595e0241838276cb329296959bba3b6a40566aae8bbafe5	1	62d4638cf52b626e60004109f3fed5e777f4ea83ca28186535ab6300b92290d6	3d29fc6965c93334c2828f1bc0c603e444471d8324b82b9fa0b7c61a42366025	4ff7fa07e3aac802f90ed0ffeb6669aaf4b733fa51dddde3974462bf4c8ac58d	23fee58de97ace7c2d22eb1544f07e9b05092c2f9ae5cb122a823be21c0380cd
K09B-INDEX-POOL	6	62292bc7a850edca8efa1ddec869e1fd78ad33f663d72778af6d19e1703b47d2	2	66703a42dc6c5d358d319b47972d7fa954fdf8efe73255a1b1c636e3cb6c4d86	1	6347768cae918b9092936dc867967eab3104314857dddcd9990f6e1582886646	34d14c5b6b8c27071839ab7e0822e44ff66c9667965ffd10711307062746e21a	49997d5331fba83454f1248a9beb486f650595625de59bab04dcc1ead1f051cd	23fee58de97ace7c2d22eb1544f07e9b05092c2f9ae5cb122a823be21c0380cd
K09C-INDEX-DEFI	7	7a01386c9c4f038088939e9986c7d69b18125ed9074774722276b510acc0b28c	4	471d63a0a1eb4b669411f794e7182e57d01f9944be9e4a81d9e411e16da37f16	2	a2c1b3ea3873c371d9f4eb56973335ecf8ae39c3705d328c696d1f65e06a9436	4ddf31c2bca1b8d8aaf911440adb19262eb20cf0686b87a947c7e5de47020339	5d84ad375cdd0f28db448fd14e0a4210ad2bc02136298816261b9746ca71f0ea	23fee58de97ace7c2d22eb1544f07e9b05092c2f9ae5cb122a823be21c0380cd
K09D-INDEX-UTXORPC	5	76798c82aaecda5d2eaa0f11702f3f3971ad01f830f6d46c8beeaf9f3d45a64d	2	98447329757373c5ee0fd34e3351db3edf99547c0fbf6ac8896f434fea883feb	4	254c6390cae2e4ffda328285ef4039344033926b6e77641ab95c2b8e59fad1d5	46dea8b511bcb7f9f7fa8bf1d8f6a7d9eeb0f5ed3045c0776521eec82892fd4a	d5ff639af867bb68c07252739eeabcc2aeee420c91397907adde011d7f6de168	23fee58de97ace7c2d22eb1544f07e9b05092c2f9ae5cb122a823be21c0380cd
K10-INDEX-LEDGER-INGEST	27	1c2ba9e497a2a14c7aa7bd943f931fff9b12b6adb6fa241b1d1347800262bd30	5	f06b84f4cd2c447bc9585b76015fed24171647e7f606b3ea9a608a1a1b00196d	14	375312f6357ea47baa6f10cbe6a6e3a57da25ee8327e89c60881a94eda78fd3a	6752fb24d86c48ae78044973551b80f36c68c121e3b98432ffec308d4e91a77d	86e078294d68608f14a936ed7e91e56bd45b93107c96d4105153d978583f1745	9c717924180aae818511105786a7b5403f61c04249bd8b76c630385289da3d17
K11-SENTRY-LEDGER-VALIDATOR	37	df4ce1408800190629dde844c2f7491881a6839f2f92f57e1d5a6a57059d621b	7	6d48f1ae958513d0c1c481048f0322f29fd997261c326b0efa2ae87b075c0db5	12	73cb07a36ddafcbe90ec91819f6f40d03203db2705b4f725f13b55e4f2974c36	210a25fe57a7b0d8eee85362c85f9b34ae4d4a4200891a82604b143108580647	8118ba491ff1a6408d480bfd30043d9d09d4bf2e45c180f331b78813946a8483	21adcda06d5078ac62a8697f4e60d38a2349aadb6a16d14d2593882f58e0d2df
K12-SENTRY-LEDGER-PIPE	14	5089defaa697ebfc69d6ae246ec21617024e7ac45f69331f9ffd1fb7a26bb2b6	5	9d3464cfef4e859675c1b5917d2447eb3d5efb9088a4003a263234c329a14a3b	4	b8524c25a33047fb86ea0160cb9dfcecde7743460447eb3f00519ada72d89f41	a9fa067477651735159dd164a319b1a5bcbc9522348294249754bfddd1751af6	8118ba491ff1a6408d480bfd30043d9d09d4bf2e45c180f331b78813946a8483	9c717924180aae818511105786a7b5403f61c04249bd8b76c630385289da3d17
K13-INDEX-CONSENSUS-OBS	5	e01ea02be10fab27685d20dc192f67fbd1f49082ee479f3fe3c49128048430df	2	644a590b52d05cd131437f644fc7089f14a93dfb57b15390616ee1330d9973e5	3	84e7de95edc1fac21980c91f8cd5d81be7485fb5326b0d361c8a00535ccb19f2	e30e0e3433a9c31afe88cf1f55c4851ac9cc47f16faa1a43996c637554eb4ab0	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K14-SENTRY-PROTOCOL-SIGNATURE	15	7744a9dfda5b00d80b758df942594fc56359da7193e4c50ca27c6289797d5cf0	5	ccab08a8c83ba5f963b5953c427cdbbe3efa60a296596d13d16cc299cba2233b	9	7eee101d7292a653ffbd470fc921b7b0d12d5a21cf715948ea133a74a55db40a	adb9b4f2a460c1978bdb236ce613c17cab1d2bb8748ec587983b5c8f8fccc6e1	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	21adcda06d5078ac62a8697f4e60d38a2349aadb6a16d14d2593882f58e0d2df
K15-ROLLBACK-SIGNATURE	3	9fddba359a0589b586078197bddcf5c033d06bcf8105ea88ab703aebe51a596b	2	8e69edadf05990450bdf891424a3d3ee379913dccec1540430b5f0bf37ac5088	3	6e439879d6caec7a19dc89cf462fe8846537bc699a8919db206d3831f20c535c	057f117ae9d6c9138bb79ebc6d62d651c132bad826b14f9907e57eb57009b3cf	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K16-LEIOS-OBS-INTERNAL	27	86e8cbb7d281a9ae269aa3a34dfa8f623528ed4206eb46ac46993aeca5f7431c	3	8865243d4a9cec4c50c01eefdfc12d870b82ff06e1c0acdc4a12aca600a2985a	12	49096452c298f4ffaaed75967ed24016a79c16a35b61e15563013be804a9f914	9e6cdd637d61b2d2b122f00b2f3cf366740edf4cedb9396097816dee90fa0f1f	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K17-LEIOS-WIRE	10	68384d6234eb10c365be8ead3dec877904a729eda8c257b0217345e2b69673b7	1	f237d604ae594c6956d8e327cae97946ee4a454739aaa1e789be3fda0d21b0c4	4	877fceb44d44d0d57dc916e50012dc1ab97b7075d9f02b6f2602c6bd65e48dfb	9e2ab7ec945bc771d471053a4a1975e7e2f5cc92c258bd06f9cc398a9ab42e11	e4aa96ddf83711bb9ebd95dcb7e270ec5a8c05ca3ea1ee2df5066217acfddf5a	2941bbb8e3fd62b7e9da119f3080992ece3dc079346adcbbc180424638ff7836
K18-INDEX-STORAGE-CORE	27	e140dbeed74a72cb811513b839db39f8495e4ae193d9baa4b5fa9cf4f629ef4a	11	96a21cb842dc0fdddff3b775c673564c96d7340b5c0e5b43c24cc218bf3cb95c	5	661b3d87400a5fd52c24a6a3ce6eb7313956ce3b941e38254809fd5d8b7af95a	f8fb6f4926920170664e797e0507a93ef00bfcea131a4853ff794bd50b28247c	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K19-INDEX-STORAGE-PIPE	15	f8ff09d1a59e82caf32834f307b8148f9bdac64e891a7f2ca245ef4f3ba6dfe7	8	01ee385daf28327626f1fd2984d7dec457e9c5d3daaed5bcbd50f8171d796ea9	1	152c3e2b2d361ca866fc7e43358ed4c5b5a0a601de56ccb0a86a9e7fb319bcc6	3462d6a844e3db81b5dc79d90d819bf61830ebaa7b088c08b6ecc442187355e7	17097a4a822958a6ed03a8557a916df0e9e6a9fbfac3162d42350df71c2b105f	9c717924180aae818511105786a7b5403f61c04249bd8b76c630385289da3d17
K20-SENTRY-STORAGE	9	121950c325fa306abedadcc59705a6edecd15f8258710ed628256b4e6fdbb5d0	2	d3ae520987ed72748fd98eeb320bc83a73ed0d0dae07a2906c7a62db1d1035d1	4	c2e79f30c20718757aa42cb2011206a8223bdef6ece3d200c12a6c16412eba3d	ecb79dd8c6c7962c4b68999aea78973a802df0fb6cc4f67f1174ddc6b97d03cd	2de399b54660e3ffa1b417c18d0a62ed52c0e6cdc92e17dd6c0442a609cab179	21adcda06d5078ac62a8697f4e60d38a2349aadb6a16d14d2593882f58e0d2df
K21-FROM-GENESIS-D04B	15	6765b0910df424f1ab8bf78c780ae117c06d27c332554ac7789f2b0a5342b228	1	022149d3ad7537639de23e2a06349c95e0ff999a6304bf402d83dcefed52c8a9	11	af299500717250e505641722bb477a49a7f6973c52e2b96e1b64ac622bb42c9a	cfb9089fe4eafe597d5b374d8cebed15915a9596273d27f1a5ed8c220fa740c3	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
K22-VALIDATION-INTERNAL	2	dfbb582863d24a53170b598f3e285742ffb00543c906303c0b6d196401fe55c4	1	c1b85fe3890302254e954977b0a545123f36de4dec2894a1b9b87f850f32fe10	1	b4a8f6f3eeabba6d058a5533ddd63bdff00295985d5c033d0f13a64264072827	9b099d9ac6db2d786acdcc0e47f8955194ab0c837fe56ce4f16e60f781120fb3	f55953cf55b2e3215ce19fe3b8e2b2de15a6afa1007c2fc9149c10dc5e2a4e1d	7b30fc2fdaef72b98e94728737a94aba03204954ff778282d8bf06a92fa97e47
M01-NODE-APP-ARTIFACT	1	ea3d805bf75e46ec2450d1ba27c11a1f73cc1d2e781e9007a5499e03079ad9ca	0	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	1	1751687bd73fd7e96b71034bfd95d163b8de88697a1ff5d2ce31dafa44626d0e	124936b86367d3229ee6fca0f15ab6c6d51d275eab2f1729c0f50a986673115b	804d10454602b6d7b9ff55e4cbc2f852dcb57473c659ce4dab04e88d28029e5b	daee1cd25194ae952d046ad9b9c81d3c07dc5332440b58d6d7461b248be56712
M02-CORE-ARTIFACT-D06	4	21c7d2626d80be9552d40bb1d6bfe15652695a9754469a1e42f687da53f8c190	0	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	4	a83ea41f8deb14f881c2e4c1c4fad519d699e868e9d84708ba6ec3270a953a1a	92403d2e9e0098120bc2be66bebd948d355b91f7c1797d114db07fa5515f86eb	ea14e47d85e76d4c4ac0d7eb2104e362acd220f209fdd90ec3d28b0b58e711bd	daee1cd25194ae952d046ad9b9c81d3c07dc5332440b58d6d7461b248be56712
M03-NETWORK-ARTIFACT-D06	1	e817ec0edf03542e6df013a52399228820ba92388d2b7f42ff5a4eec08b24700	0	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	1	1474f98f3d48302cc739d3e45ce9fb0fddac7d0b07d925fa85ee640ef9c4068a	5d9ab06a2678a2ac4577c40d84a2d65436d367f151689209ac70594c8662b355	ea14e47d85e76d4c4ac0d7eb2104e362acd220f209fdd90ec3d28b0b58e711bd	daee1cd25194ae952d046ad9b9c81d3c07dc5332440b58d6d7461b248be56712
M04-ADAPTER-ARTIFACT-D06	4	5807b38fde2940a198e2ad52eb990c02737324545f682f460a7bf17994eed4aa	0	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	4	aa7d3cc64d79aa3dd0850685aa45c52f1becf45c6ce3cfb07883726c49495d20	2494d8ec8af15de738166a7d69c9156c0b9636477c38563168153b34fafc59e3	ea14e47d85e76d4c4ac0d7eb2104e362acd220f209fdd90ec3d28b0b58e711bd	daee1cd25194ae952d046ad9b9c81d3c07dc5332440b58d6d7461b248be56712
M05-BITGONG-CONFIG	11	3ba17df2e3b21b8a977a610b614dfa5a89b5b530e56c6e0e10fafd7ff6239336	3	90a4e9276fb44dd7791238edda749336c7a91821dea663cc1e38616ccb37c4ad	3	90a4e9276fb44dd7791238edda749336c7a91821dea663cc1e38616ccb37c4ad	24c526f0d4803a6056f0a08d11f14661d97abc34d81d229a71abdb175c775387	68890dea5359a7203d40e9d89338a32ce8f966552faf3962c4b00765f7844530	f5d9c7dd2d45335ef3587bb07459bf83cb45bf78e504f2e3416bd5b9d4ae70e5
M06-BITGONG-MIXED-CONFIG	8	608f8a8833a4981e55c74ea5b2c4b4d3c3fc66bea102306bffd05bd118476d00	2	21ecd4a0fe6162cadda716667bc8577164c74f44b7fb0e412f7254063eafb7cd	2	21ecd4a0fe6162cadda716667bc8577164c74f44b7fb0e412f7254063eafb7cd	a8325f372905476e7d0d952600a68857a9b3bc320d13d368fdb71b2065afe9b6	437dc2b44d10b8ee3b59a0c8f42874d05f42f6662fe7555865f9a1ecd4cc0ce3	f5d9c7dd2d45335ef3587bb07459bf83cb45bf78e504f2e3416bd5b9d4ae70e5
M07-TXFUZZER-INTEGRATION	1	92f12b376d3a90bebcd62d05b2f140635d13a22b4a022d51d83d654e5335f56a	1	3bfb112c019d05b51e2a151d365904b1ea93afee20e7e92de55e0efd2da6f748	1	3bfb112c019d05b51e2a151d365904b1ea93afee20e7e92de55e0efd2da6f748	56dfdb967a3d2a4b2abb3e29794074e947ef0a38c665b4625efcd2b1b7591b27	3bdbcfc798e3ee324c76fc02f25dce2ccafa072fb2b1b45d3cf54e910fa5f828	7c0cc44887166bd6fb5af5a5da4be096f1cea0519bffda691fb63a72cfee6dc7
M08A-KALXAS-INDEX-CONFIG	4	fe4a8ef9b3b2be6000726472753503526da911797c6a2148c808c327e6f08132	1	c2f3878a950e8bcd9151321c61057135a263dda87c04f25fa6ad9ae9bf209106	1	c2f3878a950e8bcd9151321c61057135a263dda87c04f25fa6ad9ae9bf209106	2ba55fabe8a277379e344585729b14979486e8e20cc01077703493b95b96f698	aabf981f3ba7a1cc7b86d3325fee5129b15b35cc3ebac62f926ed756f0fbfec2	e184bae4ce7b4bf189edbb464a79196fe005e9bbe677fdf83927cee359d6569d
M08B-KALXAS-SENTRY-CONFIG	36	9fc6483fdb9d37b839e99d65f33d40b8da42c56a7b3c15b7464e9f55c7c93648	9	a3ee7bb5cb6068a61c67c318e0afabc44ccb929890af00e7dd5300315b79bd31	9	a3ee7bb5cb6068a61c67c318e0afabc44ccb929890af00e7dd5300315b79bd31	c4b1187d1d5f1bcce5326b6c7c0336f45e1d06c39fd3bc041fc38bf1d61ae3e2	53128074c9b47a326af8d39e5a751daacb5bc3415149c2ad6f4313108b127eaf	71d2637260dd61f4f2c9d6d970c945811eb39340d811a0a344889c0e34b5f155
M10-FROMGEN-CONFIG-D04B	4	46d91d9f2a6bd49ff922e09048c418947fd58d8a4247eff3f60228ed9c2a16b8	1	f64f1782fa466b69f9aaf16d4990ab9194ce8221ea2fb30596c9b51fc0675774	1	f64f1782fa466b69f9aaf16d4990ab9194ce8221ea2fb30596c9b51fc0675774	aa61bfc0d1631ed042424c83511de408724714eee180bccf787c71e311612e42	e6e0feb90802ca64b264465d97106f34e346cb4dcb4b58cd0002631c99e0daa0	a7f5cf19fdb779272b12bed17134c60d18d464fddfda599b8a70fdc5cab185d1
M11-RESOLVED-CLOSURE	1	80f1792510f3cc62c1f139dc21312124bd08b4cb25bea2bc086172a988a0cfca	0	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	1	242a93dccfad54e701b5e31ec6c8ef5314cb62c07c4f04d6720bd5a5436ef042	c9c09dd37c7471b0f7a189a0e749d4d64b6dad3107dd0e65043082404f0612f1	d3398a8636ebf3ddca46f13b6839d6cd555a0a1901816ee84aeb16fe03b7447d	30383ff3fe4a8a6d8d5c040b841daef5025bef85e726f98b8a8ea23d9d869731
M12-BITGONG-DIST	1	ac3512db066cba7cf55c7d10ddf4d30503fbe92cd31fde2921852a58c2a3e024	0	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	0	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	32f9e43fd282a7f8217cf4ca0fd269de7e1ad0689b290fc384429cd763407aba	1e10ac6002325df0a4daf421cac6bde6cda0643a9b946075ca296aaff1b1373d	f5d9c7dd2d45335ef3587bb07459bf83cb45bf78e504f2e3416bd5b9d4ae70e5
M13-KALXAS-DIST	1	7d73198bfea628fceed625d29a4c26b2b872b6092f7d7237f24c7fd18b383fb3	0	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	0	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	8d083a318d7736a9a981e9889785253ca9b9e7817aace5f4d4f03a441bd2d8b7	91ab387c42699371f222c6277bb90633e8b4cb8d16d046f7c66047417e60914b	71d2637260dd61f4f2c9d6d970c945811eb39340d811a0a344889c0e34b5f155
M14-CRYPTO-NATIVE-D06	1	b7c0d01cec9ca8a4abc4307b728ade9d5f85db8d6f8f6dcd58fab3d4c1e6871c	0	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	1	3d972b172df63feaff72540b2d90605a9e40ebf6f3b2c56d65b7fa51b813e7ec	7691cf53733b790a2deb5692e8221b0214c36fa27557ee95d954aa00a20db725	e2937338ed90056a6882526a0eed285477c779a475305a61979ff7c4ac655ea6	daee1cd25194ae952d046ad9b9c81d3c07dc5332440b58d6d7461b248be56712
M15-STORAGE-NATIVE-D06	1	1c71b8912a659ab4d4fbf2196d99da11c0dafbcf31733b805b28cf67430da7ca	0	e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855	1	46b3c9354efd4f483ebdff688ab8aae9c35b1dcc4b6c6c3a182b45d779bcf6cc	e5e37289ba320f5a8e4aa1f22d586d850425ff92c1b986a84b00709346e48836	4973858aaa567cf32fa4ab524b6d9bb5314894cdad6d61194c36076e7c1288ec	daee1cd25194ae952d046ad9b9c81d3c07dc5332440b58d6d7461b248be56712
PKG07B_SET_HASHES_END
```

## Mechanical audit commands

Run this block from the repository root. It checks the input pin and 18-field shape, expands the
normative map, proves exact-once domain coverage and declared card counts, checks the complete DAG,
recomputes all six set hashes plus both path counts, enforces the 15-path cap, and verifies the four
aggregate distributions. Run it twice in clean temporary files; identical successful output is the
determinism check.

```sh
set -eu
export LC_ALL=C
report=${report:-lode/reports/2026-07-23-pkg-07b-api-remediation-fanout-b3acb8fae.md}
table=config/architecture/bean-supported-api.tsv
test "$(tail -c 1 "$report" | od -An -tuC | tr -d ' ')" = 10
spec_file=$(mktemp)
map_file=$(mktemp)
order_file=$(mktemp)
domain_file=$(mktemp)
expected_file=$(mktemp)
actual_file=$(mktemp)
expected_hashes=$(mktemp)
actual_hashes=$(mktemp)
aggregate_file=$(mktemp)
trap 'rm -f "$spec_file" "$map_file" "$order_file" "$domain_file" "$expected_file" \
  "$actual_file" "$expected_hashes" "$actual_hashes" "$aggregate_file"' EXIT

test "$(shasum -a 256 "$table" | awk '{print $1}')" = \
  771a9db80f1b3ca7f88d07853c6bc4f395b6b4ef3152f3c213e2640d8755505f
test "$(awk -F '\t' 'NF != 18 { bad++ } END { print bad+0 }' "$table")" -eq 0
test "$(awk -F '\t' 'NR > 1 && $3 != "c3a432a6d9665e097225efc276faf43e27dddd35" {
  bad++
} END { print bad+0 }' "$table")" -eq 0

awk '/^PKG07B_ROW_MAP_BEGIN$/{p=1;next}
     /^PKG07B_ROW_MAP_END$/{p=0}
     p{print}' "$report" >"$spec_file"
test "$(awk -F '\t' 'NF != 3 { bad++ } END { print bad+0 }' "$spec_file")" -eq 0
test "$(wc -l <"$spec_file" | tr -d ' ')" -eq 84
test "$(cut -f1 "$spec_file" | sort | uniq -d | wc -l | tr -d ' ')" -eq 0

awk -F '\t' '
  {
    n=split($3, token, ",")
    for (i=1; i<=n; i++) {
      if (token[i] ~ /^API-[0-9][0-9][0-9][0-9]\.\.API-[0-9][0-9][0-9][0-9]$/) {
        first=substr(token[i], 5, 4)+0
        last=substr(token[i], length(token[i])-3, 4)+0
        if (last < first) exit 1
        for (id=first; id<=last; id++) printf "%s\tAPI-%04d\n", $1, id
      } else if (token[i] ~ /^[A-Z][A-Z0-9.-]*$/) {
        print $1 "\t" token[i]
      } else {
        exit 1
      }
    }
  }
' "$spec_file" >"$map_file"
test "$(awk -F '\t' 'NF != 2 { bad++ } END { print bad+0 }' "$map_file")" -eq 0
test "$(wc -l <"$map_file" | tr -d ' ')" -eq 1189
test "$(cut -f2 "$map_file" | sort | uniq -d | wc -l | tr -d ' ')" -eq 0
awk -F '\t' '
  NR==FNR { declared[$1]=$2; next }
  { actual[$1]++ }
  END {
    for (id in declared) if (declared[id] != actual[id]) exit 1
    for (id in actual) if (!(id in declared)) exit 1
  }
' "$spec_file" "$map_file"

awk -F '\t' 'NR > 1 && $18 != "PROPOSED" { print $1 }' "$table" | sort >"$domain_file"
cut -f2 "$map_file" | sort >"$actual_file"
cmp "$domain_file" "$actual_file"
test "$(
  sort -k1,1 -k2,2 "$map_file" | shasum -a 256 | awk '{print $1}'
)" = 59f76de2d52121c622bbf1ff01ad7c3b0a33cf9e91b020ab47319799e9c132fd

awk '/^PKG07B_CHILD_ORDER_BEGIN$/{p=1;next}
     /^PKG07B_CHILD_ORDER_END$/{p=0}
     p{print}' "$report" >"$order_file"
test "$(awk -F '\t' 'NF != 3 { bad++ } END { print bad+0 }' "$order_file")" -eq 0
test "$(wc -l <"$order_file" | tr -d ' ')" -eq 84
test "$(cut -f2 "$order_file" | sort | uniq -d | wc -l | tr -d ' ')" -eq 0
cut -f1 "$map_file" | sort -u >"$expected_file"
cut -f2 "$order_file" | sort >"$actual_file"
cmp "$expected_file" "$actual_file"
awk -F '\t' '
  { rank[$2]=$1; dependency[$2]=$3 }
  END {
    for (child in rank) {
      if (rank[child] !~ /^[0-9]+$/) exit 1
      if (dependency[child] == "-") continue
      n=split(dependency[child], dep, ",")
      for (i=1; i<=n; i++)
        if (!(dep[i] in rank) || rank[dep[i]] >= rank[child]) exit 1
    }
  }
' "$order_file"

awk '/^PKG07B_SET_HASHES_BEGIN$/{p=1;next}
     /^PKG07B_SET_HASHES_END$/{p=0}
     p{print}' "$report" >"$expected_hashes"
test "$(awk -F '\t' 'NF != 10 { bad++ } END { print bad+0 }' "$expected_hashes")" -eq 0
test "$(wc -l <"$expected_hashes" | tr -d ' ')" -eq 84
test "$(shasum -a 256 "$expected_hashes" | awk '{print $1}')" = \
  653eeed34ff0bf95b5e31fdd28e7c7aaeb5a1f99e6bad2b500e755d761a072f1

perl -MDigest::SHA=sha256_hex - "$map_file" "$table" "$order_file" "$report" \
  >"$actual_hashes" <<'PERL'
sub set_hash {
  my %unique;
  $unique{$_}=1 for @_;
  return sha256_hex(join("", map { "$_\n" } sort keys %unique));
}
my ($map_path, $table_path, $order_path, $report_path)=@ARGV;
open my $map, "<", $map_path or die $!;
while (<$map>) {
  chomp;
  my ($child, $id)=split /\t/;
  push @{$ids{$child}}, $id;
}
open my $table, "<", $table_path or die $!;
<$table>;
while (<$table>) {
  chomp;
  my $raw=$_;
  my @field=split /\t/, $raw, -1;
  $raw{$field[0]}=$raw;
  $consumer{$field[0]}=$field[5];
  $provider{$field[0]}=$field[8];
}
open my $order, "<", $order_path or die $!;
while (<$order>) {
  chomp;
  my ($rank, $child, $dependency)=split /\t/;
  $dependencies{$child}=$dependency eq "-" ? [] : [split /,/, $dependency];
}
open my $report, "<", $report_path or die $!;
while (<$report>) {
  if (/^\| `([^`]+)` \|/) {
    my $child=$1;
    my @field=split /\s*\|\s*/;
    next unless defined $field[5];
    my @candidate=split /\+/, $field[5], -1;
    my $valid=@candidate ? 1 : 0;
    for my $lane (@candidate) {
      $valid=0 unless length($lane) == 1 && $lane ge "A" && $lane le "Z";
    }
    $lanes{$child}=\@candidate if $valid;
  }
}
for my $child (sort keys %ids) {
  die "missing DAG row: $child\n" unless exists $dependencies{$child};
  die "missing lane set: $child\n" unless exists $lanes{$child};
  my @id=@{$ids{$child}};
  my @consumer=grep { $_ ne "-" } map { $consumer{$_} } @id;
  my @provider=grep { $_ ne "-" } map { $provider{$_} } @id;
  my @full_row=map { $raw{$_} } @id;
  my (%consumer, %provider);
  $consumer{$_}=1 for @consumer;
  $provider{$_}=1 for @provider;
  print join("\t",
    $child, scalar(@id), set_hash(@id),
    scalar(keys %consumer), set_hash(@consumer),
    scalar(keys %provider), set_hash(@provider),
    set_hash(@full_row),
    set_hash(@{$dependencies{$child}}),
    set_hash(@{$lanes{$child}})
  ), "\n";
}
PERL
cmp "$expected_hashes" "$actual_hashes"

test "$(awk -F '\t' '
  NR==FNR { card[$2]=$1; next }
  FNR > 1 && ($1 in card) && $6 != "-" {
    unique[card[$1] SUBSEP $6]=1
  }
  END {
    for (key in unique) {
      split(key, field, SUBSEP)
      count[field[1]]++
    }
    max=0
    for (child in count) if (count[child] > max) max=count[child]
    print max
  }
' "$map_file" "$table")" -eq 14

for column_hash in \
  2:0d1fc99214cca24b9a3dba04ec6503ef391fee82e77922d4374d9e2924b479a2 \
  4:2f5d5f8caeab83b63e96cc802eacb5e5d367eac8cd8f4cb5fe5295c45ea057f8 \
  10:bcb73ba5f0374b45ed5bd3515c85f310a7c6b064be63c36984d509cd8894a954 \
  16:8f3a54bc244039f5090a98a0b1afcce943c0c6a98c1c26c93b963aaa7a1cba13
do
  column=${column_hash%%:*}
  expected=${column_hash#*:}
  awk -F '\t' -v column="$column" '
    NR==FNR { wanted[$2]=1; next }
    FNR > 1 && ($1 in wanted) { count[$column]++ }
    END { for (value in count) print value "\t" count[value] }
  ' "$map_file" "$table" | sort >"$aggregate_file"
  test "$(shasum -a 256 "$aggregate_file" | awk '{print $1}')" = "$expected"
done

test "$(cut -f1 "$map_file" | sort -u | awk '
  /^B/{b++} /^K/{k++} /^M/{m++}
  END { print b, k, m }
')" = "17 52 15"
test "$(awk -F '\t' 'NR > 1 && $18 != "PROPOSED" { n[$2]++; total++ }
  END { print n["type"]+0, total-n["type"] }' "$table")" = "1110 79"

bash scripts/lode-check.sh
git diff --check
```

Successful execution proves the 1,189-row exact domain, 84-card exact map, complete acyclic
lower-rank DAG, current-path maximum of 14, current aggregate distributions, and all per-card
row/path/full-row/prerequisite/lane hashes. The full-row hash is deliberately stronger than the row
ID hash: any edit to any of the 18 raw TSV fields, including `base_sha`, invalidates it.

## Acceptance and next safe move

PKG-07B-R3 acceptance is documentation-only. It does not grant a child lease, create a repository,
change a remote, or unblock a cut. B01 and K01 are absent because their wallet and index N2C migrations are complete at this base.
After coordinator review and merge, the coordinator may issue the earliest unblocked child only
through the literal lease contract above. Shared paths serialize, and
any newly discovered path requires a ledger amendment before work resumes.

A card may be carried across a refreshed census only when its base/table pin, row count, exact row
IDs, canonical full-row hash, consumer-path hash, provider-path hash, exact prerequisite hash, and
lane hash all match. Any mismatch requires regeneration and coordinator review of that card.

Regenerate this report whenever the table hash changes. Code-remediation rows must reach zero before
artifact/configuration closure; D-02B then remains subject to owner review, D-06, the two
repository-specific D-01B tuples, final manifest/catalog verification, publication, deployment, and
remote/cut gates. `M07` preserves the tx-fuzzer integration-to-node-app disposition, `M10` preserves
the from-genesis/D-04B disposition, and retired `M09A`/`M09B` authority is not revived.
