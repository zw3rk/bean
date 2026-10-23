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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (CON2-1, Round 2 audit) — {@link FromGenesisEpochNonce#nextEpochNonce()} returned the
 * unfrozen mid-epoch evolving candidate (or a hole-vetoed η) to the {@code --leadership-ical}
 * emitter ({@code BootServices}, which latches {@code emittedNext} on the first non-null value),
 * while {@link FromGenesisEpochNonce#forEpoch(long)} for {@code cur + 1} correctly refused to serve
 * it until the randomness-stability freeze closed (and vetoed it across an unverified chain gap).
 * The emitter could therefore write the next epoch's {@code .ics} schedule from provisional η and
 * never overwrite it once the real freeze closed.
 *
 * <p>The fix gates {@code nextEpochNonce()} on the same two predicates as {@code forEpoch(cur +
 * 1)}: it returns {@code null} when {@code holeVetoes(currentEpoch + 1)} or the candidate has not
 * frozen yet, matching {@link LiveEpochNonce#nextEpochNonce()}.
 */
final class Regression_CON2_1_next_epoch_nonce_gated {

  private static byte[] vrf64(int b) {
    byte[] a = new byte[64];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  // Small synthetic consensus params so the 4k/f freeze window is hand-checkable.
  private static final long EPOCH_LENGTH = 100; // epoch 0 = [0,100), epoch 1 = [100,200)
  private static final long K = 2; // security param
  private static final double F = 0.5; // active-slot coeff ⇒ window = ceil(4k/f) = 16

  private static final byte[] ETA0 = filled(0xE0); // synthetic η₀ (non-neutral)

  private static byte[] filled(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static EpochSchedule epochs() {
    return EpochSchedule.fromGenesis(EPOCH_LENGTH);
  }

  private static FromGenesisEpochNonce engine() {
    return new FromGenesisEpochNonce(ETA0, epochs(), K, F, () -> -1L);
  }

  /** A Dijkstra (arm-8) ranking block with a 10-field Praos header carrying the given fields. */
  private static byte[] dijkstraBlock(long slot, byte[] prevHashOrNull, byte[] vrfOutput) {
    CborWriter hb =
        new CborWriter()
            .writeArrayHeader(2) // header = [header_body, body_signature]
            .writeArrayHeader(10) // header_body
            .writeUInt(0) // 0 block_number
            .writeUInt(slot); // 1 slot
    if (prevHashOrNull == null) {
      hb.writeNull(); // 2 prev_hash (genesis successor)
    } else {
      hb.writeBytes(prevHashOrNull); // 2 prev_hash
    }
    hb.writeBytes(fill(32, 0xC0)) // 3 issuer_vkey
        .writeBytes(fill(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(vrfOutput) // 5 vrf_cert = [output(32), proof(80)]
        .writeBytes(fill(80, 0x44))
        .writeUInt(0) // 6 block_body_size
        .writeBytes(fill(32, 0x00)) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(fill(32, 0x55)) // 8 operational_cert = [hot, seq, period, sigma]
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(fill(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0); // 9 protocol_version = [major, minor]
    byte[] header = hb.writeBytes(fill(448, 0x77)).toByteArray(); // body_signature (kes)
    byte[] emptyArr = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // Dijkstra cardanoBlock union arm
        .writeArrayHeader(7) // header + six body segments
        .writeEncoded(header)
        .writeEncoded(emptyArr) // 0 transaction_bodies
        .writeEncoded(emptyArr) // 1 transaction_witness_sets
        .writeEncoded(emptyMap) // 2 auxiliary_data_set
        .writeEncoded(emptyArr) // 3 invalid_transactions
        .writeNull() // 4 leios_cert
        .writeNull() // 5 peras_cert
        .toByteArray();
  }

  private static void fold(FromGenesisEpochNonce e, long slot, byte[] prevHash, byte[] vrfOutput) {
    byte[] block = dijkstraBlock(slot, prevHash, vrfOutput);
    e.applyBlock(new LedgerPoint(slot, Blake2b.hash256(block)), block);
  }

  private static Nonce combine(Nonce a, byte[] vrfOutput) {
    return a.combine(Nonce.fromVrfOutput(vrfOutput));
  }

  private final byte[] outA = vrf64(0x01);
  private final byte[] outB = vrf64(0x02);
  private final byte[] outC = vrf64(0x03);
  private final byte[] outD = vrf64(0x04);

  @Test
  void nextEpochNonceIsNullBeforeTheFreeze() {
    // ADVERSARIAL: a single early-epoch block leaves the candidate unfrozen — the emitter must
    // see null (as it does from LiveEpochNonce), not the provisional evolving candidate.
    FromGenesisEpochNonce e = engine();
    fold(e, 10, null, outA); // 10 + 16 < 100 ⇒ pre-freeze
    assertNull(
        e.nextEpochNonce(),
        "unfrozen mid-epoch candidate must not be served to the --leadership-ical emitter");
  }

  @Test
  void nextEpochNonceIsServedOnceFrozen() {
    // POSITIVE CONTROL: past the stability boundary the frozen candidate is the real η —
    // serving it here is exactly what the emitter (and the forEpoch(cur+1) boundary window) needs.
    FromGenesisEpochNonce e = engine();
    fold(e, 10, null, outA); // pre-freeze (10+16 < 100)
    fold(e, 50, null, outB); // pre-freeze (50+16 < 100) ⇒ candidate = (η₀⭒cA)⭒cB
    fold(e, 90, null, outC); // POST-freeze (90+16 >= 100) ⇒ candidate frozen, folds evolving
    Nonce expected = combine(combine(new Nonce(ETA0), outA), outB);
    assertNotNull(e.nextEpochNonce(), "frozen candidate must be served");
    assertArrayEquals(
        expected.value(),
        e.nextEpochNonce(),
        "the served η is the frozen candidate, excluding the post-freeze block");
  }

  private static void addStored(ChainDb db, long blockNo, long slot, byte[] body) {
    byte[] hash = Blake2b.hash256(body);
    byte[] prev = blockNo == 0 ? new byte[0] : db.tip().orElseThrow().hash();
    db.addBlock(new ChainDb.Block(blockNo, slot, hash, prev, new byte[] {(byte) blockNo}, body));
  }

  @Test
  void nextEpochNonceIsVetoedAcrossAHoleEvenWhenFrozen(@TempDir Path dir) {
    // ADVERSARIAL: blocks 10/50 fold pre-freeze and 90 freezes the candidate, but the settled
    // block at slot 95 is refused (missing adopted VRF contribution) — the next-epoch η is
    // vetoed even though the freeze closed, exactly as forEpoch(1) already reports.
    ImmutableDb immutable =
        new ImmutableDb(dir.resolve("immutable"), block -> block.blockNo() != 3);
    try (ChainDb db = new ChainDb(immutable, 1)) {
      // The refused block sits strictly below the tip: with k=1 the newest block stays volatile
      // (unverified by design), so only a settled refusal records a hole on the rebuild walk.
      addStored(db, 0, 10, dijkstraBlock(10, null, outA));
      addStored(db, 1, 50, dijkstraBlock(50, null, outB));
      addStored(db, 2, 90, dijkstraBlock(90, null, outC));
      addStored(db, 3, 95, dijkstraBlock(95, null, outD));
      addStored(db, 4, 110, dijkstraBlock(110, null, outD));
      db.awaitSettled();

      FromGenesisEpochNonce rebuilt =
          new FromGenesisEpochNonce(ETA0, epochs(), K, F, () -> db.tip().orElseThrow().slotNo());
      long folded = rebuilt.rebuild(db);
      assertEquals(
          3L, folded, "blocks 0-2 fold before the refused settled block stops the rebuild");
      assertNull(
          rebuilt.forEpoch(1),
          "epoch 1 η is vetoed when the epoch-0 hole taints it (pre-existing gate)");
      assertNull(
          rebuilt.nextEpochNonce(),
          "hole-vetoed next-epoch η must not be served to the emitter even though frozen");
    }
  }
}
