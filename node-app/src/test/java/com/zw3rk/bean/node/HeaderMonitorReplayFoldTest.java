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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The fast-restart replay must fold settled headers into the single-peer Praos monitor — the
 * same tick and contribution the live {@code check} path folds. A boot from a pre-freeze
 * snapshot after the randomness freeze otherwise leaves the candidate at its snapshot value
 * forever: the next epoch nonce η is wrong, the follow VRF-rejects the canonical first block
 * of the next epoch (enforce wedge), and every schedule derived from it is wrong (the round-5
 * Phase-A paradox: bean's {@code --next} disagreed with the adopted chain on every pool).
 *
 * <p>Epochs of 10 slots with a stability window of 2 ⇒ the candidate freezes at slot 8 of each
 * epoch — small numbers so the fold is hand-followable. Every header carries a distinct VRF
 * output, so a double-fold or a skipped freeze is visible in the nonces. The in-test oracle is
 * a direct {@link PraosNonces} fold (tick + contribution), independent of the monitor.
 */
final class HeaderMonitorReplayFoldTest {

  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);
  private static final long WINDOW = 2L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A Conway header [header_body, kes_sig] with the given slot, VRF output byte and prev-hash. */
  private static byte[] header(long slot, int vrfByte, byte[] prevHash) {
    CborWriter body =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(1) // 0 block_number
            .writeUInt(slot); // 1 slot
    if (prevHash == null) {
      body.writeNull(); // 2 prev_hash (genesis successor)
    } else {
      body.writeBytes(prevHash); // 2 prev_hash
    }
    return body
        .writeBytes(filled(32, 0xAB)) // 3 issuer cold vkey
        .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(filled(64, vrfByte & 0xFF))
        .writeBytes(filled(80, 0x44)) // 5 vrf_cert [output, proof]
        .writeUInt(4) // 6 block_body_size
        .writeBytes(filled(32, 0x55)) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x66))
        .writeUInt(0) // 8 operational_cert
        .writeUInt(0)
        .writeBytes(filled(64, 0x77))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0) // 9 [protocol_version]
        .writeBytes(filled(448, 0x88)) // body_signature (KES)
        .toByteArray();
  }

  /** A full Conway block shell around {@code headerBytes} (empty body, for the sink tests). */
  static byte[] blockShell(byte[] headerBytes) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(headerBytes)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeNull()
        .toByteArray();
  }

  /** The bootstrap-snapshot seed: distinct non-neutral nonces, like a real PraosState. */
  private static PraosNonces snapshotSeed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x0E)), // epoch η
        new Nonce(filled(32, 0x02)), // evolving (== candidate: pre-freeze snapshot)
        new Nonce(filled(32, 0x02)), // candidate
        new Nonce(filled(32, 0x04)), // lab
        new Nonce(filled(32, 0x05))); // lastEpochBlock
  }

  private static HeaderMonitor monitor(PraosNonces seed, long snapshotEpoch) {
    return new HeaderMonitor(
        seed,
        snapshotEpoch,
        TEN_SLOT_EPOCHS,
        new PoolDistribution(List.of(), 0),
        Map.of(),
        Ratio.of(1, 20),
        WINDOW,
        129_600,
        62);
  }

  private static BlockHeader decoded(byte[] headerBytes) {
    return BlockHeader.decodeConway(headerBytes);
  }

  @Test
  void replayFoldTracksTheFreezeAndTheBoundaryTick() {
    HeaderMonitor m = monitor(snapshotSeed(), 0);
    // The independent oracle: the same tick + contribution the ledger applies, by hand.
    PraosNonces expected = snapshotSeed();

    // Pre-freeze folds (slots 3..7, freeze at 8): the candidate tracks the evolving value.
    for (long slot = 3; slot <= 7; slot++) {
      byte[] prev = filled(32, (int) slot);
      BlockHeader h = decoded(header(slot, (int) slot, prev));
      m.foldReplayedHeader(h);
      expected =
          expected.applyContribution(
              Nonce.fromVrfOutput(h.vrfOutput()),
              new Nonce(prev),
              slot,
              TEN_SLOT_EPOCHS.firstSlotOf(1),
              WINDOW);
      assertArrayEquals(
          expected.evolving().value(), m.nonces().evolving().value(), "evolving at " + slot);
      assertArrayEquals(
          expected.candidate().value(), m.nonces().candidate().value(), "candidate at " + slot);
      assertArrayEquals(
          expected.evolving().value(),
          m.nonces().candidate().value(),
          "candidate tracks evolving pre-freeze at " + slot);
    }

    // The freeze: slot 8's fold must NOT move the candidate (8 + 2 is not < 10).
    byte[] frozen = m.nonces().candidate().value().clone();
    for (long slot = 8; slot <= 9; slot++) {
      byte[] prev = filled(32, (int) slot);
      BlockHeader h = decoded(header(slot, (int) slot, prev));
      m.foldReplayedHeader(h);
      expected =
          expected.applyContribution(
              Nonce.fromVrfOutput(h.vrfOutput()),
              new Nonce(prev),
              slot,
              TEN_SLOT_EPOCHS.firstSlotOf(1),
              WINDOW);
      assertArrayEquals(expected.evolving().value(), m.nonces().evolving().value());
      assertArrayEquals(
          frozen, m.nonces().candidate().value(), "candidate frozen at slot " + slot);
      assertArrayEquals(expected.candidate().value(), m.nonces().candidate().value());
    }

    // The boundary tick: η₁ = frozenCandidate ⭒ lastEpochBlock, evolving/candidate carry over.
    byte[] prev10 = filled(32, 10);
    m.foldReplayedHeader(decoded(header(10, 10, prev10)));
    expected = expected.tickEpoch();
    expected =
        expected.applyContribution(
            Nonce.fromVrfOutput(decoded(header(10, 10, prev10)).vrfOutput()),
            new Nonce(prev10),
            10,
            TEN_SLOT_EPOCHS.firstSlotOf(2),
            WINDOW);
    assertArrayEquals(expected.epoch().value(), m.nonces().epoch().value(), "η₁ after the tick");
    assertArrayEquals(expected.evolving().value(), m.nonces().evolving().value());
    assertArrayEquals(expected.candidate().value(), m.nonces().candidate().value());
  }

  @Test
  void replayFoldIsIdempotentAndConflictAware() {
    HeaderMonitor m = monitor(snapshotSeed(), 0);
    byte[] prev = filled(32, 0xC1);
    byte[] hdr = header(5, 5, prev);
    m.foldReplayedHeader(decoded(hdr));
    PraosNonces afterFirst = m.nonces();

    // Exact re-delivery (same slot, same header hash) is a no-op — no double-counted VRF
    // contribution (the G1 class, replay-side).
    m.foldReplayedHeader(decoded(hdr));
    assertArrayEquals(afterFirst.evolving().value(), m.nonces().evolving().value());
    assertArrayEquals(afterFirst.candidate().value(), m.nonces().candidate().value());

    // Same slot, different header, no rollback: refuse loudly rather than corrupt η (DEF-3).
    byte[] conflicting = header(5, 6, prev);
    assertNotEquals(
        HexFormat.of().formatHex(decoded(hdr).headerHash()),
        HexFormat.of().formatHex(decoded(conflicting).headerHash()),
        "test needs distinct header hashes at the same slot");
    assertThrows(
        IllegalStateException.class, () -> m.foldReplayedHeader(decoded(conflicting)));

    // An earlier slot is below the fold and skipped.
    m.foldReplayedHeader(decoded(header(4, 4, filled(32, 4))));
    assertArrayEquals(afterFirst.evolving().value(), m.nonces().evolving().value());
  }

  @Test
  void replayFoldAdvancesLabFromThePrevHash() {
    HeaderMonitor m = monitor(snapshotSeed(), 0);
    byte[] prev = filled(32, 0xC1);
    m.foldReplayedHeader(decoded(header(3, 3, prev)));
    assertArrayEquals(
        new Nonce(prev).value(),
        m.nonces().lab().value(),
        "lab is the header's prev-hash, used directly");
  }

}
