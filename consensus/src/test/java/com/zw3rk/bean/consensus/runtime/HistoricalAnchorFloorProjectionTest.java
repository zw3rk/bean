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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The inverse journal includes its exact seed or evicted-frame floor, not only stored frames. */
final class HistoricalAnchorFloorProjectionTest {
  private static final Credential STAKE = Credential.keyHash(filled(28, 1));
  private static final Credential COLD = Credential.keyHash(filled(28, 2));
  private static final LedgerPoint A = point(100, 1);

  @Test
  void seedRemainsProjectableAfterAChildAndAcrossADepthOneFork() {
    Fixture f = new Fixture(1);
    LedgerPoint b = point(200, 2);
    LedgerPoint c = point(200, 3);
    f.fold(b, false, 2);

    f.assertAt(A, 0, true, 1);
    assertFalse(f.ledger.lookup(List.of(STAKE)).isRegistered(STAKE));
    assertEquals(1, f.gov.govState().tabledCount(), "projection leaves the live child intact");
    f.assertUnavailable(point(A.slot(), 99));

    f.ledger.rollbackTo(A);
    f.gov.rollbackTo(A);
    f.fold(c, false, 3);
    f.assertAt(A, 0, true, 1);
    f.assertUnavailable(b);
    f.assertAt(c, 1, false, 3);
  }

  @Test
  void evictionRetainsExactlyTipMinusKAndPinsExpireOnlyBelowThatFloor() {
    Fixture f = new Fixture(2);
    LedgerPoint b = point(200, 2);
    LedgerPoint c = point(300, 3);
    LedgerPoint d = point(400, 4);
    var pinA = f.ledger.historyPinStale(A);
    f.fold(b, false, 2);
    f.fold(c, true, 3);
    f.assertAt(A, 0, true, 1);
    assertFalse(pinA.getAsBoolean(), "all k inverse frames still reach the seed");

    var pinB = f.ledger.historyPinStale(b);
    f.fold(d, false, 4);
    f.assertAt(b, 1, false, 2);
    assertFalse(pinB.getAsBoolean(), "the evicted frame's point is now tip-k");
    f.assertUnavailable(A);
    assertTrue(pinA.getAsBoolean(), "tip-k-1 is outside the journal");
    f.assertUnavailable(point(b.slot(), 99));

    f.ledger.rollbackTo(b);
    f.gov.rollbackTo(b);
    f.assertAt(b, 1, false, 2);
    f.fold(point(300, 9), true, 9);
    f.assertAt(b, 1, false, 2);
    f.assertUnavailable(c);
  }

  private static final class Fixture {
    final LedgerState state = new LedgerState();
    final LedgerStateTracker ledger;
    final GovernanceTracker gov;

    Fixture(int k) {
      state.seedRegisteredStake(List.of(STAKE));
      state.seedStakeDeposits(Map.of(STAKE, 2_000_000L));
      ledger = new LedgerStateTracker(state, EpochSchedule.forNetwork("preview"), 0, 0, 0, k);
      ledger.seedAnchor(A);
      gov = new GovernanceTracker(GovState.EMPTY, VoteDelegationState.EMPTY, k);
      gov.seedCommitteeHotAuthorizations(Map.of(COLD, Optional.of(hot(1))));
      gov.seedAnchor(A);
    }

    void fold(LedgerPoint point, boolean register, int marker) {
      ledger.applyBlock(point, dijkstraBlock(point.slot(), filled(32, marker), stakeBody(register)));
      gov.applyTxBody(governanceBody(marker));
      gov.commitCheckpoint(point);
    }

    void assertAt(LedgerPoint point, int proposals, boolean registered, int hotMarker) {
      assertEquals(proposals, gov.govStateAt(point).orElseThrow().tabledCount());
      assertEquals(
          Map.of(COLD, Optional.of(hot(hotMarker))),
          gov.committeeHotAuthorizationsAt(point).orElseThrow());
      assertEquals(
          registered, ledger.lookupAt(point, List.of(STAKE)).orElseThrow().isRegistered(STAKE));
      assertEquals(
          registered,
          ledger
              .certStateAt(point, List.of(STAKE), List.of())
              .orElseThrow()
              .stakeDeposits()
              .containsKey(STAKE));
      assertFalse(ledger.historyPinStale(point).getAsBoolean());
    }

    void assertUnavailable(LedgerPoint point) {
      assertTrue(gov.govStateAt(point).isEmpty());
      assertTrue(gov.committeeHotAuthorizationsAt(point).isEmpty());
      assertTrue(ledger.lookupAt(point, List.of(STAKE)).isEmpty());
      assertTrue(ledger.certStateAt(point, List.of(STAKE), List.of()).isEmpty());
      assertTrue(ledger.historyPinStale(point).getAsBoolean());
    }
  }

  private static byte[] stakeBody(boolean register) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(register ? 7 : 8)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(filled(28, 1))
        .writeUInt(2_000_000L)
        .toByteArray();
  }

  private static byte[] governanceBody(int marker) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(14)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(filled(28, 2))
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(filled(28, marker))
        .writeUInt(20)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(marker)
        .writeBytes(filled(29, 0xE0))
        .writeArrayHeader(1)
        .writeUInt(6)
        .writeArrayHeader(2)
        .writeBytes(filled(8, 1))
        .writeBytes(filled(32, 2))
        .toByteArray();
  }

  private static Credential hot(int marker) {
    return Credential.keyHash(filled(28, marker));
  }

  private static LedgerPoint point(long slot, int marker) {
    return new LedgerPoint(slot, filled(32, marker));
  }

  private static byte[] filled(int length, int marker) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, (byte) marker);
    return bytes;
  }

  private static byte[] dijkstraBlock(long slot, byte[] issuerVkey, byte[]... txBodies) {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2) // header = [header_body, body_signature]
            .writeArrayHeader(10) // header_body (10-field Praos layout, shared with Conway)
            .writeUInt(1) // 0 block_number
            .writeUInt(slot) // 1 slot
            .writeNull() // 2 prev_hash
            .writeBytes(issuerVkey) // 3 issuer_vkey (issuerPoolId = Blake2b224 of this)
            .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
            .writeArrayHeader(2)
            .writeBytes(filled(64, 0x33)) // 5 vrf_cert = [output, proof]
            .writeBytes(filled(80, 0x44))
            .writeUInt(0) // 6 block_body_size
            .writeBytes(filled(32, 0x00)) // 7 block_body_hash
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x55))
            .writeUInt(0) // 8 operational_cert = [hot_vkey, counter, kes_period, sigma]
            .writeUInt(0)
            .writeBytes(filled(64, 0x66))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0) // 9 protocol_version = [major, minor]
            .writeBytes(filled(448, 0x77)) // body_signature (kes_signature)
            .toByteArray();
    CborWriter txSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (byte[] b : txBodies) {
      txSeg.writeEncoded(b);
    }
    // transaction_witness_sets: one empty witness set per body (b == w, D-BVEC).
    CborWriter witSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      witSeg.writeMapHeader(0);
    }
    byte[] emptyArray = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // Dijkstra cardanoBlock union arm
        .writeArrayHeader(7) // header + six segregated-witness body segments
        .writeEncoded(header)
        .writeEncoded(txSeg.toByteArray()) // 0 transaction_bodies
        .writeEncoded(witSeg.toByteArray()) // 1 transaction_witness_sets
        .writeEncoded(emptyMap) // 2 auxiliary_data_set
        .writeEncoded(emptyArray) // 3 invalid_transactions
        .writeNull() // 4 leios_cert (StrictMaybe = null)
        .writeNull() // 5 peras_cert (StrictMaybe = null)
        .toByteArray();
  }
}
