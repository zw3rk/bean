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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.ForgeTrace;
import com.zw3rk.bean.consensus.LeiosHeaderMode;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The forge-loop trace points for {@code Forge.Loop.ForgeTickedLedgerState} and {@code
 * Forge.Loop.ForgingMempoolSnapshot}: one pair per forge attempt, naming the actual parent tip and
 * the supplied mempool sync point — or neither line when the sync point is unknown.
 */
final class ForgeTickedSnapshotTraceTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final Ratio ONE = Ratio.of(1, 1);
  private static final byte[] NONCE = bytes(4, 32);

  /** Records the ticked/snapshot callbacks with their arguments. */
  private static final class Recording implements ForgeTrace {
    final List<Long> tickedSlots = new ArrayList<>();
    final List<Optional<StoredBlock>> tickedPrevs = new ArrayList<>();
    final List<Long> snapshotSlots = new ArrayList<>();
    final List<ForgeTrace.MempoolSyncPoint> snapshotSyncs = new ArrayList<>();

    @Override
    public void tickedLedgerState(long slot, Optional<StoredBlock> prevTip) {
      tickedSlots.add(slot);
      tickedPrevs.add(prevTip);
    }

    @Override
    public void mempoolSnapshot(
        long slot, Optional<StoredBlock> prevTip, ForgeTrace.MempoolSyncPoint sync) {
      snapshotSlots.add(slot);
      snapshotSyncs.add(sync);
    }
  }

  @Test
  void firstForgeTracesGenesisPrevAndOriginSync(@TempDir Path dir) throws Exception {
    ForgeLoop loop = loop(dir);
    Recording trace = new Recording();
    loop.setForgeTrace(trace);
    byte[] syncHash = bytes(9, 32);
    loop.setMempoolSyncPointSupplier(
        () -> Optional.of(new ForgeTrace.MempoolSyncPoint(syncHash, 41L, 42L)));

    ForgeLoop.Forged forged = loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();

    assertEquals(List.of(100L), trace.tickedSlots);
    assertEquals(1, trace.tickedPrevs.size());
    assertTrue(trace.tickedPrevs.get(0).isEmpty(), "genesis child has no parent tip");
    assertEquals(List.of(100L), trace.snapshotSlots);
    assertEquals(1, trace.snapshotSyncs.size());
    assertArrayEquals(syncHash, trace.snapshotSyncs.get(0).tipHash());
    assertEquals(41L, trace.snapshotSyncs.get(0).tipSlot());
    assertEquals(42L, trace.snapshotSyncs.get(0).judgedSlot());
    assertEquals(0L, forged.blockNo());
  }

  @Test
  void secondForgeTracesTheParentBlock(@TempDir Path dir) throws Exception {
    ForgeLoop loop = loop(dir);
    Recording trace = new Recording();
    loop.setForgeTrace(trace);
    loop.setMempoolSyncPointSupplier(() -> Optional.of(ForgeTrace.MempoolSyncPoint.origin()));

    ForgeLoop.Forged first = loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    ForgeLoop.Forged second = loop.forgeSlot(101, NONCE, ONE, ONE).orElseThrow();

    assertEquals(List.of(100L, 101L), trace.tickedSlots);
    assertEquals(2, trace.tickedPrevs.size());
    assertTrue(trace.tickedPrevs.get(0).isEmpty());
    assertTrue(trace.tickedPrevs.get(1).isPresent(), "second forge names its parent");
    assertArrayEquals(first.hash(), trace.tickedPrevs.get(1).get().hash());
    assertEquals(first.slot(), trace.tickedPrevs.get(1).get().slotNo());
    assertEquals(2, trace.snapshotSlots.size());
    assertEquals(1L, second.blockNo());
  }

  @Test
  void unknownSyncPointSkipsBothTracesButStillForges(@TempDir Path dir) throws Exception {
    ForgeLoop loop = loop(dir);
    Recording trace = new Recording();
    loop.setForgeTrace(trace);
    loop.setMempoolSyncPointSupplier(Optional::empty);

    ForgeLoop.Forged forged = loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();

    assertTrue(trace.tickedSlots.isEmpty(), "no ticked line without a sync point");
    assertTrue(trace.snapshotSlots.isEmpty(), "no snapshot line without a sync point");
    assertEquals(0L, forged.blockNo());
  }

  private static ForgeLoop loop(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    ForgeLoop loop =
        new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, 12, 0);
    loop.setLeiosHeaderMode(LeiosHeaderMode.V2);
    return loop;
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }
}
