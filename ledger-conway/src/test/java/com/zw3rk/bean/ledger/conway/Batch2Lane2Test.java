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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Batch2-Lane2: T123 set-tag checks, T124 credential lists, T137 preallocation, T153 rationals. */
final class Batch2Lane2Test {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] badInputsEnvelope(long tagOrNegative, boolean tagged) {
    byte[] txId = filled(32, 0x11);
    CborWriter w = new CborWriter();
    w.writeArrayHeader(1);
    w.writeArrayHeader(2).writeUInt(HardForkApplyTxErrCodec.CONWAY_ERA_INDEX);
    w.writeArrayHeader(1); // failure list, one failure
    w.writeArrayHeader(2).writeUInt(1); // ConwayLedgerPredFailure.ConwayUtxowFailure
    w.writeArrayHeader(2).writeUInt(0); // ConwayUtxowPredFailure.UtxoFailure
    w.writeArrayHeader(2).writeUInt(1); // BadInputsUTxO
    if (tagged) {
      w.writeTag(tagOrNegative);
    }
    w.writeArrayHeader(1).writeArrayHeader(2).writeBytes(txId).writeUInt(7);
    return w.toByteArray();
  }

  @Test
  void wrongSetTagRejectedWhileUntaggedTolerated() {
    byte[] valid = badInputsEnvelope(258, true);
    Optional<ConwayApplyTxErr> decoded = HardForkApplyTxErrCodec.decodeFirst(valid);
    assertTrue(decoded.isPresent(), "tag-258 BadInputs must decode");
    assertInstanceOf(ConwayApplyTxErr.BadInputsUtxo.class, decoded.get());

    byte[] wrong24 = badInputsEnvelope(24, true);
    assertTrue(
        HardForkApplyTxErrCodec.decodeFirst(wrong24).isEmpty(),
        "tag 24 must be rejected as not-258");

    byte[] wrong259 = badInputsEnvelope(259, true);
    assertTrue(
        HardForkApplyTxErrCodec.decodeFirst(wrong259).isEmpty(),
        "tag 259 must be rejected as not-258");

    byte[] untagged = badInputsEnvelope(-1, false);
    Optional<ConwayApplyTxErr> untaggedDecoded = HardForkApplyTxErrCodec.decodeFirst(untagged);
    assertTrue(untaggedDecoded.isPresent(), "untagged set must stay tolerated");
    ConwayApplyTxErr.BadInputsUtxo bad =
        assertInstanceOf(ConwayApplyTxErr.BadInputsUtxo.class, untaggedDecoded.get());
    assertEquals(1, bad.inputs().size());
    assertArrayEquals(filled(32, 0x11), bad.inputs().get(0).txId());
  }

  @Test
  void unelectedCommitteeVotersRoundTripsWith24Credentials() {
    List<ConwayApplyTxErr.Cred> creds = new ArrayList<>();
    for (int i = 0; i < 24; i++) {
      creds.add(new ConwayApplyTxErr.Cred(i % 2, filled(28, i)));
    }
    ConwayApplyTxErr failure = new ConwayApplyTxErr.UnelectedCommitteeVoters(creds);
    byte[] encoded = HardForkApplyTxErrCodec.encode(failure);
    ConwayApplyTxErr decoded = HardForkApplyTxErrCodec.decodeFirst(encoded).orElseThrow();
    ConwayApplyTxErr.UnelectedCommitteeVoters unelected =
        assertInstanceOf(ConwayApplyTxErr.UnelectedCommitteeVoters.class, decoded);
    assertEquals(24, unelected.hotCredentials().size());
  }

  @Test
  void unelectedCommitteeVotersEmptyRejected() {
    ConwayApplyTxErr failure = new ConwayApplyTxErr.UnelectedCommitteeVoters(List.of());
    byte[] encoded = HardForkApplyTxErrCodec.encode(failure);
    assertTrue(
        HardForkApplyTxErrCodec.decodeFirst(encoded).isEmpty(),
        "empty NonEmpty credential list must not decode");
  }

  @Test
  void genesisSlotsHugeCountFailsCleanly() {
    // Array header claiming 2^32-1 entries with no payload: must underflow, never OOM.
    byte[] huge = {(byte) 0x9A, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF};
    assertThrows(RuntimeException.class, () -> GenesisPParams.slots(huge));
  }

  @Test
  void decodeRootsRejectsIndefiniteAndHugeCounts() throws Exception {
    Method m = SnapshotGovStateLoader.class.getDeclaredMethod("decodeRoots", CborReader.class);
    m.setAccessible(true);
    // Indefinite roots: 0x9F must be rejected, not preallocated.
    byte[] indefinite = {(byte) 0x9F, (byte) 0xFF};
    CborReader r1 = new CborReader(MemorySegment.ofArray(indefinite));
    assertThrows(
        RuntimeException.class,
        () -> {
          try {
            m.invoke(null, r1);
          } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause();
          }
        });
    // Huge definite count with no payload: underflow, never OOM.
    byte[] huge = {(byte) 0x9A, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF};
    CborReader r2 = new CborReader(MemorySegment.ofArray(huge));
    assertThrows(
        RuntimeException.class,
        () -> {
          try {
            m.invoke(null, r2);
          } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause();
          }
        });
  }

  private static CborReader poolStakeReader(long denominator) {
    CborWriter w = new CborWriter();
    w.writeBytes(filled(28, 0xAA)); // poolId
    w.writeArrayHeader(3); // [relativeStake, totalStake, vrf]
    w.writeTag(30); // Rational
    w.writeArrayHeader(2); // [numerator, denominator]
    w.writeUInt(1); // numerator
    w.writeUInt(denominator);
    w.writeUInt(1000); // totalStake
    w.writeBytes(filled(32, 0xBB)); // vrf
    byte[] bytes = w.toByteArray();
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  @Test
  void poolStakeZeroDenominatorRejectedAtLoad() throws Exception {
    Method m = SnapshotLoader.class.getDeclaredMethod("readPoolStake", CborReader.class);
    m.setAccessible(true);
    CborReader r = poolStakeReader(0);
    java.lang.reflect.InvocationTargetException e =
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> m.invoke(null, r));
    Throwable cause = e.getCause();
    assertTrue(
        cause instanceof IllegalStateException
            && String.valueOf(cause.getMessage()).contains("zero denominator"),
        "expected zero-denominator rejection, got: " + cause);
  }

  @Test
  void poolStakeNonZeroDenominatorAccepted() throws Exception {
    Method m = SnapshotLoader.class.getDeclaredMethod("readPoolStake", CborReader.class);
    m.setAccessible(true);
    CborReader r = poolStakeReader(3);
    Object stake;
    try {
      stake = m.invoke(null, r);
    } catch (java.lang.reflect.InvocationTargetException e) {
      throw new AssertionError("non-zero denominator must decode", e.getCause());
    }
    PoolDistribution.PoolStake ps = (PoolDistribution.PoolStake) stake;
    assertEquals(3L, ps.stakeDenominator());
  }
}
