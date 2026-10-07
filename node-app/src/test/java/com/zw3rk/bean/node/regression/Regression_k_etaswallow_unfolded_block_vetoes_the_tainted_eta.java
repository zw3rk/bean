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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.FromGenesisEpochNonce;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for <b>K-ETASWALLOW</b> (2026-09-21 full-codebase adversarial review): {@link
 * FromGenesisEpochNonce#applyBlock} caught a fold failure and only logged a WARNING, and skipped an
 * unparsed era silently. The block stayed adopted (UTxO, σ) but its VRF contribution was missing
 * from η forever, and the producer kept forging with that η — the magic-164 producer's η source.
 * The engine's own comment records a prior episode of ~9% unfolded blocks.
 *
 * <p><b>Contract.</b> An unfolded block is a counted <em>hole</em>. A hole in epoch e cannot change
 * η for epochs ≤ e (those froze from earlier blocks), but it taints every η after e, so the engine
 * must refuse to serve those (the producer then skips the slot, as it does for an unknown η) until
 * a refold of the local store heals the hole. It must never throw out of the sink: the sink sits
 * inside the all-or-nothing {@code CompositeBlockSink}, and a deterministic fold failure that
 * rejected the block would wedge adoption on every re-delivery.
 */
final class Regression_k_etaswallow_unfolded_block_vetoes_the_tainted_eta {

  // As FromGenesisEpochNonceTest: epoch = [0,100), ceil(4k/f) = 16 ⇒ epoch-0's candidate freezes
  // at slot >= 84.
  private static final long EPOCH_LENGTH = 100;
  private static final long K = 2;
  private static final double F = 0.5;
  private static final byte[] ETA0 = filled(0xE0);
  private static final byte[] GARBAGE = {(byte) 0xFF, 0x00, 0x13};

  /**
   * (−) A block whose fold throws, in epoch 0, before the freeze. Red before the fix: the engine
   * serves an epoch-1 η that is missing the block's contribution; the producer forges with it and
   * the network rejects every block.
   */
  @Test
  void aFoldFailureVetoesTheEpochsItTaints() {
    FromGenesisEpochNonce live = engine(() -> 90L);
    live.applyBlock(point(10, filled(0x01)), block(10, filled(0x01)));
    assertDoesNotThrow(
        () -> live.applyBlock(new LedgerPoint(30, filled(0xAA)), GARBAGE),
        "a fold failure must never throw out of the sink (adoption must not wedge)");
    live.applyBlock(point(50, filled(0x02)), block(50, filled(0x02)));
    live.applyBlock(point(90, filled(0x03)), block(90, filled(0x03))); // past the epoch-0 freeze

    assertNull(
        live.forEpoch(1),
        "epoch 1's η is missing the slot-30 contribution — it must not be served for forging");
    assertNotNull(
        live.forEpoch(0), "epoch 0's η froze before the hole and is still exact — keep forging");
  }

  /**
   * (−) An unparsed post-Byron era (here Shelley, arm 2) carries a VRF contribution the fold cannot
   * read. It used to be skipped silently; it is a hole like any other.
   */
  @Test
  void anUnparsedShelleyEraBlockIsAHoleNotASilentSkip() {
    FromGenesisEpochNonce live = engine(() -> 90L);
    live.applyBlock(point(10, filled(0x01)), block(10, filled(0x01)));
    live.applyBlock(new LedgerPoint(30, filled(0xAB)), unparsedEra(2));
    live.applyBlock(point(90, filled(0x03)), block(90, filled(0x03)));
    assertNull(live.forEpoch(1), "a skipped Shelley-era block taints the next η");
  }

  /** (+) Byron blocks contribute nothing to the Praos nonce, so skipping them is not a hole. */
  @Test
  void aByronBlockIsNotAHole() {
    FromGenesisEpochNonce live = engine(() -> 90L);
    live.applyBlock(new LedgerPoint(5, filled(0xAC)), unparsedEra(1));
    live.applyBlock(point(10, filled(0x01)), block(10, filled(0x01)));
    live.applyBlock(point(90, filled(0x03)), block(90, filled(0x03)));
    assertNotNull(live.forEpoch(1), "a Byron block leaves η exact");
  }

  /**
   * (+) The hole heals from the store: the block reached the follow sink as bytes that would not
   * fold, but the store holds its good bytes. On the next block the engine refolds the store, the
   * hole closes, and η equals a straight-line fold of the canonical chain.
   */
  @Test
  void aHoleHealsByRefoldingTheStore(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      addStored(db, 0, 10, block(10, filled(0x01)));
      FromGenesisEpochNonce live = engine(() -> db.tip().map(b -> b.slotNo()).orElse(-1L));
      live.rebuild(db);

      addStored(db, 1, 30, block(30, filled(0x05)));
      live.applyBlock(point(30, filled(0x05)), GARBAGE); // the hole
      addStored(db, 2, 90, block(90, filled(0x03)));
      live.applyBlock(point(90, filled(0x03)), block(90, filled(0x03))); // triggers the heal

      byte[] canonical = straightLineEta(db);
      assertNotNull(canonical);
      assertArrayEquals(canonical, live.forEpoch(1), "healed η is the canonical chain's η");
    }
  }

  /**
   * (−) A block in the store that cannot fold (so no refold can heal it) keeps the veto, and the
   * boot rebuild neither throws nor wedges: the node follows, it only declines to forge on η it
   * knows is wrong.
   */
  @Test
  void anUnhealableHoleInTheStoreKeepsTheVetoWithoutFailingBoot(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      addStored(db, 0, 10, block(10, filled(0x01)));
      addStored(db, 1, 30, GARBAGE);
      addStored(db, 2, 90, block(90, filled(0x03)));
      FromGenesisEpochNonce live = engine(() -> db.tip().map(b -> b.slotNo()).orElse(-1L));
      assertDoesNotThrow(() -> live.rebuild(db), "a hole must not fail the boot");
      assertNull(live.forEpoch(1), "an unhealable hole keeps the tainted η vetoed");
      addStored(db, 3, 95, block(95, filled(0x04)));
      assertDoesNotThrow(
          () -> live.applyBlock(point(95, filled(0x04)), block(95, filled(0x04))),
          "the live follow keeps folding past the hole");
      assertNull(live.forEpoch(1), "the hole is still unhealed; the veto stays");
    }
  }

  /** (+) A rollback below the hole removes the block that caused it, and with it the veto. */
  @Test
  void aRollbackBelowTheHoleLiftsTheVeto() {
    FromGenesisEpochNonce live = engine(() -> 90L);
    live.applyBlock(point(10, filled(0x01)), block(10, filled(0x01)));
    live.applyBlock(new LedgerPoint(30, filled(0xAA)), GARBAGE);
    live.rollbackTo(new LedgerPoint(10, Blake2b.hash256(block(10, filled(0x01)))));
    live.applyBlock(point(30, filled(0x05)), block(30, filled(0x05)));
    live.applyBlock(point(90, filled(0x03)), block(90, filled(0x03)));
    assertNotNull(live.forEpoch(1), "the winning branch folded cleanly — η is exact again");
  }

  private static byte[] straightLineEta(ChainDb db) {
    FromGenesisEpochNonce oracle = engine(() -> -1L);
    oracle.rebuild(db);
    return oracle.forEpoch(1);
  }

  private static FromGenesisEpochNonce engine(java.util.function.LongSupplier tip) {
    return new FromGenesisEpochNonce(ETA0, EpochSchedule.fromGenesis(EPOCH_LENGTH), K, F, tip);
  }

  private static LedgerPoint point(long slot, byte[] out) {
    return new LedgerPoint(slot, Blake2b.hash256(block(slot, out)));
  }

  private static void addStored(ChainDb db, long blockNo, long slot, byte[] body) {
    byte[] hash = Blake2b.hash256(body);
    byte[] prev = blockNo == 0 ? new byte[0] : db.tip().orElseThrow().hash();
    db.addBlock(new ChainDb.Block(blockNo, slot, hash, prev, new byte[] {(byte) blockNo}, body));
  }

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

  /** {@code [arm, []]} — a cardanoBlock in an era BlockView recognises but does not parse. */
  private static byte[] unparsedEra(int arm) {
    return new CborWriter().writeArrayHeader(2).writeUInt(arm).writeArrayHeader(0).toByteArray();
  }

  /**
   * A Dijkstra (arm-8) ranking block with a 10-field Praos header carrying the given VRF output.
   */
  private static byte[] block(long slot, byte[] vrfOutput) {
    CborWriter hb =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(0) // 0 block_number
            .writeUInt(slot); // 1 slot
    hb.writeNull(); // 2 prev_hash
    hb.writeBytes(fill(32, 0xC0)) // 3 issuer_vkey
        .writeBytes(fill(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(java.util.Arrays.copyOf(vrfOutput, 64)) // OutputVRF is 64 bytes // 5 vrf_cert = [output(32), proof(80)]
        .writeBytes(fill(80, 0x44))
        .writeUInt(0) // 6 block_body_size
        .writeBytes(fill(32, 0x00)) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(fill(32, 0x55)) // 8 operational_cert
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(fill(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0); // 9 protocol_version
    byte[] header = hb.writeBytes(fill(448, 0x77)).toByteArray();
    byte[] emptyArr = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // Dijkstra cardanoBlock union arm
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
}
