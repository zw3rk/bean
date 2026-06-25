---
type: Report
title: "Synthetic LSM rollback evidence"
---

# Synthetic LSM Rollback Evidence

- timestamp: 20260625T223518Z
- fixture: /tmp/bean-index-synthetic-rollback-fixture
- rollback source: synthetic controlled N2N peer
- rollback_from_slot: 112320102
- rollback_to_slot: 1000

This local evidence uses the tiny fixture built by `:bean-index:rollbackFixture` and exercises the
normal N2N live-follow path of an LSM runtime.

## Fixture

The fixture generator created:

- LSM base: `/tmp/bean-index-synthetic-rollback-fixture/lsm`
- Driver ImmutableDB: `/tmp/bean-index-synthetic-rollback-fixture/driver-immutable`
- Base point: slot `1000`, hash `5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a`
- Forward point: slot `112320102`, hash `8956fc8f23e1f25ff775e8497f9e42d13fab58217cfc92c786dcd6bf60e20f1f`
- Fixture block: `node-app/src/test/resources/block/preview-conway-block-txs.cbor`

The LSM runtime was started without `--immutabledb`, so the forward block could only arrive through
the normal N2N live-follow path from the rollback driver.

## Evidence

The driver emitted:

1. `intersect` at slot `1000`
2. cursor-positioning `cursor-rollback` at slot `1000`
3. real `roll-forward` at slot `112320102`
4. real `roll-backward` to slot `1000`

Captured route samples:

- `rollback/before-tip.json` shows Ogmios tip slot `112320102`.
- `rollback/after-tip.json` shows Ogmios tip slot `1000`.
- `rollback/before-overlay.json` shows the match `created_at.slot_no=112320102`.
- `rollback/after-overlay.json` shows the same match restored to `created_at.slot_no=1000`.
- `rollback/before-projection.json` and `rollback/after-projection.json` are both `[]`; the tiny
  fixture does not create a DEX pool, but the rich projection route stayed available across rollback.

`rollback-evidence.properties` records:

```properties
rollback_observed=pass
overlay_reverted=pass
projection_reverted=pass
rollback_source=synthetic
rollback_from_slot=112320102
rollback_to_slot=1000
```
