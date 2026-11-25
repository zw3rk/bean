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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Relay;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * WS87(b) — {@code GetStakeDistribution2} (tag 37): {@code IndividualPoolStake} carries a trailing
 * BLS-key field only at decoder version ≥ 12 (Dijkstra). Primary source: cardano-ledger {@code
 * a8202cd7f3 libs/cardano-ledger-core/src/Cardano/Ledger/State/PoolDistr.hs:89-96}:
 *
 * <pre>
 *   encCBOR (IndividualPoolStake stake stakeCoin vrf blsKey) =
 *     mconcat
 *       [ ifEncodingVersionAtLeast (natVersion @12) (encodeListLen 4) (encodeListLen 3)
 *       , encCBOR stake, encCBOR stakeCoin, encCBOR vrf
 *       , ifEncodingVersionAtLeast (natVersion @12) (encCBOR blsKey) mempty ]
 * </pre>
 *
 * and {@code StrictMaybe}'s own {@code EncCBOR} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:331-333}): {@code
 * SNothing -> encodeListLen 0}, {@code SJust x -> encodeListLen 1 <> encCBOR x}.
 *
 * <p>{@code StakingQueryCodec.encodePoolDistr}/{@code IndividualPoolStake} always wrote 3 elements,
 * with no BLS field at all, regardless of decoder version — a correct Conway encoding (version 9)
 * that becomes the wrong SHAPE once a tip crosses the Dijkstra hard fork.
 */
final class Regression_ws87_stakedistribution2_dijkstra_bls_key {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] h28(int b) {
    byte[] out = new byte[28];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  private static byte[] h32(int b) {
    byte[] out = new byte[32];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  private static byte[] hex(String s) {
    return HEX.parseHex(s.replace(" ", ""));
  }

  /** {@code [bstr96, bstr48]} — the raw BLS key bytes {@code PoolParameters#rawLeiosKey} holds. */
  private static byte[] rawBlsKey() {
    return hex("82 5860" + "c1".repeat(96) + "5830" + "d2".repeat(48));
  }

  @Test
  void conwayStaysThreeFieldsEvenWithABlsKeyOnRecord() {
    var ips =
        new StakingQueryCodec.IndividualPoolStake(
            h28(0x07), 250, h32(0x99), Optional.of(rawBlsKey()));
    byte[] out = StakingQueryCodec.encodePoolDistr(List.of(ips), 1000, false);
    // d93c6546 PoolDistr.hs:89-91 has NO era gate at all (the shape is blsKey-presence only, see
    // Regression_ws101_pooldistr_d93c6546_form — superseded at a8202cd7f3 (version gate, see
    // StakingQueryCodec#encodePoolDistr); bean's dijkstra flag now selects that upstream version:
    // a dijkstra=false caller always gets the 3-field form, even if a BLS key somehow ended up on
    // a pre-Dijkstra pool's record (no real Conway-era pool can register one). Identical to the
    // Conway-only convenience constructor's output.
    var withoutKey = new StakingQueryCodec.IndividualPoolStake(h28(0x07), 250, h32(0x99));
    assertArrayEquals(
        StakingQueryCodec.encodePoolDistr(List.of(withoutKey), 1000),
        out,
        "dijkstra=false must force the 3-field form regardless of a registered BLS key"
            + " (bean's own back-compat gate, WS101)");
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(out));
    r.readArrayHeader(); // [map, total]
    r.readMapHeader();
    r.readByteString(); // pool id
    assertEquals(3, r.readArrayHeader(), "dijkstra=false: 3-element IndividualPoolStake");
  }

  @Test
  void dijkstraWithARegisteredKeyAddsTheWrappedBlsKey() {
    var ips =
        new StakingQueryCodec.IndividualPoolStake(
            h28(0x07), 250, h32(0x99), Optional.of(rawBlsKey()));
    byte[] out = StakingQueryCodec.encodePoolDistr(List.of(ips), 1000, true);
    String pool = "581c" + "07".repeat(28);
    String ratio = "d81e82 01 04"; // 250/1000 reduced to 1/4
    String total = "18fa"; // 250
    String vrf = "5820" + "99".repeat(32);
    // StrictMaybe BlsKey: SJust x = [x] (1-element array around the raw BlsKey bytes, verbatim).
    String bls = "81" + HEX.formatHex(rawBlsKey());
    String activeTotal = "18fa";
    assertArrayEquals(hex("82 a1" + pool + "84" + ratio + total + vrf + bls + activeTotal), out);
  }

  @Test
  void dijkstraWithNoRegisteredKeyIsFourFieldsWithEmptyBls() {
    // r1 (N2C39-1 review): the pinned primary source changed. WS101 asserted d93c6546's
    // presence-only rule (keyless pools 3 fields at every version); cardano-ledger a8202cd7f3
    // PoolDistr.hs:89-96 gates on the encoder version instead — at 12 EVERY row is 4 fields,
    // with SNothing as 80 (StrictMaybe's own EncCBOR). The Dijkstra client decodes with
    // fromEraCBOR @DijkstraEra (version 12), so it expects exactly this form.
    var ips = new StakingQueryCodec.IndividualPoolStake(h28(0x07), 250, h32(0x99));
    byte[] out = StakingQueryCodec.encodePoolDistr(List.of(ips), 1000, true);
    String pool = "581c" + "07".repeat(28);
    String ratio = "d81e82 01 04";
    String total = "18fa";
    String vrf = "5820" + "99".repeat(32);
    String activeTotal = "18fa";
    assertArrayEquals(hex("82 a1" + pool + "84" + ratio + total + vrf + "80" + activeTotal), out);
  }

  // ---- end-to-end through SnapshotNodeQueryState ----------------------------------------------

  private static ChainReader stubReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  /** Pool h28(0x07), registered with a BLS/Leios key, one delegator with active stake 100. */
  private static LedgerState ledgerWithRegisteredBlsKey() {
    LedgerState ls = new LedgerState();
    var params =
        new com.zw3rk.bean.ledger.conway.PoolParameters(
                1_000_000L,
                340L,
                new Ratio(BigInteger.ONE, BigInteger.valueOf(50)),
                Credential.keyHash(h28(0x55)),
                List.of(Credential.keyHash(h28(0xaa))),
                List.of(new Relay.Host("relay.bean", 3001)))
            .withLeiosKey(Optional.of(rawBlsKey()));
    ls.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new StakeDelegationCerts.PoolRegistration(h28(0x07), h32(0x99), params)),
            List.of()));
    ls.seedDelegations(java.util.Map.of(Credential.keyHash(h28(0xaa)), h28(0x07)));
    ls.seedIncrementalStakeByCredential(java.util.Map.of(Credential.keyHash(h28(0xaa)), 90L));
    ls.seedRewards(java.util.Map.of(Credential.keyHash(h28(0xaa)), 10L));
    ls.seedPots(new Pots(0L, 45_000_000_000_000_000L - 1000L, 0L));
    return ls;
  }

  private static SnapshotNodeQueryState queryState(LedgerState ledger) {
    SnapshotNodeQueryState s = new SnapshotNodeQueryState(null, null, stubReader());
    s.bindLedgerState(() -> ledger);
    return s;
  }

  @Test
  void theNoArgOverloadStaysConwayOnlyForBackwardCompatibility() {
    // The pre-WS87 no-arg method must keep answering the 3-field form, unchanged, for any existing
    // caller that has not been updated to pass the era arm.
    byte[] cbor = queryState(ledgerWithRegisteredBlsKey()).stakeDistributionCbor();
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(cbor));
    r.readArrayHeader(); // [map, total]
    r.readMapHeader();
    r.readByteString(); // pool id
    assertEquals(3, r.readArrayHeader(), "no-arg overload: still 3-element IndividualPoolStake");
  }

  @Test
  void theDijkstraOverloadServesTheRegisteredBlsKeyEndToEnd() {
    byte[] cbor = queryState(ledgerWithRegisteredBlsKey()).stakeDistributionCbor(true);
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(cbor));
    r.readArrayHeader(); // [map, total]
    r.readMapHeader();
    r.readByteString(); // pool id
    assertEquals(4, r.readArrayHeader(), "dijkstra=true: 4-element IndividualPoolStake");
    // Field 4 (after pool, ratio-tag-30-pair, totalStake(uint), vrf(b32)) is the wrapped BLS key.
    r.readTag();
    r.readArrayHeader();
    r.readUInt();
    r.readUInt(); // ratio num/den
    r.readUInt(); // totalStake
    r.readByteString(); // vrf
    assertEquals(1, r.readArrayHeader(), "SJust: a 1-element array");
    assertArrayEquals(
        rawBlsKey(), r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
  }

  @Test
  void theDijkstraOverloadNullWhenNoLedgerBound() {
    assertNull(queryState(null).stakeDistributionCbor(true));
  }
}
