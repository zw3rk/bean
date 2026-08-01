---
type: Runbook
title: "Preview LSM rollback driver"
---

# Preview LSM rollback driver

This runbook defines the controlled rollback source required before preview LSM
cutover can be considered complete. Unit tests already cover rollback logic, but
cutover evidence must exercise the deployed `bean-index --backend=lsm` process
through its normal N2N live-follow path.

## Goal

Drive a side-by-side preview LSM runtime through:

1. one or more real preview `RollForward` events above the LSM base tip;
2. a `RollBackward` to an earlier point that remains inside the live overlay
   window;
3. route captures before and after rollback proving overlay and projection state
   changed and then reverted.

The rollback source must be pointed only at alternate local smoke ports. Do not
use it against the public service.

## Driver Contract

The driver is an N2N ChainSync peer that accepts the existing
`--relay-host/--relay-port/--relay-magic` client path used by `bean-index`.

Required behavior:

- Serve a real preview intersection at or before the LSM manifest tip.
- Roll forward at least one block above the manifest tip.
- Emit a `RollBackward` to the manifest tip or to a later live-window point.
- Continue serving from the rollback target long enough for smoke probes to read
  the reverted tip.
- Log every emitted event with slot, hash, block number, and direction.

Implemented entrypoint:

```sh
nix develop -c gradle :bean-index:rollbackDriver \
  -ProllbackDriverArgs="--lsm-dir=$LSM_DIR --immutabledb=$IMMUTABLEDB --relay-magic=2 --port=3051 --forward-count=1 --rollback-delay-ms=5000 --event-log=$OUT_DIR/rollback/event.log"
```

For local synthetic rollback drills, first build a tiny LSM base plus matching driver store:

```sh
nix develop -c gradle :bean-index:rollbackFixture \
  -ProllbackFixtureArgs="--out-dir=/tmp/bean-index-synthetic-rollback-fixture --block-fixture=bean-index/src/test/resources/block/preview-conway-block-txs.cbor --network=preview --force"
```

Then run the driver with:

```sh
nix develop -c gradle :bean-index:rollbackDriver \
  -ProllbackDriverArgs="--lsm-dir=/tmp/bean-index-synthetic-rollback-fixture/lsm --immutabledb=/tmp/bean-index-synthetic-rollback-fixture/driver-immutable --relay-magic=2 --port=3051 --forward-count=1 --rollback-delay-ms=30000 --event-log=$OUT_DIR/rollback/event.log"
```

The driver reads the LSM manifest tip from `bean-index-lsm.properties`, confirms
that block exists in the bean `ImmutableDb`, serves that block plus the requested
number of later blocks, and emits this ChainSync sequence:

1. `IntersectFound` at the LSM manifest tip.
2. normal post-intersection `RollBackward` to position the client cursor.
3. one or more real `RollForward` messages above the manifest tip.
4. the rollback-under-test `RollBackward` back to the manifest tip.

Evidence output:

- `rollback-evidence.properties`
- `rollback/before-tip.json`
- `rollback/after-tip.json`
- `rollback/before-overlay.json`
- `rollback/after-overlay.json`
- `rollback/before-projection.json`
- `rollback/after-projection.json`
- `rollback/event.log`

The existing `scripts/bean-index-preview-smoke.sh rollback-template` command
creates the required file layout and schema. The driver or operator must replace
the template samples with captures from the controlled run.

## Operator Flow

1. Start the controlled N2N rollback peer on a localhost or private host port.

   ```sh
   mkdir -p "$OUT_DIR/rollback"
   nix develop -c gradle :bean-index:rollbackDriver \
     -ProllbackDriverArgs="--lsm-dir=$LSM_DIR --immutabledb=$IMMUTABLEDB --relay-magic=2 --port=3051 --forward-count=1 --rollback-delay-ms=5000 --event-log=$OUT_DIR/rollback/event.log"
   ```

2. Start LSM side-by-side with:

   ```sh
   RELAY_HOST=<rollback-peer-host> \
   RELAY_PORT=3051 \
   RELAY_MAGIC=2 \
   scripts/bean-index-preview-smoke.sh start-lsm
   ```

3. Capture the pre-rollback direct route samples:

   ```sh
   scripts/bean-index-preview-smoke.sh smoke-direct
   cp "$OUT_DIR/lsm/lsm-ogmios-tip.body" "$OUT_DIR/rollback/before-tip.json"
   cp "$OUT_DIR/lsm/lsm-kupo-matches.body" "$OUT_DIR/rollback/before-overlay.json"
   cp "$OUT_DIR/lsm/lsm-rich-dex-pools.body" "$OUT_DIR/rollback/before-projection.json"
   ```

4. Trigger or wait for the controlled peer to emit `RollBackward`.
5. Capture the post-rollback direct route samples:

   ```sh
   scripts/bean-index-preview-smoke.sh smoke-direct
   cp "$OUT_DIR/lsm/lsm-ogmios-tip.body" "$OUT_DIR/rollback/after-tip.json"
   cp "$OUT_DIR/lsm/lsm-kupo-matches.body" "$OUT_DIR/rollback/after-overlay.json"
   cp "$OUT_DIR/lsm/lsm-rich-dex-pools.body" "$OUT_DIR/rollback/after-projection.json"
   ```

6. Copy the driver event log to `$OUT_DIR/rollback/event.log`.
7. Write `rollback-evidence.properties` with:

   ```properties
   rollback_source=synthetic
   rollback_from_slot=<slot before rollback>
   rollback_to_slot=<rollback target slot>
   overlay_reverted=pass
   projection_reverted=pass
   verdict=pass
   ```

8. Run:

   ```sh
   scripts/bean-index-preview-smoke.sh validate-evidence
   ```

## Acceptance Criteria

- The driver uses the same N2N event path as production live follow:
  `N2nBlockSource -> ChainSyncFollower -> IndexIngestor`.
- `after_slot` is lower than `before_slot` and equals `rollback_target_slot`.
- The LSM runtime stays on the same generation; no rebuild is requested.
- Kupo, Ogmios, UtxoRPC, rich DEX/CNT, and projection routes remain available
  after rollback.
- `overlay_reverted=pass` and `projection_reverted=pass` are backed by captured
  before/after files, not hand-written assertions alone.

## Current Status

As of 2026-06-26, this repository has the controlled N2N rollback peer
implementation and regression coverage. Preview public cutover must keep the
rollback evidence todos open until the driver is run against the preview LSM
runtime and the resulting evidence bundle passes validation.
