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
package com.zw3rk.bean.consensus.peras;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.SnapshotPerasState;
import java.util.HexFormat;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Wave P0 params/state goldens: the upstream 9-element {@code PerasParams} array for both pinned
 * parameter sets (OC {@code defaultPerasParams} 487/1928/800 and the CIP-0140 feasible table
 * 300/780/900 — recorded side by side, never averaged), and the {@code PerasState} 2-element array
 * {@code [resolver, StrictMaybe(round)]}.
 */
final class PerasParamsStateTest {

  private static final HexFormat HEX = HexFormat.of();

  // [487, 1928, 90, 487, 30, 15, [3,4], [1,50], 800]  (margin 2/100 stored reduced)
  private static final String PARAMS_DEFAULT_HEX =
      "891901e7190788185a1901e7181e0f82030482011832190320";
  // [300, 780, 90, 300, 30, 15, [3,4], [1,50], 900]
  private static final String PARAMS_CIP_HEX =
      "8919012c19030c185a19012c181e0f82030482011832190384";

  @Test
  void defaultConsensusParamsMatchOcParamsHs() {
    PerasParams params = PerasParams.DEFAULT_CONSENSUS;
    assertEquals(487, params.ignoranceRounds());
    assertEquals(1928, params.cooldownRounds());
    assertEquals(90, params.blockMinSlots());
    assertEquals(487, params.certMaxRounds());
    assertEquals(30, params.certArrivalThreshold());
    assertEquals(new PerasWeight(15), params.weight());
    assertEquals(PerasRational.of(3, 4), params.quorumWeightThreshold());
    assertEquals(PerasRational.of(1, 50), params.quorumWeightThresholdSafetyMargin());
    assertEquals(800, params.targetCommitteeSize());
    assertEquals(90, params.roundLength());
    assertTrue(params.bootstrapRound().isEmpty());
    assertEquals(PARAMS_DEFAULT_HEX, HEX.formatHex(params.encode()));
    assertEquals(params, PerasParams.decode(HEX.parseHex(PARAMS_DEFAULT_HEX)));
    assertEquals(PerasParams.defaultPerasParams(), params);
  }

  @Test
  void cip0140FeasibleParamsAreTheAlternateVectorNotAnAverage() {
    PerasParams params = PerasParams.CIP_0140_FEASIBLE;
    assertEquals(300, params.ignoranceRounds());
    assertEquals(780, params.cooldownRounds());
    assertEquals(300, params.certMaxRounds());
    assertEquals(900, params.targetCommitteeSize());
    assertEquals(PARAMS_CIP_HEX, HEX.formatHex(params.encode()));
    assertEquals(params, PerasParams.decode(HEX.parseHex(PARAMS_CIP_HEX)));
  }

  @Test
  void paramsWithWrongArityAreRejected() {
    byte[] eight = HEX.parseHex(PARAMS_DEFAULT_HEX);
    eight[0] = (byte) 0x88;
    assertThrows(RuntimeException.class, () -> PerasParams.decode(eight));
    byte[] ten = new CborWriter().writeEncoded(HEX.parseHex(PARAMS_DEFAULT_HEX)).toByteArray();
    ten[0] = (byte) 0x8A;
    assertThrows(RuntimeException.class, () -> PerasParams.decode(ten));
  }

  @Test
  void rationalsAreStoredReducedWithPositiveDenominator() {
    assertEquals(PerasRational.of(1, 50), PerasRational.of(2, 100));
    assertEquals(PerasRational.of(1, 2), PerasRational.of(-1, -2));
    assertEquals(PerasRational.of(-1, 2), PerasRational.of(1, -2));
    assertEquals("820304", HEX.formatHex(PerasRational.of(3, 4).encode()));
    assertEquals(PerasRational.of(3, 4), PerasRational.decode(HEX.parseHex("820304")));
    assertThrows(IllegalArgumentException.class, () -> PerasRational.of(1, 0));
  }

  @Test
  void perasStateDefaultsMatchUpstreamDefaultPerasState() {
    // [[1, null, null], null]: disabled resolver, StrictMaybe SNothing.
    assertEquals("828301f6f6f6", HEX.formatHex(PerasState.DEFAULT.encode()));
    assertEquals(PerasState.DEFAULT, PerasState.decode(HEX.parseHex("828301f6f6f6")));
    assertEquals(PerasState.absent(), PerasState.DEFAULT);
    assertEquals(PerasState.DEFAULT, PerasState.fromSnapshot(SnapshotPerasState.DEFAULT));
  }

  @Test
  void perasStateWithLatestCertRoundRoundTrips() {
    PerasState state = new PerasState(PerasState.DEFAULT_RESOLVER_RAW, OptionalLong.of(42));
    assertEquals("828301f6f6182a", HEX.formatHex(state.encode()));
    assertEquals(state, PerasState.decode(HEX.parseHex("828301f6f6182a")));
    assertEquals(42, state.toSnapshot().latestPerasCertOnChainRound().getAsLong());
  }

  @Test
  void perasStateErrorResolverFormRoundTripsVerbatim() {
    // [0, "epoch context unavailable"] — the resolver's error constructor, kept byte-verbatim.
    byte[] errorResolver =
        new CborWriter().writeArrayHeader(2).writeUInt(0).writeText("epoch context unavailable")
            .toByteArray();
    PerasState state = new PerasState(errorResolver, OptionalLong.empty());
    assertEquals(state, PerasState.decode(state.encode()));
  }

  @Test
  void malformedResolverShapesAreRejected() {
    // Tag 1 with only one epoch item: the upstream (len, tag) discipline refuses it.
    byte[] truncated =
        new CborWriter().writeArrayHeader(3).writeUInt(1).writeNull().toByteArray();
    assertThrows(IllegalArgumentException.class, () -> new PerasState(truncated, OptionalLong.empty()));
    // A bare uint is not a resolver item at all.
    assertThrows(
        IllegalArgumentException.class, () -> new PerasState(new byte[] {0x01}, OptionalLong.empty()));
    // And on the wire, [badResolver, null] fails the StrictMaybe-version decode too.
    byte[] wireTruncated =
        new CborWriter().writeArrayHeader(2).writeEncoded(truncated).writeNull().toByteArray();
    assertThrows(RuntimeException.class, () -> PerasState.decode(wireTruncated));
  }

  @Test
  void boostedBlockOriginAndPointShapes() {
    assertEquals("f6", HEX.formatHex(PerasBoostedBlock.origin().encode()));
    assertEquals(PerasBoostedBlock.origin(), PerasBoostedBlock.decode(HEX.parseHex("f6")));
    byte[] hash = new byte[32];
    java.util.Arrays.fill(hash, (byte) 0xBB);
    PerasBoostedBlock point = PerasBoostedBlock.ofPoint(100, hash);
    assertEquals(point, PerasBoostedBlock.decode(point.encode()));
    assertThrows(IllegalArgumentException.class, () -> PerasBoostedBlock.ofPoint(100, new byte[31]));
    // A 31-byte hash on the wire fails the Bytes32RealPoint length enforcement.
    byte[] shortHash =
        new CborWriter().writeArrayHeader(2).writeUInt(100).writeBytes(new byte[31]).toByteArray();
    assertThrows(RuntimeException.class, () -> PerasBoostedBlock.decode(shortHash));
  }

  @Test
  void roundAndWeightRoundTripAsBareWord64() {
    assertEquals(new PerasRoundNo(7), PerasRoundNo.decode(HEX.parseHex("07")));
    assertEquals("07", HEX.formatHex(new PerasRoundNo(7).encode()));
    assertEquals(new PerasWeight(15), PerasWeight.decode(HEX.parseHex("0f")));
    assertTrue(new PerasRoundNo(8).compareTo(new PerasRoundNo(7)) > 0);
    assertEquals(new PerasWeight(22), new PerasWeight(15).plus(new PerasWeight(7)));
  }
}
