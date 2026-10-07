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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.sync.SettledCatchUpMetrics;
import com.zw3rk.bean.node.sync.SettledCatchUpStore;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Workstream W4: the stage's checks are the follower's instances (review R3, R7), and the nonce
 * checkpoint is written only when it equals the validating validator's state (plan section 3.4).
 */
final class Regression_fs_w4_settled_catch_up_wiring {

  private static final List<byte[]> EMPTY_BODY =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  /** A bare Conway header whose body hash commits to {@code bodyHash}. */
  private static byte[] conwayHeader(long blockNo, long slot, byte[] prev, byte[] bodyHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeBytes(prev)
        .writeBytes(filled(32, 0x11))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(4)
        .writeBytes(bodyHash)
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  private static byte[] conwayBlock(byte[] header, List<byte[]> segments) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(1 + segments.size())
            .writeEncoded(header);
    for (byte[] seg : segments) {
      w.writeEncoded(seg);
    }
    return w.toByteArray();
  }

  @Test
  void theBodyCheckIsTheFollowersAndRefusesAChangedBody() {
    byte[] header = conwayHeader(17, 1700, filled(32, 0x01), bodyHashOf(EMPTY_BODY));
    byte[] good = conwayBlock(header, EMPTY_BODY);
    // The header stays, the body is replaced: a peer that keeps the announced header.
    List<byte[]> tampered =
        List.of(
            new byte[] {(byte) 0x81, (byte) 0xA0},
            new byte[] {(byte) 0x80},
            new byte[] {(byte) 0xA0},
            new byte[] {(byte) 0x80});
    byte[] changed = conwayBlock(header, tampered);
    var expected = BlockView.decode(good).header();
    SettledCatchUpStore.BodyCheck check =
        SettledCatchUpWiring.bodyCheck(() -> 0L, (view, point) -> {});

    check.verify(good, expected); // the matching block passes
    RuntimeException refused =
        assertThrows(RuntimeException.class, () -> check.verify(changed, expected));
    assertTrue(refused.getMessage().toLowerCase().contains("body hash"), refused.getMessage());
  }

  @Test
  void theLedgerJudgeIsSynchronousAndNeverDropsABatchLargerThanTheMonitorQueue() {
    // R3. The follower's MONITOR queue holds k/4 blocks and drops a larger catch-up chunk. The
    // stage calls the gate's synchronous validate: a batch of 10 against a budget of 2 is judged.
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(
            new BlockValidator(Map.of(), null, -1),
            MultiPeerBranchLedgerGate.Mode.MONITOR,
            false,
            null,
            8);
    assertNotNull(gate);
    assertEquals(2, gate.monitorQueueBlockBudget());
    List<ReorgCoordinator.ForkBlock> batch = new ArrayList<>();
    byte[] prev = filled(32, 0xB0);
    for (int i = 0; i < 10; i++) {
      byte[] raw = SyntheticConwayChain.block(i + 1, 101 + i, prev, 0x30 + i, filled(32, 0xA0), 3);
      byte[] hash = SyntheticConwayChain.hashOf(raw);
      batch.add(
          new ReorgCoordinator.ForkBlock(
              new ChainDb.Block(i + 1, 101 + i, hash, prev, new byte[0], raw),
              new LedgerPoint(101 + i, hash),
              raw));
      prev = hash;
    }
    SettledCatchUpWiring.ledgerJudge(gate).judge(batch);
    assertEquals(1, gate.validatedBranches(), "the whole batch was judged, on this thread");
    assertEquals(0, gate.monitorDropped(), "nothing was dropped");
    gate.close();
  }

  @Test
  void aGateThatIsOffIsNoJudgeAsInTheFollower() {
    assertEquals(null, SettledCatchUpWiring.ledgerJudge(null));
  }

  @Test
  void theLedgerJudgeRefusesWhenTheGateRefuses() {
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(
            new BlockValidator(Map.of(), null, -1),
            MultiPeerBranchLedgerGate.Mode.ENFORCE,
            false,
            null,
            8);
    // A branch the gate cannot decode is unjudgeable, and ENFORCE refuses what it cannot check.
    ReorgCoordinator.ForkBlock undecodable =
        new ReorgCoordinator.ForkBlock(
            new ChainDb.Block(1, 1, filled(32, 1), filled(32, 0), new byte[0], new byte[] {1}),
            new LedgerPoint(1, filled(32, 1)),
            new byte[] {1});
    SettledCatchUpStore.Refusal r =
        assertThrows(
            SettledCatchUpStore.Refusal.class,
            () -> SettledCatchUpWiring.ledgerJudge(gate).judge(List.of(undecodable)));
    assertEquals(SettledCatchUpMetrics.Reason.LEDGER_REFUSED, r.reason());
    gate.close();
  }

  // ── the nonce checkpoint is written only when the validating validator agrees ──

  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  private static Optional<PraosNonceCheckpoint> writeAt(
      ChainDb db,
      byte[] baseHash,
      Path file,
      java.util.function.Predicate<PraosNonceCheckpoint> ok) {
    return TurboResidueNonceCheckpoint.writeAtHandoff(
        db, seed(), 0L, new HashMap<>(), baseHash, Long.MIN_VALUE, TEN_SLOT_EPOCHS, 2L, file, ok);
  }

  private static void fill(ChainDb db, byte[] root) {
    byte[] prev = root;
    long[] slots = {5, 7, 8, 15, 17, 25};
    for (int i = 0; i < slots.length; i++) {
      byte[] ns8 =
          SyntheticConwayChain.ns8Header(i, slots[i], prev, 0x30 + i, filled(32, 0xA0), 7 + i);
      byte[] hash =
          com.zw3rk.bean.network.protocols.chainsync.BlockHeader.decode(ns8).headerHash();
      assertTrue(db.addBlock(new ChainDb.Block(i, slots[i], hash, prev, ns8, new byte[] {1})));
      prev = hash;
    }
    db.awaitSettled();
  }

  @Test
  void theNonceCheckpointIsRefusedWhenTheValidatorsStateDiffers(@TempDir Path dir) {
    byte[] base = filled(32, 0xB0);
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160)) {
      fill(db, base);
      Path file = dir.resolve("praos-nonce");
      Optional<PraosNonceCheckpoint> refused = writeAt(db, base, file, folded -> false);
      assertTrue(
          refused.isEmpty(), "a checkpoint that differs from the validated state is refused");
      assertTrue(Files.notExists(file), "and nothing is written");

      Optional<PraosNonceCheckpoint> written = writeAt(db, base, file, folded -> true);
      assertTrue(written.isPresent());
      assertTrue(Files.exists(file));
    }
  }
}
