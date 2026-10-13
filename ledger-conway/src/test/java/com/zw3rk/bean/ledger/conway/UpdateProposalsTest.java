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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamValue;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamsUpdate;
import com.zw3rk.bean.ledger.conway.UpdateProposals.Update;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Increment T5.4-A: decoding the pre-Conway {@code update} field (tx-body key 6). Vectors are
 * hand-built to the Haskell {@code EncCBOR} encoders (Shelley/Alonzo/Babbage {@code PParams.hs}) —
 * the authoritative integer-key/value-type layout, not the lagging test CDDL: {@code update =
 * [proposed_protocol_parameter_updates, epoch]}, {@code proposed_protocol_parameter_updates = { *
 * genesishash => protocol_param_update }}.
 */
final class UpdateProposalsTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * Wrap a raw {@code protocol_param_update} in a tx body {@code { 6: [ {gk: ppu, ...}, epoch ] }}.
   */
  private static byte[] body(long epoch, byte[][] genesisKeys, byte[][] ppUpdates) {
    CborWriter w = new CborWriter();
    w.writeMapHeader(1).writeUInt(6); // transaction_body = { 6: update }
    w.writeArrayHeader(2); // update = [ proposals, epoch ]
    w.writeMapHeader(genesisKeys.length);
    for (int i = 0; i < genesisKeys.length; i++) {
      w.writeBytes(genesisKeys[i]).writeEncoded(ppUpdates[i]);
    }
    w.writeUInt(epoch);
    return w.toByteArray();
  }

  /** A unit_interval / nonnegative_interval value: {@code #6.30([num, den])}. */
  private static void ratio(CborWriter w, long num, long den) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }

  // ---- positive: a valid two-genesis-key update ---------------------------------------------

  @Test
  void decodesValidUpdateWithTwoGenesisKeysAndEpoch() {
    byte[] gk1 = filled(28, 0xA1);
    byte[] gk2 = filled(28, 0xB2);
    // ppu: { 0: 44 (minFeeA), 9: 3/10 (a0), 14: [8, 0] (protocol_version) }
    CborWriter p = new CborWriter().writeMapHeader(3);
    p.writeUInt(0).writeUInt(44);
    p.writeUInt(9);
    ratio(p, 3, 10);
    p.writeUInt(14).writeArrayHeader(2).writeUInt(8).writeUInt(0);
    byte[] ppu = p.toByteArray();

    byte[] tx = body(191L, new byte[][] {gk1, gk2}, new byte[][] {ppu, ppu});
    Update u = UpdateProposals.fromTxBody(tx).orElseThrow();

    assertEquals(191L, u.targetEpoch());
    assertEquals(2, u.byGenesisKey().size());
    assertTrue(u.byGenesisKey().containsKey(HEX.formatHex(gk1)));
    assertTrue(u.byGenesisKey().containsKey(HEX.formatHex(gk2)));

    ParamsUpdate pu = u.byGenesisKey().get(HEX.formatHex(gk1));
    assertEquals(java.util.Set.of(0, 9, 14), pu.fields().keySet());
    assertEquals(44L, ((ParamValue.Uint) pu.value(0).orElseThrow()).value());
    ParamValue.Rational a0 = (ParamValue.Rational) pu.value(9).orElseThrow();
    assertEquals(Ratio.of(3, 10), a0.ratio());
    ParamValue.ProtocolVersion ver = (ParamValue.ProtocolVersion) pu.value(14).orElseThrow();
    assertEquals(8L, ver.major());
    assertEquals(0L, ver.minor());
  }

  // ---- absent key 6 --------------------------------------------------------------------------

  @Test
  void absentUpdateKeyReturnsEmpty() {
    // A body { 0: [inputs...], 2: fee } with no key 6.
    CborWriter w = new CborWriter().writeMapHeader(2);
    w.writeUInt(0).writeArrayHeader(0); // inputs (empty set)
    w.writeUInt(2).writeUInt(1000000); // fee
    assertTrue(UpdateProposals.fromTxBody(w.toByteArray()).isEmpty());
  }

  @Test
  void emptyProposalsMapDecodesToEmptyUpdate() {
    byte[] tx = body(7L, new byte[][] {}, new byte[][] {});
    Update u = UpdateProposals.fromTxBody(tx).orElseThrow();
    assertTrue(u.isEmpty());
    assertEquals(7L, u.targetEpoch());
  }

  // ---- per-era key sets ----------------------------------------------------------------------

  @Test
  void decodesShelleyShapedUpdateIncludingKey15MinUtxoValue() {
    // Shelley ppu spans keys 0..16; sample 0, 12 (d, unit_interval), 15 (minUTxOValue, coin),
    // 16 (minPoolCost, coin). Key 16 is present in Shelley even though the test CDDL stops at 15.
    CborWriter p = new CborWriter().writeMapHeader(4);
    p.writeUInt(0).writeUInt(44);
    p.writeUInt(12);
    ratio(p, 0, 1); // d = 0
    p.writeUInt(15).writeUInt(1_000_000L); // minUTxOValue
    p.writeUInt(16).writeUInt(340_000_000L); // minPoolCost
    byte[] ppu = p.toByteArray();

    byte[] tx = body(210L, new byte[][] {filled(28, 0x01)}, new byte[][] {ppu});
    ParamsUpdate pu =
        UpdateProposals.fromTxBody(tx).orElseThrow().byGenesisKey().values().iterator().next();

    assertEquals(java.util.Set.of(0, 12, 15, 16), pu.fields().keySet());
    assertEquals(Ratio.of(0, 1), ((ParamValue.Rational) pu.value(12).orElseThrow()).ratio());
    assertEquals(1_000_000L, ((ParamValue.Uint) pu.value(15).orElseThrow()).value());
    assertEquals(340_000_000L, ((ParamValue.Uint) pu.value(16).orElseThrow()).value());
  }

  @Test
  void decodesAlonzoShapedUpdateWithCoinPerWordCostModelsAndExUnits() {
    byte[] nonce = filled(32, 0x7E);
    CborWriter p = new CborWriter().writeMapHeader(6);
    p.writeUInt(13).writeArrayHeader(2).writeUInt(1).writeBytes(nonce); // extra_entropy hash
    p.writeUInt(14).writeArrayHeader(2).writeUInt(7).writeUInt(0); // protocol_version [7,0]
    p.writeUInt(17).writeUInt(34482L); // coinsPerUTxOWord (coin)
    // cost_models = { 0: [1, 2, …, 166] }: below decoder version 9 a PlutusV1 cost model has
    // exactly 166 entries (decodeCostModelLegacy, Plutus/CostModels.hs:319-337 at a8202cd7f3).
    p.writeUInt(18).writeMapHeader(1).writeUInt(0).writeArrayHeader(166);
    for (int i = 1; i <= 166; i++) {
      p.writeInt(i);
    }
    // ex_unit_prices = [ 577/10000, 721/10000000 ]
    p.writeUInt(19).writeArrayHeader(2);
    ratio(p, 577, 10000);
    ratio(p, 721, 10_000_000);
    // max_tx_ex_units = [ 10_000_000 (mem), 10_000_000_000 (steps) ]
    p.writeUInt(20).writeArrayHeader(2).writeUInt(10_000_000L).writeUInt(10_000_000_000L);
    byte[] ppu = p.toByteArray();

    byte[] tx = body(300L, new byte[][] {filled(28, 0x02)}, new byte[][] {ppu});
    ParamsUpdate pu =
        UpdateProposals.fromTxBody(tx).orElseThrow().byGenesisKey().values().iterator().next();

    assertEquals(java.util.Set.of(13, 14, 17, 18, 19, 20), pu.fields().keySet());

    ParamValue.Nonce entropy = (ParamValue.Nonce) pu.value(13).orElseThrow();
    assertTrue(entropy.hash().isPresent());
    assertArrayEquals(nonce, entropy.hash().get());

    ParamValue.ProtocolVersion ver = (ParamValue.ProtocolVersion) pu.value(14).orElseThrow();
    assertEquals(7L, ver.major());

    assertEquals(34482L, ((ParamValue.Uint) pu.value(17).orElseThrow()).value());

    // cost_models / ex_unit_prices / ex_units are kept verbatim (Structured), not modelled.
    assertInstanceOf(ParamValue.Structured.class, pu.value(18).orElseThrow());
    assertInstanceOf(ParamValue.Structured.class, pu.value(19).orElseThrow());
    assertInstanceOf(ParamValue.Structured.class, pu.value(20).orElseThrow());
    // The captured cost_models bytes are a well-formed CBOR sub-item (a 1-entry map).
    byte[] cm = pu.value(18).orElseThrow().raw();
    assertEquals(
        1L,
        new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(cm))
            .readMapHeader());
  }

  @Test
  void decodesNeutralNonce() {
    // extra_entropy = [0] (neutral).
    CborWriter p = new CborWriter().writeMapHeader(1);
    p.writeUInt(13).writeArrayHeader(1).writeUInt(0);
    byte[] tx = body(1L, new byte[][] {filled(28, 0x03)}, new byte[][] {p.toByteArray()});
    ParamsUpdate pu =
        UpdateProposals.fromTxBody(tx).orElseThrow().byGenesisKey().values().iterator().next();
    ParamValue.Nonce n = (ParamValue.Nonce) pu.value(13).orElseThrow();
    assertTrue(n.hash().isEmpty());
  }

  // ---- whole-value (byte-exact) equality for T5.4-C -----------------------------------------

  @Test
  void identicalUpdatesAreByteEqualDifferentValuesAreNot() {
    byte[] canonical = HEX.parseHex("a10019012c"); // { 0: 300 } minFeeA=300
    byte[] other = HEX.parseHex("a100190130"); // { 0: 304 } minFeeA=304

    ParamsUpdate a = UpdateProposals.decodeParamsUpdate(canonical);
    ParamsUpdate b = UpdateProposals.decodeParamsUpdate(canonical.clone());
    ParamsUpdate c = UpdateProposals.decodeParamsUpdate(other);

    assertEquals(a, b); // byte-identical → equal (UPEC quorum groups these together)
    assertEquals(a.hashCode(), b.hashCode());
    assertNotEquals(a, c);
    assertArrayEquals(canonical, a.rawBytes());
  }

  @Test
  void nonCanonicalEncodingIsNotByteEqualEvenThoughValueMatches() {
    // Both encode minFeeA = 500, but with different-width integer encodings. The decoded scalar
    // matches. A stored proposal is its bytes, so the two are distinct updates; the genesis quorum
    // counts them as one value (votedFuturePParams, Shelley/Rules/Ppup.hs:214-227 at a8202cd7f3;
    // defect J7): values() is what it counts by.
    byte[] canonical = HEX.parseHex("a1001901f4"); // 500 as uint16
    byte[] wide = HEX.parseHex("a1001a000001f4"); // 500 as uint32 (non-canonical, lenient decode)

    ParamsUpdate a = UpdateProposals.decodeParamsUpdate(canonical);
    ParamsUpdate b = UpdateProposals.decodeParamsUpdate(wide);

    assertEquals(500L, ((ParamValue.Uint) a.value(0).orElseThrow()).value());
    assertEquals(500L, ((ParamValue.Uint) b.value(0).orElseThrow()).value());
    assertNotEquals(a, b); // byte-exact identity differs
    assertEquals(a.values(), b.values()); // one value for the quorum
    assertEquals(a.values().hashCode(), b.values().hashCode());
  }

  @Test
  void twoGenesisKeysProposingIdenticalUpdateGroupEqual() {
    byte[] ppu = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(44).toByteArray();
    byte[] tx =
        body(
            9L, new byte[][] {filled(28, 0x04), filled(28, 0x05)}, new byte[][] {ppu, ppu.clone()});
    Update u = UpdateProposals.fromTxBody(tx).orElseThrow();
    var it = u.byGenesisKey().values().iterator();
    ParamsUpdate first = it.next();
    ParamsUpdate second = it.next();
    assertEquals(first, second); // the UPEC quorum would count these as one voted value
  }

  // ---- negative: malformed / truncated -------------------------------------------------------

  @Test
  void truncatedUpdateThrows() {
    byte[] ppu = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(44).toByteArray();
    byte[] tx = body(191L, new byte[][] {filled(28, 0x06)}, new byte[][] {ppu});
    // Drop the trailing epoch byte: decoding the update runs off the end of the input.
    byte[] truncated = Arrays.copyOf(tx, tx.length - 1);
    assertThrows(RuntimeException.class, () -> UpdateProposals.fromTxBody(truncated));
  }

  @Test
  void malformedValueTypeThrows() {
    // Key 0 (minFeeA) is a uint; give it an array value instead → the typed decode rejects it.
    CborWriter p = new CborWriter().writeMapHeader(1);
    p.writeUInt(0).writeArrayHeader(2).writeUInt(1).writeUInt(2);
    byte[] tx = body(5L, new byte[][] {filled(28, 0x07)}, new byte[][] {p.toByteArray()});
    assertThrows(RuntimeException.class, () -> UpdateProposals.fromTxBody(tx));
  }

  @Test
  void proposalsMapKeyIsGenesisKeyHashHex() {
    byte[] gk = filled(28, 0xAB);
    byte[] ppu = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(1).toByteArray();
    Update u =
        UpdateProposals.fromTxBody(body(1L, new byte[][] {gk}, new byte[][] {ppu})).orElseThrow();
    assertEquals(HEX.formatHex(gk), u.byGenesisKey().keySet().iterator().next());
  }

  @Test
  void bigCoinValueDecodesAsUint() {
    // A coin near (but below) 2^63 round-trips as a positive long.
    long big = BigInteger.valueOf(2).pow(62).longValueExact();
    byte[] ppu = new CborWriter().writeMapHeader(1).writeUInt(5).writeUInt(big).toByteArray();
    Update u =
        UpdateProposals.fromTxBody(body(1L, new byte[][] {filled(28, 0x08)}, new byte[][] {ppu}))
            .orElseThrow();
    ParamsUpdate pu = u.byGenesisKey().values().iterator().next();
    assertEquals(big, ((ParamValue.Uint) pu.value(5).orElseThrow()).value());
    assertFalse(pu.fields().isEmpty());
  }
}
