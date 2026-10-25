/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import java.lang.foreign.MemorySegment;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Applying a ratified governance action to the served Conway {@code PParams} positional array
 * (increment 5/6 ENACT). The array order is the {@code ConwayPParams} record order (cardano-ledger
 * {@code Conway/PParams.hs}); idx 12 is {@code protocolVersion} (not updatable via {@code
 * protocol_param_update}, so its keys skip 12–15). A {@code ParameterChange} overlays the update
 * map onto the array (key≤11 → idx key; key 16–33 → idx key−3); a {@code HardForkInitiation}
 * replaces idx 12.
 */
final class EnactTest {

  /** The skip counter and its once-per-(key, update) memory are static; start each test clean. */
  @BeforeEach
  void freshSkipState() {
    Enact.resetSkipStateForTesting();
  }

  /** A 31-field Conway PParams positional array: idx i = uint i, except idx 12 = [pvMajor, 0]. */
  private static byte[] pparams(int pvMajor) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(pvMajor).writeUInt(0); // protocol_version = [major, minor]
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  /** A protocol_param_update map with the given key→uint-value pairs. */
  private static byte[] update(long... keyValuePairs) {
    CborWriter w = new CborWriter().writeMapHeader(keyValuePairs.length / 2);
    for (int i = 0; i < keyValuePairs.length; i += 2) {
      w.writeUInt(keyValuePairs[i]).writeUInt(keyValuePairs[i + 1]);
    }
    return w.toByteArray();
  }

  private static long uintAt(byte[] pparamsArray, int index) {
    CborReader r = new CborReader(MemorySegment.ofArray(pparamsArray));
    r.readArrayHeader();
    for (int i = 0; i < index; i++) {
      r.skipValue();
    }
    return r.readUInt();
  }

  @Test
  void parameterChangeReplacesMappedPositionsKeepingOthers() {
    // update keys 0 → idx 0, 16 (minPoolCost) → idx 13, 33 (minFeeRefScript) → idx 30.
    byte[] result = Enact.applyParameterChange(pparams(10), update(0, 999, 16, 888, 33, 777));
    assertEquals(999, uintAt(result, 0)); // changed
    assertEquals(888, uintAt(result, 13)); // changed (key 16 → idx 13)
    assertEquals(777, uintAt(result, 30)); // changed (key 33 → idx 30)
    assertEquals(1, uintAt(result, 1)); // untouched
    assertEquals(14, uintAt(result, 14)); // untouched (coinsPerUTxOByte)
    assertEquals(29, uintAt(result, 29)); // untouched
  }

  @Test
  void parameterChangeDoesNotShiftProtocolVersionAtIndex12() {
    // key 11 (tau) → idx 11, key 16 (minPoolCost) → idx 13: idx 12 (protocolVersion) stays put.
    byte[] result = Enact.applyParameterChange(pparams(10), update(11, 500, 16, 600));
    assertEquals(500, uintAt(result, 11));
    assertEquals(600, uintAt(result, 13));
    // idx 12 is still the protocol_version array [10, 0] — unchanged.
    CborReader r = new CborReader(MemorySegment.ofArray(result));
    r.readArrayHeader();
    for (int i = 0; i < 12; i++) {
      r.skipValue();
    }
    r.readArrayHeader(); // protocol_version = [major, minor]
    assertEquals(10, r.readUInt());
    assertEquals(0, r.readUInt());
  }

  @Test
  void emptyUpdateIsByteIdentity() {
    byte[] original = pparams(10);
    assertArrayEquals(original, Enact.applyParameterChange(original, update()));
  }

  @Test
  void hardForkSetsProtocolVersionAtIndex12() {
    byte[] result = Enact.applyHardFork(pparams(10), new ProtocolVersion(11, 0));
    CborReader r = new CborReader(MemorySegment.ofArray(result));
    r.readArrayHeader();
    for (int i = 0; i < 12; i++) {
      r.skipValue();
    }
    r.readArrayHeader(); // protocol_version
    assertEquals(11, r.readUInt()); // major bumped
    assertEquals(0, r.readUInt());
    // every other field is preserved.
    assertEquals(0, uintAt(result, 0));
    assertEquals(30, uintAt(result, 30));
  }

  @Test
  void readsProtocolVersion() {
    assertEquals(10, Enact.protocolVersionOf(pparams(10)).major());
    assertEquals(0, Enact.protocolVersionOf(pparams(10)).minor());
    byte[] forked = Enact.applyHardFork(pparams(10), new ProtocolVersion(11, 0));
    assertEquals(11, Enact.protocolVersionOf(forked).major());
  }

  @Test
  void anUpdateKeyPastTheServedArrayIsSkippedButCounted() {
    // The skip itself is deliberate and stays: a valid key whose index exceeds a SHORTER served
    // array must not reject the whole update (a pre-Conway-length array would otherwise refuse a
    // Conway-era change). What must not happen is that it is silent. Upstream added update keys
    // 38-48 after bean's pinned revision, so a real ParameterChange on one of them, applied
    // against a 31-entry Conway array, is not applied to THAT copy (other components may follow
    // the key from the enacted updates). The counter is how an operator learns that the array was
    // too short, instead of inferring it from the log alone.
    long before = Enact.skippedUpdateKeyCount();
    byte[] base = pparams(9);

    // key 48 -> index 45, well past the 31 entries this array holds.
    byte[] out = Enact.applyParameterChange(base, update(48, 7));

    assertArrayEquals(base, out, "a skipped key must leave the served array byte-identical");
    assertEquals(
        before + 1,
        Enact.skippedUpdateKeyCount(),
        "the dropped enactment must be counted, not silently swallowed");

    // And an in-range key alongside it still applies — the skip is per-entry, not per-update.
    byte[] mixed = Enact.applyParameterChange(base, update(0, 123, 48, 7));
    assertEquals(123, uintAt(mixed, 0), "the in-range half of the update still enacts");
    assertEquals(
        before + 2, Enact.skippedUpdateKeyCount(), "and the out-of-range half is counted again");
  }

  @Test
  void skippedKeyCounterIsExportedAsAPrometheusSeries() {
    // (+) the series carries the live counter, so a dropped enactment is visible on /metrics.
    Enact.applyParameterChange(pparams(9), update(48, 7)); // index 45 past the 31 entries
    String text = Enact.prometheus();
    assertTrue(text.contains("# TYPE bean_enact_skipped_update_keys_total counter\n"), text);
    assertTrue(
        text.contains("\nbean_enact_skipped_update_keys_total " + Enact.skippedUpdateKeyCount()),
        text);
    // (-) an in-range update leaves the exported value where it was.
    String before = Enact.prometheus();
    Enact.applyParameterChange(pparams(9), update(0, 5));
    assertEquals(before, Enact.prometheus());
  }

  @Test
  void updateKeyToArrayIndexMapping() {
    // The 3-key gap (12–15, the non-updatable protocolVersion) shifts later keys down by 3.
    assertEquals(0, Enact.arrayIndexForUpdateKey(0));
    assertEquals(11, Enact.arrayIndexForUpdateKey(11));
    assertEquals(13, Enact.arrayIndexForUpdateKey(16)); // minPoolCost
    assertEquals(14, Enact.arrayIndexForUpdateKey(17)); // coinsPerUTxOByte
    assertEquals(30, Enact.arrayIndexForUpdateKey(33)); // minFeeRefScriptCostPerByte
    assertEquals(-1, Enact.arrayIndexForUpdateKey(12)); // no update key 12–15
    // The window now runs to 48, not 33: Dijkstra adds the ref-script fee tiers (34–37), max
    // pledge leverage (38) and min pool margin (39), and cardano-ledger#6002 adds the nine Leios
    // parameters (40–48). Key 34 is a real updatable parameter and no longer out of range; 49 is
    // the first that is. See DijkstraLeiosPParamKeysTest for the full table.
    assertEquals(31, Enact.arrayIndexForUpdateKey(34)); // maxRefScriptSizePerBlock
    assertEquals(45, Enact.arrayIndexForUpdateKey(48)); // maxRefScriptSizePerEndorserBlock
    assertEquals(-1, Enact.arrayIndexForUpdateKey(49)); // out of range
  }

  // --- pre-Conway (T5.4-B) protocol_param_update overlay ---------------------------------------
  //
  // The pre-Conway (Shelley..Babbage) protocol_param_update map keys (cardano-ledger CDDL) differ
  // from Conway's: pre-Conway has an updatable protocolVersion at key 14 and the removed d /
  // extraEntropy / minUTxOValue keys (12, 13, 15). The survey §1 → bean Conway array map:
  //   key 0..11 → idx 0..11 · key 14 (protocolVersion) → idx 12 · key 16..24 → idx (key-3)
  //   key 12 (d) → d-sink (no array idx) · keys 13, 15 → dropped (not served fields).

  /** A raw CBOR uint — the value of a present pre-Conway update field. */
  private static byte[] cbor(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }

  /** A raw CBOR {@code [major, minor]} — a pre-Conway update key-14 protocol_version value. */
  private static byte[] protoVer(long major, long minor) {
    return new CborWriter().writeArrayHeader(2).writeUInt(major).writeUInt(minor).toByteArray();
  }

  @Test
  void preConwayUpdateKeyToArrayIndexMapping() {
    // shelley scalars land verbatim.
    assertEquals(0, Enact.arrayIndexForPreConwayUpdateKey(0));
    assertEquals(9, Enact.arrayIndexForPreConwayUpdateKey(9));
    assertEquals(11, Enact.arrayIndexForPreConwayUpdateKey(11));
    // protocolVersion is updatable pre-Conway (key 14 → idx 12) — NEW vs the Conway map.
    assertEquals(12, Enact.arrayIndexForPreConwayUpdateKey(14));
    // 16..24 shift down by 3 — identical to the Conway map for those keys.
    assertEquals(13, Enact.arrayIndexForPreConwayUpdateKey(16)); // minPoolCost
    assertEquals(14, Enact.arrayIndexForPreConwayUpdateKey(17)); // coinsPerUTxO
    assertEquals(15, Enact.arrayIndexForPreConwayUpdateKey(18)); // costModels
    assertEquals(16, Enact.arrayIndexForPreConwayUpdateKey(19)); // prices
    assertEquals(17, Enact.arrayIndexForPreConwayUpdateKey(20)); // maxTxExUnits
    assertEquals(18, Enact.arrayIndexForPreConwayUpdateKey(21)); // maxBlockExUnits
    assertEquals(19, Enact.arrayIndexForPreConwayUpdateKey(22)); // maxValueSize
    assertEquals(20, Enact.arrayIndexForPreConwayUpdateKey(23)); // collateralPct
    assertEquals(21, Enact.arrayIndexForPreConwayUpdateKey(24)); // maxCollateralInputs
    // dropped keys (no served field): d (12), extraEntropy (13), minUTxOValue (15).
    assertEquals(-1, Enact.arrayIndexForPreConwayUpdateKey(12));
    assertEquals(-1, Enact.arrayIndexForPreConwayUpdateKey(13));
    assertEquals(-1, Enact.arrayIndexForPreConwayUpdateKey(15));
    // out of range.
    assertEquals(-1, Enact.arrayIndexForPreConwayUpdateKey(25));
    assertEquals(-1, Enact.arrayIndexForPreConwayUpdateKey(-1));
  }

  @Test
  void preConwayUpdateLandsEachKeyAtItsIndex() {
    // key0→idx0, key9→idx9, key14(protoVer)→idx12, key16→idx13, key24→idx21.
    Map<Integer, byte[]> up = new LinkedHashMap<>();
    up.put(0, cbor(999));
    up.put(9, cbor(888));
    up.put(14, protoVer(11, 0));
    up.put(16, cbor(777));
    up.put(24, cbor(555));
    Enact.PreConwayUpdateResult result = Enact.applyPreConwayUpdate(pparams(10), up);
    byte[] out = result.pparamsArray();
    assertEquals(999, uintAt(out, 0)); // key 0
    assertEquals(888, uintAt(out, 9)); // key 9
    assertEquals(777, uintAt(out, 13)); // key 16 → minPoolCost
    assertEquals(555, uintAt(out, 21)); // key 24 → maxCollateralInputs
    // key 14 (protocolVersion) replaced idx 12 with [11, 0] — NEW vs Conway (no key 14 there).
    CborReader r = new CborReader(MemorySegment.ofArray(out));
    r.readArrayHeader();
    for (int i = 0; i < 12; i++) {
      r.skipValue();
    }
    r.readArrayHeader(); // protocol_version = [major, minor]
    assertEquals(11, r.readUInt());
    assertEquals(0, r.readUInt());
    // untouched fields keep their original bytes.
    assertEquals(1, uintAt(out, 1));
    assertEquals(30, uintAt(out, 30));
    // no d in this update → empty d-sink.
    assertTrue(result.decentralisationParam().isEmpty());
  }

  @Test
  void preConwayUpdateDropsUnservedKeysAndSurfacesDToSink() {
    byte[] dValue = cbor(42); // stand-in raw CBOR d value bytes
    Map<Integer, byte[]> up = new LinkedHashMap<>();
    up.put(12, dValue); // d → d-sink, never the array
    up.put(13, cbor(7)); // extraEntropy → dropped
    up.put(15, cbor(1_000_000)); // minUTxOValue → dropped
    byte[] original = pparams(10);
    Enact.PreConwayUpdateResult result = Enact.applyPreConwayUpdate(original, up);
    // none of the three keys is a served field → the array is byte-identical.
    assertArrayEquals(original, result.pparamsArray());
    // d (key 12) surfaces verbatim so the pre-Conway accounting fold can apply it by epoch.
    assertTrue(result.decentralisationParam().isPresent());
    assertArrayEquals(dValue, result.decentralisationParam().get());
  }

  @Test
  void preConwayUpdateSurfacesDAlongsideArrayChanges() {
    byte[] dValue = protoVer(1, 2); // any raw CBOR bytes
    Map<Integer, byte[]> up = new LinkedHashMap<>();
    up.put(0, cbor(123)); // an array change
    up.put(12, dValue); // and d, surfaced to the sink in the same overlay
    Enact.PreConwayUpdateResult result = Enact.applyPreConwayUpdate(pparams(10), up);
    assertEquals(123, uintAt(result.pparamsArray(), 0));
    assertEquals(1, uintAt(result.pparamsArray(), 1)); // untouched
    assertTrue(result.decentralisationParam().isPresent());
    assertArrayEquals(dValue, result.decentralisationParam().get());
  }

  @Test
  void preConwayEmptyUpdateIsByteIdentityWithEmptyDSink() {
    byte[] original = pparams(10);
    Enact.PreConwayUpdateResult result = Enact.applyPreConwayUpdate(original, Map.of());
    assertArrayEquals(original, result.pparamsArray());
    assertTrue(result.decentralisationParam().isEmpty());
  }

  @Test
  void preConwayUpdateIgnoresKeysBeyondArrayLength() {
    // A short 5-field array: key 16 (idx 13) exceeds it → silently dropped (matches Conway guard).
    byte[] shortArray =
        new CborWriter()
            .writeArrayHeader(5)
            .writeUInt(0)
            .writeUInt(1)
            .writeUInt(2)
            .writeUInt(3)
            .writeUInt(4)
            .toByteArray();
    Map<Integer, byte[]> up = new LinkedHashMap<>();
    up.put(16, cbor(999)); // idx 13 — out of the 5-field array
    up.put(0, cbor(500)); // idx 0 — in range
    Enact.PreConwayUpdateResult result = Enact.applyPreConwayUpdate(shortArray, up);
    assertEquals(500, uintAt(result.pparamsArray(), 0));
    // still 5 fields, no growth, no exception.
    CborReader r = new CborReader(MemorySegment.ofArray(result.pparamsArray()));
    assertEquals(5, r.readArrayHeader());
  }

  @Test
  void preConwayResultDefensivelyCopiesInputs() {
    byte[] arr = pparams(10);
    byte[] d = cbor(9);
    Enact.PreConwayUpdateResult result = new Enact.PreConwayUpdateResult(arr, Optional.of(d));
    arr[6] ^= 0xFF; // mutate the caller's arrays after construction
    d[0] ^= 0xFF;
    // the record kept its own copy (compact-constructor clone).
    assertEquals(6, uintAt(result.pparamsArray(), 6));
    assertEquals(
        9, new CborReader(MemorySegment.ofArray(result.decentralisationParam().get())).readUInt());
  }

  // --- pre-Conway update overlay onto a pre-Conway-SHAPE array (T5.4-F) --------------------------
  //
  // applyPreConwayUpdateInShape overlays a pre-Conway update onto the era's OWN shape (18/25/23),
  // not
  // Conway's 30/31-slot layout: keys 0..11 verbatim, key 14 → the inline major/minor group (two
  // slots), key 16/17/18..24 → the shape's slot, d → the d-sink, keys 13/15 dropped.

  /** A synthetic pre-Conway-shape array where slot i = uint i, except the pv group = [major, 0]. */
  private static byte[] preConwayShape(int slots, int pvMajorSlot, long pvMajor) {
    CborWriter w = new CborWriter().writeArrayHeader(slots);
    for (int i = 0; i < slots; i++) {
      if (i == pvMajorSlot) {
        w.writeUInt(pvMajor); // protocolVersion group: major
      } else if (i == pvMajorSlot + 1) {
        w.writeUInt(0); // protocolVersion group: minor
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  @Test
  void shapeOverlayShelleyKeysLandAtShelleySlots() {
    // Shelley 18-slot: key 0→0, key 11→11, key 14(protoVer)→14&15 group, key 16(minPoolCost)→17.
    byte[] shelley = preConwayShape(18, 14, 2);
    Map<Integer, byte[]> up = new LinkedHashMap<>();
    up.put(0, cbor(900));
    up.put(11, cbor(911));
    up.put(14, protoVer(3, 0)); // bump into Allegra shape's version
    up.put(16, cbor(940)); // minPoolCost → Shelley slot 17
    Enact.PreConwayUpdateResult result = Enact.applyPreConwayUpdateInShape(shelley, up);
    byte[] out = result.pparamsArray();
    assertEquals(900, uintAt(out, 0));
    assertEquals(911, uintAt(out, 11));
    assertEquals(3, uintAt(out, 14)); // pv major → slot 14 (inline group, NOT nested)
    assertEquals(0, uintAt(out, 15)); // pv minor → slot 15
    assertEquals(940, uintAt(out, 17)); // minPoolCost → Shelley slot 17
    assertEquals(16, uintAt(out, 16)); // minUTxOValue (slot 16) untouched
    assertTrue(result.decentralisationParam().isEmpty());
  }

  @Test
  void shapeOverlayAlonzoKeepsCoinsPerUtxoAtSlot17PerWord() {
    // Alonzo 25-slot: key 17 (coinsPerUTxOWord) → slot 17 (per-word, no ÷8 here); key 24 → slot 24.
    byte[] alonzo = preConwayShape(25, 14, 5);
    Map<Integer, byte[]> up = new LinkedHashMap<>();
    up.put(17, cbor(34482)); // coinsPerUTxOWord, per-word
    up.put(24, cbor(999)); // maxCollateralInputs → slot 24
    up.put(12, cbor(0)); // d → sink, not the array
    Enact.PreConwayUpdateResult result = Enact.applyPreConwayUpdateInShape(alonzo, up);
    byte[] out = result.pparamsArray();
    assertEquals(34482, uintAt(out, 17)); // per-word, unchanged by the overlay
    assertEquals(999, uintAt(out, 24));
    assertTrue(result.decentralisationParam().isPresent()); // d routed to the sink
  }

  @Test
  void shapeOverlayBabbageShiftsFieldsDownTwoAndPvAtSlot12() {
    // Babbage 23-slot (no d / extraEntropy): pv group at 12&13; key 16→14, key 17→15, key 24→22.
    byte[] babbage = preConwayShape(23, 12, 7);
    Map<Integer, byte[]> up = new LinkedHashMap<>();
    up.put(14, protoVer(9, 0)); // pv bump toward Conway → slots 12&13
    up.put(16, cbor(500)); // minPoolCost → Babbage slot 14
    up.put(17, cbor(4310)); // coinsPerUTxOByte → Babbage slot 15
    up.put(24, cbor(3)); // maxCollateralInputs → Babbage slot 22
    Enact.PreConwayUpdateResult result = Enact.applyPreConwayUpdateInShape(babbage, up);
    byte[] out = result.pparamsArray();
    assertEquals(9, uintAt(out, 12)); // pv major → slot 12
    assertEquals(0, uintAt(out, 13)); // pv minor → slot 13
    assertEquals(500, uintAt(out, 14));
    assertEquals(4310, uintAt(out, 15));
    assertEquals(3, uintAt(out, 22));
  }

  @Test
  void shapeOverlayEmptyUpdateIsByteIdentity() {
    byte[] alonzo = preConwayShape(25, 14, 5);
    Enact.PreConwayUpdateResult result = Enact.applyPreConwayUpdateInShape(alonzo, Map.of());
    assertArrayEquals(alonzo, result.pparamsArray());
    assertTrue(result.decentralisationParam().isEmpty());
  }

  @Test
  void shapeOverlayRejectsANonPreConwayShape() {
    // A Conway 31-slot array is NOT a pre-Conway shape — must use applyPreConwayUpdate instead.
    byte[] conway = pparams(10);
    assertThrows(
        IllegalArgumentException.class,
        () -> Enact.applyPreConwayUpdateInShape(conway, Map.of(0, cbor(1))));
  }

  @org.junit.jupiter.api.Test
  void ar411bUnknownUpdateKeyIsRejectedNotSilentlyDropped() {
    byte[] base = ConwayProtocolParams.pparams();
    // A protocol_param_update naming key 99 — no updatable parameter maps to it.
    byte[] update = new CborWriter().writeMapHeader(1).writeUInt(99).writeUInt(7).toByteArray();
    assertThrows(
        IllegalArgumentException.class,
        () -> Enact.applyParameterChange(base, update),
        "an unknown/non-updatable key must be rejected (upstream fails the proposal decode)");
    // A valid key (0 = minFeeA) still applies.
    byte[] ok = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(123).toByteArray();
    byte[] applied = Enact.applyParameterChange(base, ok);
    assertTrue(applied.length > 0, "a valid ParameterChange applies");
  }
}
