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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The new (non-crypto) machinery of {@link PeerHeaderValidator}: per-candidate nonce evolution,
 * epoch ticking, the opcert-counter rule (CONS-5), undo-log rollback, fast-forward through trusted
 * headers, and the leadership-gating policy. The crypto chain itself is injected (a stub here) and
 * separately covered by {@code HeaderValidatorTest}.
 */
final class PeerHeaderValidatorTest {

  private static final byte[] ISSUER_A = filled(28, 0xA1);
  private static final byte[] ISSUER_B = filled(28, 0xB2);
  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A stub crypto chain: accept/reject by flag, recording the nonce + leadership flag it sees. */
  private static final class StubCrypto implements PeerHeaderValidator.HeaderCrypto {
    boolean accept = true;
    final List<byte[]> noncesSeen = new ArrayList<>();
    final List<Boolean> leadershipSeen = new ArrayList<>();

    @Override
    public boolean verify(
        byte[] rawHeader,
        byte[] epochNonce,
        com.zw3rk.bean.ledger.conway.Ratio sigma,
        boolean checkLeadership) {
      noncesSeen.add(epochNonce);
      leadershipSeen.add(checkLeadership);
      return accept;
    }
  }

  private static BlockHeader header(long slot, byte[] issuer, long opcert, int vrf, int rawSeed) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        slot, // blockNo (irrelevant to the validator)
        slot,
        new byte[0],
        issuer,
        filled(64, vrf),
        1L,
        filled(32, 0x44),
        opcert,
        9L,
        0L,
        new byte[] {(byte) rawSeed, (byte) slot});
  }

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)), // epoch
        new Nonce(filled(32, 0x02)), // evolving
        new Nonce(filled(32, 0x03)), // candidate
        new Nonce(filled(32, 0x04)), // lab
        new Nonce(filled(32, 0x05))); // lastEpochBlock
  }

  private static PeerHeaderValidator validator(
      StubCrypto crypto, long snapshotEpoch, Map<String, PoolDistribution.PoolStake> stake) {
    return new PeerHeaderValidator(
        seed(), 0L, new HashMap<>(), snapshotEpoch, stake, TEN_SLOT_EPOCHS, 2L, crypto, 100);
  }

  @Test
  void admitsValidHeaders() {
    PeerHeaderValidator v = validator(new StubCrypto(), -1L, Map.of());
    assertTrue(v.verify(header(5, ISSUER_A, 0, 0x20, 1)));
    assertTrue(v.verify(header(6, ISSUER_A, 0, 0x20, 2)));
    assertEquals(0L, v.currentEpoch());
  }

  @Test
  void rejectsWhenTheCryptoChainFailsAndLeavesStateUnchanged() {
    StubCrypto crypto = new StubCrypto();
    crypto.accept = false;
    PeerHeaderValidator v = validator(crypto, -1L, Map.of());
    byte[] nonceBefore = v.epochNonce();
    assertFalse(v.verify(header(5, ISSUER_A, 0, 0x20, 1)));
    assertEquals(0L, v.currentEpoch());
    assertArrayEquals(nonceBefore, v.epochNonce(), "a rejected header must not advance the nonce");
  }

  @Test
  void rejectsAnOperationalCertCounterRegression() {
    PeerHeaderValidator v = validator(new StubCrypto(), -1L, Map.of());
    assertTrue(v.verify(header(5, ISSUER_A, 5, 0x20, 1))); // first counter: m=null, ok
    assertTrue(v.verify(header(6, ISSUER_A, 6, 0x20, 2))); // m=5, n=6 ok
    assertFalse(v.verify(header(7, ISSUER_A, 4, 0x20, 3)), "n < m is a replayed KES key");
    assertFalse(v.verify(header(7, ISSUER_A, 8, 0x20, 4)), "n > m+1 skips ahead");
  }

  @Test
  void ticksTheEpochAndRollbackRestoresThePreTickState() {
    PeerHeaderValidator v = validator(new StubCrypto(), -1L, Map.of());
    assertTrue(v.verify(header(5, ISSUER_A, 0, 0x20, 1))); // epoch 0
    byte[] epoch0Nonce = v.epochNonce();
    assertTrue(v.verify(header(15, ISSUER_A, 0, 0x20, 2))); // slot 15 → epoch 1
    assertEquals(1L, v.currentEpoch());

    v.rollbackTo(5); // undo the slot-15 header
    assertEquals(0L, v.currentEpoch(), "the epoch tick was undone");
    assertArrayEquals(epoch0Nonce, v.epochNonce(), "the pre-tick epoch nonce is restored");
  }

  @Test
  void rollbackRestoresTheOpcertBaselineSoAnHonestForkIsNotFalselyRejected() {
    PeerHeaderValidator v = validator(new StubCrypto(), -1L, Map.of());
    v.verify(header(5, ISSUER_A, 5, 0x20, 1)); // baseline 5
    v.verify(header(6, ISSUER_A, 6, 0x20, 2)); // baseline 6
    v.rollbackTo(5); // undo the counter-6 header → baseline back to 5
    // A fork block at the same height with counter 5 is now valid again (5 ≤ 5 ≤ 6).
    assertTrue(v.verify(header(6, ISSUER_A, 5, 0x20, 9)));
  }

  @Test
  void fastForwardAdvancesStateWithoutValidating() {
    StubCrypto crypto = new StubCrypto();
    crypto.accept = false; // even though crypto would reject, fast-forward does not validate
    PeerHeaderValidator v = validator(crypto, -1L, Map.of());
    v.fastForwardThrough(
        List.of(header(5, ISSUER_A, 0, 0x20, 1), header(15, ISSUER_A, 0, 0x20, 2)));
    assertEquals(1L, v.currentEpoch(), "fast-forward evolved through the epoch boundary");
    assertTrue(crypto.noncesSeen.isEmpty(), "fast-forward never calls the crypto chain");
  }

  @Test
  void checksLeadershipOnlyInTheSnapshotEpochForAKnownIssuer() {
    StubCrypto crypto = new StubCrypto();
    Map<String, PoolDistribution.PoolStake> stake =
        Map.of(
            HexFormat.of().formatHex(ISSUER_A),
            new PoolDistribution.PoolStake(ISSUER_A, new byte[32], 1, 100, 1));
    PeerHeaderValidator v = validator(crypto, 0L, stake); // snapshot epoch = 0

    v.verify(header(5, ISSUER_A, 0, 0x20, 1)); // epoch 0, known issuer → leadership checked
    v.verify(header(6, ISSUER_B, 0, 0x20, 2)); // epoch 0, unknown issuer → no leadership
    v.verify(header(15, ISSUER_A, 0, 0x20, 3)); // epoch 1 (≠ snapshot) → no leadership

    assertEquals(List.of(true, false, false), crypto.leadershipSeen);
  }

  @Test
  void passesTheEvolvedEpochNonceToTheCryptoChain() {
    StubCrypto crypto = new StubCrypto();
    PeerHeaderValidator v = validator(crypto, -1L, Map.of());
    v.verify(header(5, ISSUER_A, 0, 0x20, 1)); // epoch 0
    v.verify(header(15, ISSUER_A, 0, 0x20, 2)); // epoch 1 — a different epoch nonce
    assertEquals(2, crypto.noncesSeen.size());
    assertFalse(
        Arrays.equals(crypto.noncesSeen.get(0), crypto.noncesSeen.get(1)),
        "the epoch nonce handed to crypto changes across the boundary");
  }
}
