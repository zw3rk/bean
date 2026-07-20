---
type: Report
title: N2C query-tip syncProgress RCA — Bound.time is picoseconds, not seconds
date: 2026-07-20
---

# N2C `query tip` syncProgress RCA

**Symptom (live, captured 2026-07-20 from the ZW3RK mainnet producer):** the node is
genuinely at tip — tip slot `192,957,491`, epoch 644, era Conway, tip wall-clock ==
now within seconds — yet `cardano-cli 10.15.1 query tip --mainnet` against bean's N2C
socket reports **`syncProgress 67.72`**. A stock cardano-node at tip reports `~100.00`.

**Root cause (one wrong input, proven numerically below):** bean serves the N2C
`GetInterpreter` era-history with each `EraSummary`'s **`Bound.time` written as a plain
integer of _seconds_**, but the wire type `RelativeTime` is CBOR-encoded as an integer
of **picoseconds** (`Pico` = `Fixed E12`). cardano-cli divides bean's value by `1e12`,
so the mainnet Byron→Shelley boundary time (`89,856,000 s`) is read as `~0.00009 s` —
i.e. **the entire 208-epoch Byron era collapses to zero wall-clock duration**. The tip's
computed wall-clock time therefore omits Byron's `89,856,000 s` and equals only the
Shelley-relative slots (`188,464,691 s`), giving `188.46M / 278.32M ≈ 67.72 %`.

This is **not** the defect the prior fix (`a5a93574c`, "reuse SlotTime for N2C
GetSystemStart, fix Bound.time units") addressed. That commit changed `Bound.time` from
`shelleyFirstSlot*20000` (ms) to `shelleyFirstSlot*20` (s) and fixed the `systemStart`
time-of-day. Both were real but **cosmetic to this symptom**: seconds and milliseconds
_both_ read as `~0` after cardano-cli's `1e12` divide, so both still collapse Byron. The
missing factor is `1e12` (seconds → picoseconds), not `1000` (ms → s).

---

## 1. The exact cardano-cli formula (cited to source)

`cardano-cli query tip` computes `syncProgress` **entirely client-side** from three N2C
LocalStateQuery responses bean serves — `GetSystemStart`, `GetInterpreter` (era history),
`GetChainPoint` (tip).

`cardano-cli/cardano-cli/src/Cardano/CLI/EraBased/Query/Run.hs` (`runQueryTipCmd`,
lines 261-270):

```haskell
systemStart <- getSystemStart (O.mSystemStart localState)
nowSeconds  <- toRelativeTime (SystemStart systemStart) <$> liftIO getCurrentTime   -- now - systemStart
tipTimeResult <- getProgress tipSlotNo (O.eraHistory localState) & ... & fst        -- slot -> wall-clock
let tolerance = RelativeTime (secondsToNominalDiffTime 600)
return $ percentage tolerance tipTimeResult nowSeconds
```

`percentage` (same file, lines 159-183):

```haskell
percentage tolerance a b = printf "%.2f" pc
 where
  t  = floor (nominalDiffTimeToSeconds tolerance)     -- 600
  sa = floor (nominalDiffTimeToSeconds a) + 1         -- tipTime seconds + 1
  sb = floor (nominalDiffTimeToSeconds b) + 1         -- now seconds + 1
  ua = min (sa + t) sb
  pc = fromIntegral ua / fromIntegral ub * 100.0      -- ub = sb
```

`getProgress` (`cardano-api/cardano-api/internal/Cardano/Api/Query.hs:189-193`):

```haskell
getProgress slotNo (EraHistory interpreter) =
  Qry.interpretQuery interpreter (Qry.slotToWallclock slotNo)
```

`slotToWallclock` (`ouroboros-consensus/.../HardFork/History/Qry.hs:628-632`) evaluates,
in the **first era whose guards all hold** (`runQuery`, lines 435-455; try each
`EraSummary` in list order, fall through on any failed guard):

```
tipTime = eraStart.time + (slot - eraStart.slot) * eraSlotLength     -- ERelSlotToTime + ERelToAbsTime
```

with the era-selection guards `slot >= eraStart.slot` (`EAbsToRelSlot`, line 297) and,
for a **bounded** era, `tipTime <= eraEnd.time` (`ERelToAbsTime` `guardEnd`, line 319).
So `syncProgress` depends **entirely** on the `EraSummary` bounds bean serves and the
`systemStart` bean serves — even at tip, wrong bounds ⇒ wrong ratio.

### The unit that breaks it — `Bound.time` is PICOSECONDS

`Bound.time :: RelativeTime` (`ouroboros-consensus/.../HardFork/History/Summary.hs:83`);
each `Bound` field is CBOR-encoded field-by-field (`Serialise Bound`, lines 526-548:
`encode boundTime <> encode boundSlot <> encode boundEpoch`). The `RelativeTime`
instance (`cardano-base/cardano-slotting/src/Cardano/Slotting/Time.hs:79-87`):

```haskell
instance ToCBOR RelativeTime where
  toCBOR = toCBOR . nominalDiffTimeToSeconds . getRelativeTime   -- :: Pico  (Data.Fixed E12)
instance FromCBOR RelativeTime where
  fromCBOR = RelativeTime . secondsToNominalDiffTime <$> fromCBOR
```

and the `Fixed` instance (`cardano-base/cardano-binary/src/Cardano/Binary/ToCBOR.hs:499`):

```haskell
instance Typeable a => ToCBOR (Fixed a) where
  toCBOR (MkFixed i) = toCBOR i        -- the RAW mantissa Integer
```

`nominalDiffTimeToSeconds :: NominalDiffTime -> Pico` (from `Data.Time`); `Pico = Fixed E12`,
so `N` seconds is `MkFixed (N * 10^12)` and the wire integer is **`N` picoseconds**. Note
the contrast with the *other* time field: `EraParams.slotLength :: SlotLength` encodes
`slotLengthToMillisec :: SlotLength -> Integer` — a **plain integer of milliseconds**
(`Time.hs:123-124,154`). So in one `EraSummary`, `Bound.time` is **picoseconds** while
`EraParams.slotLength` is **milliseconds**. bean got `slotLength` right and `Bound.time`
wrong.

For mainnet the Shelley-start `Bound.time` is `89,856,000 s = 8.9856e19 ps`, which is
`> 2^64` — so the correct wire form is a **CBOR bignum** (tag 2), exactly cborg's
`encodeInteger` for `Integer >= 2^64` (bean's `CborWriter.writeInteger`).

---

## 2. What bean serves on mainnet (cited to the dispatcher)

`node-app/.../localclient/LocalStateQueryDispatcher.java`. Magic → schedule via
`EpochSchedule.forMagic(764824073)` = `(byronSlotsPerEpoch 21600, shelleyFirstSlot
4492800, shelleyFirstEpoch 208, shelleyEpochLength 432000)`.

- **`GetSystemStart`** (`systemStart()`): `[year, dayOfYear, picosecondsOfDay]` from
  `SlotTime.forNetwork("mainnet")` = `2017-09-23T21:44:51Z` (correct after `a5a93574c`;
  `1,506,203,091 s`). *Not the bug.*
- **`GetChainPoint`** (`chainPoint()`): `[slot, hash]` at the live tip `192,957,491`.
  *Not the bug.*
- **`GetInterpreter`** (`interpreter()` + `writeEraSummary`): two `EraSummary`s —
  - Byron: start `Bound[time=0, slot=0, epoch=0]`, end `Bound[time=`**`89,856,000`**`,
    slot=4492800, epoch=208]`, `EraParams[epochSize=21600, slotLength=20000, …]`.
  - Shelley+: start `Bound[time=`**`89,856,000`**`, slot=4492800, epoch=208]`, end
    `null`, `EraParams[epochSize=432000, slotLength=1000, …]`.

  `writeEraSummary` writes `Bound.time` with `writeUInt(startTime)` / `writeUInt(end[0])`
  — a **plain integer of seconds**. This is the wrong unit: cardano-cli reads it as
  picoseconds. `boundaryTimeSec = s.shelleyFirstSlot()*20 = 89,856,000` is the correct
  value **in seconds**; it just has to be emitted `× 1e12` as picoseconds.

Everything except `Bound.time` is correct — which is why the live node still reports the
right **epoch (644)**: `slotToEpoch` uses only slot/epoch bounds + `epochSize`, never
`Bound.time`. Only the wall-clock ratio (`syncProgress`) reads `Bound.time`.

---

## 3. Hand-computed reproduction of 67.72 %

Constants: mainnet genesis `ss = 2017-09-23T21:44:51Z = 1,506,203,091 s`; tip slot
`192,957,491`; Byron `4,492,800` slots × `20 s = 89,856,000 s`; Shelley-relative
`192,957,491 − 4,492,800 = 188,464,691 s`. Node at tip ⇒ `now = ss + 89,856,000 +
188,464,691 = ss + 278,320,691 s` (tip wall-clock `2026-07-20T05:03:02Z`).

cardano-cli's `getProgress` in the **Shelley** era (Byron rejected: `tipTime` guard
`3,859,149,820 ≤ Byron.end.time` fails whatever the collapsed end is):

```
tipTime = shelley_rel + (Shelley.start.time read as picoseconds) / 1e12
```

| version of bean | `Bound.time` written | cli reads (s) | tipTime (s) | now (s) | syncProgress |
|---|---|---|---|---|---|
| deployed `2f224d4d5` (ms, midnight ss) | `89,856,000,000` | `0.089856` | `188,464,691.09` | `278,398,982`¹ | **67.70 %** |
| current master `a5a93574c` (s, correct ss) | `89,856,000` | `0.00009` | `188,464,691.00` | `278,320,691` | **67.72 %** |
| **the fix** (picoseconds) | `89,856,000,000,000,000,000` | `89,856,000` | `278,320,691` | `278,320,691` | **100.00 %** |
| offline test (decodes as seconds) | `89,856,000` | `89,856,000`² | `278,320,691` | `278,320,691` | 100.00 % |

¹ deployed also served `systemStart` at midnight (`2017-09-23T00:00:00Z`), `78,291 s`
before genesis, so `now` is larger — a second, smaller error the prior fix removed.
² the offline regression **decodes `Bound.time` with the same `readUInt` "seconds"
convention bean encodes it with**, so the `1e12` error cancels on both sides and it reads
a false `100.00`. This is precisely why the prior fix's offline check said `99.97/100`
while the live value was `67.72`.

**Current master reproduces the live 67.72 % exactly.** (script:
`scratchpad/rca.py`.)

---

## 4. The fix

Serve `Bound.time` in **picoseconds**: `writeEraSummary` writes each `Bound.time` as
`writeInteger(BigInteger.valueOf(seconds) * 1_000_000_000_000)` — a bignum (tag 2) once
the value exceeds `2^64` (mainnet), a uint otherwise (preprod boundary `1,728,000 s =
1.728e18 ps < 2^64`; preview start `0`). The seconds domain value stays
`shelleyFirstSlot × 20` from `EpochSchedule`; only the emitted unit changes. `slotLength`
(ms), `epochSize`, `safeZone`, `genesisWindow` are unchanged (already correct).

**Regression** `Regression_n2c_syncprogress_byron_prefix` is rewritten to decode
`Bound.time` the way cardano-cli actually does — as an integer of **picoseconds** (uint
or tag-2 bignum), ÷ `1e12` → seconds — so it drives bean's real served bytes through the
real formula. It **fails on the seconds-encoding** (reproduces 67.72 %) and **passes on
the picosecond fix** (100.00 %) — the check the prior test could not make because it
mirrored bean's own wrong unit.

---

## 5. Does the wrong era-history affect other N2C answers?

- **Epoch / `slotToEpoch` (`query tip` epoch, slots-in-epoch)** — uses slot/epoch bounds
  + `epochSize` only, never `Bound.time`. Correct before and after (live proof: epoch 644).
- **`GetEraStart` / era boundaries / `slotToWallclock` for other callers (wallets,
  db-sync, `getSlotForRelativeTime`)** — all read `Bound.time`; every one was equally
  wrong (Byron collapsed) and is fixed by the same change. Any tool computing a
  wall-clock from bean's era history — not just `query tip` — now gets Byron's real
  `89,856,000 s`.
- **`GetSystemStart`** — orthogonal (UTCTime picoseconds-of-day); already correct.

No other N2C query keys off `Bound.time`; the single fix corrects all wall-clock readers.
