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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.node.FromGenesisEpochNonce;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (#119): a snapshot-less from-genesis producer forged with the genesis <em>neutral</em>
 * nonce (and {@code SeedEpochNonceView} fed the same neutral η to the leadership schedule) because
 * there was no network-nonce source — no {@code HeaderMonitor} without a snapshot. The network's
 * real epoch-N η is the accumulated Praos chain nonce (η₀ evolved each epoch from the blocks' VRF
 * outputs), which is NOT neutral past epoch 0, so bean's forged block VRF proof (over the wrong η)
 * would be REJECTED — the last blocker for ADOPTED production on the magic-164 Leios testnet.
 *
 * <p>The fix is {@link FromGenesisEpochNonce}: fold η₀ + the followed chain into the real epoch
 * nonce. This test pins the failure mode that made the producer's η wrong — the durable UTxO
 * overlay makes the live follow RESUME FROM THE TIP, so an engine fed only the resume tail never
 * folds the historical VRF contributions and the epoch nonce is stuck at the unevolved η₀ (the
 * nonce twin of #117). The boot rebuild ({@link FromGenesisEpochNonce#rebuild}) recovers the real,
 * evolved η.
 */
final class Regression_119_from_genesis_producer_eta_not_network_nonce {

  /** A 64-byte VRF output (OutputVRF is exactly 64 bytes from decoder version 12). */
  private static byte[] vrf64(int b) {
    byte[] a = new byte[64];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }


  private static final long EPOCH_LENGTH = 100;
  private static final long K = 2;
  private static final double F = 0.5; // window = ceil(4k/f) = 16

  private static byte[] eta(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final byte[] ETA0 = eta(0xE0);
  private static final byte[] OUT0 = vrf64(0x01); // epoch-0 block 0 VRF output
  private static final byte[] OUT1 = vrf64(0x02); // epoch-0 block 1 VRF output
  private static final byte[] OUTTAIL = vrf64(0x09); // epoch-1 resume-tail VRF output

  private static byte[] dijkstraBlock(long slot, byte[] vrfOutput) {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(0)
            .writeUInt(slot)
            .writeNull() // prev_hash
            .writeBytes(fill(32, 0xC0))
            .writeBytes(fill(32, 0x22))
            .writeArrayHeader(2)
            .writeBytes(vrfOutput) // vrf_cert = [output, proof]
            .writeBytes(fill(80, 0x44))
            .writeUInt(0)
            .writeBytes(fill(32, 0x00))
            .writeArrayHeader(4)
            .writeBytes(fill(32, 0x55))
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(fill(64, 0x66))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0)
            .writeBytes(fill(448, 0x77))
            .toByteArray();
    byte[] emptyArr = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8)
        .writeArrayHeader(7)
        .writeEncoded(header)
        .writeEncoded(emptyArr)
        .writeEncoded(emptyArr)
        .writeEncoded(emptyMap)
        .writeEncoded(emptyArr)
        .writeNull()
        .writeNull()
        .toByteArray();
  }

  private static void addStored(ChainDb db, long blockNo, long slot, byte[] body) {
    byte[] hash = Blake2b.hash256(body);
    byte[] prev = blockNo == 0 ? new byte[0] : db.tip().orElseThrow().hash();
    db.addBlock(new ChainDb.Block(blockNo, slot, hash, prev, new byte[] {(byte) blockNo}, body));
  }

  private static EpochSchedule epochs() {
    return EpochSchedule.fromGenesis(EPOCH_LENGTH);
  }

  @Test
  void resumingFromTipServesTheWrongEtaUntilTheBootReplayFoldsHistory(@TempDir Path dir) {
    // Chain: blocks 0,1 are epoch-0 history (pre-freeze; they evolve the candidate that seeds epoch
    // 1); block 2 is the epoch-1 resume tail near the tip. The network's epoch-1 η therefore
    // depends
    // on the HISTORICAL blocks 0,1 — exactly what a tip-resuming follow never folds.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      addStored(db, 0, 10, dijkstraBlock(10, OUT0)); // epoch 0, pre-freeze
      addStored(db, 1, 50, dijkstraBlock(50, OUT1)); // epoch 0, pre-freeze
      addStored(db, 2, 130, dijkstraBlock(130, OUTTAIL)); // epoch 1 (the resume tail)

      // The network's real epoch-1 η = (η₀ ⭒ c0) ⭒ c1, with cN = Nonce.fromVrfOutput(OUTN).
      byte[] networkEta1 =
          new Nonce(ETA0)
              .combine(Nonce.fromVrfOutput(OUT0))
              .combine(Nonce.fromVrfOutput(OUT1))
              .value();

      // BUG: an engine that sees only the resume tail (block 2) — the live follow's view when the
      // durable overlay resumes from the tip — ticks to epoch 1 with the candidate still at the
      // UNEVOLVED η₀, so it serves η₀ for epoch 1, not the evolved network nonce. A producer
      // forging
      // with this η builds a block the network rejects.
      FromGenesisEpochNonce resumeOnly = new FromGenesisEpochNonce(ETA0, epochs(), K, F, () -> -1L);
      var b2 = db.atNumber(2).orElseThrow();
      resumeOnly.applyBlock(new LedgerPoint(b2.slotNo(), b2.hash()), b2.body());
      assertEquals(1, resumeOnly.currentEpoch());
      assertArrayEquals(
          ETA0,
          resumeOnly.forEpoch(1),
          "reproduces #119: resuming from the tip leaves epoch-1 η at the unevolved η₀");
      assertFalse(
          Arrays.equals(networkEta1, resumeOnly.forEpoch(1)),
          "the tip-resume η is NOT the network nonce — the forged block would be rejected");

      // FIX: the boot rebuild folds the local chain genesis→tip, recovering the evolved network η.
      FromGenesisEpochNonce fixed =
          new FromGenesisEpochNonce(ETA0, epochs(), K, F, () -> db.tip().get().slotNo());
      assertEquals(3L, fixed.rebuild(db));
      assertEquals(1, fixed.currentEpoch());
      assertArrayEquals(
          networkEta1,
          fixed.forEpoch(1),
          "#119 fixed: the boot rebuild yields the real accumulated Praos chain nonce for epoch 1");
    }
  }
}
