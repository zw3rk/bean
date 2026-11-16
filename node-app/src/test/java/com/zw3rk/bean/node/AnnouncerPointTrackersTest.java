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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.sync.SyncTimers;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The applied points the vote-time readiness check reads ({@code
 * LedgerStateTracker#appliedPointLockFree}, {@code GovernanceTracker#lastFoldedPoint}) behind the
 * real composed follow sink: both reach exactly the announcer point after an empty RB, a CertRB
 * (certified closure) and a rollback plus re-apply, and reading them never waits for a fold.
 */
final class AnnouncerPointTrackersTest {

  private static final int NET = 0;

  private static void assertBothAt(
      GovernanceTracker gov, LedgerStateTracker sigma, LedgerPoint expected, String when) {
    assertEquals(Optional.of(expected), gov.lastFoldedPoint(), "governance " + when);
    assertEquals(Optional.of(expected), sigma.appliedPointLockFree(), "sigma " + when);
  }

  @Test
  void bothTrackersReachExactlyTheAnnouncerPoint(@TempDir Path dir) throws Exception {
    LedgerPoint snapshot = point(100);
    try (Utxo utxo = Utxo.open(dir, snapshot)) {
      GovernanceTracker gov = new GovernanceTracker();
      LedgerStateTracker sigma = new LedgerStateTracker();
      BlockSink sink =
          NodeBootstrap.composeFollowSink(
              utxo.lsm, null, gov, null, null, sigma, null, null, null, null, null,
              SyncTimers.OFF);

      sink.applyBlock(point(101), conwayBlock());
      assertBothAt(gov, sigma, point(101), "after an empty RB");

      byte[] closure =
          txBody(
              List.of(new Transaction.Input(fill(32, 0xAA), 0)),
              List.of(txOut(enterpriseAddress(9), 1_000_000)),
              null);
      sink.applyCertifiedBlock(point(102), conwayBlock(), List.of(closure));
      assertBothAt(gov, sigma, point(102), "after a CertRB");

      sink.rollbackTo(point(101));
      assertBothAt(gov, sigma, point(101), "after rolling back one block");
      sink.applyBlock(point(102), conwayBlock());
      assertBothAt(gov, sigma, point(102), "after re-applying the block");
    }
  }

  @Test
  void readingTheAppliedPointsDoesNotWaitForAFoldHoldingTheMonitor() throws Exception {
    GovernanceTracker gov = new GovernanceTracker();
    LedgerStateTracker sigma = new LedgerStateTracker();
    CountDownLatch held = new CountDownLatch(2);
    CountDownLatch release = new CountDownLatch(1);
    Thread holdGov = holder(gov, held, release);
    Thread holdSigma = holder(sigma, held, release);
    holdGov.start();
    holdSigma.start();
    try {
      assertTrue(held.await(5, TimeUnit.SECONDS), "both monitors are held, as during a fold");
      CompletableFuture<Boolean> read =
          CompletableFuture.supplyAsync(
              () -> gov.lastFoldedPoint().isEmpty() && sigma.appliedPointLockFree().isEmpty(),
              task -> Thread.ofVirtual().start(task)); // not the 1-worker common pool of 2 vCPUs
      assertTrue(read.get(2, TimeUnit.SECONDS), "the lock-free reads returned while locked");
    } finally {
      release.countDown();
      holdGov.join();
      holdSigma.join();
    }
  }

  private static Thread holder(Object monitor, CountDownLatch held, CountDownLatch release) {
    return new Thread(
        () -> {
          synchronized (monitor) {
            held.countDown();
            try {
              release.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
        });
  }

  // ── fixtures ────────────────────────────────────────────────────────────────────────────────

  /** A real off-heap UTxO with one funding output, at {@code snapshot}. */
  private record Utxo(SnapshotUtxoLsm lsm, LsmUtxoStore overlay, RawUtxoStore base)
      implements AutoCloseable {
    static Utxo open(Path dir, LedgerPoint snapshot) throws Exception {
      RawUtxoStore base =
          RawUtxoStore.build(
              dir.resolve("base"),
              List.of(
                      new RawUtxoStore.Entry(
                          fill(32, 0xAA), 0, txOut(enterpriseAddress(1), 9_000_000_000L)))
                  .iterator());
      LsmUtxoStore overlay =
          LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
      return new Utxo(
          new SnapshotUtxoLsm(null, NET, base, overlay, snapshot, 16, 8, null), overlay, base);
    }

    @Override
    public void close() throws Exception {
      overlay.close();
      base.close();
    }
  }

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32];
    for (int i = 0; i < 8; i++) {
      hash[i] = (byte) (slot >>> (8 * i));
    }
    return new LedgerPoint(slot, hash);
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] enterpriseAddress(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** transaction_body { 0: inputs, 1: outputs, 2: fee [, 4: [certificate]] }. */
  private static byte[] txBody(List<Transaction.Input> spends, List<byte[]> outs, byte[] cert) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(cert == null ? 3 : 4)
            .writeUInt(0)
            .writeArrayHeader(spends.size());
    for (Transaction.Input s : spends) {
      w.writeArrayHeader(2).writeBytes(s.txId()).writeUInt(s.index());
    }
    w.writeUInt(1).writeArrayHeader(outs.size());
    for (byte[] o : outs) {
      w.writeEncoded(o);
    }
    w.writeUInt(2).writeUInt(0);
    if (cert != null) {
      w.writeUInt(4).writeArrayHeader(1).writeEncoded(cert);
    }
    return w.toByteArray();
  }

  private static byte[] certificateBody(byte[] certificate) {
    return txBody(List.of(), List.of(), certificate);
  }

  /** reg_drep_cert = (16, drep_credential, coin, anchor / nil). */
  private static byte[] registerDRep(int drep) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(16)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(fill(28, drep))
        .writeUInt(1)
        .writeNull()
        .toByteArray();
  }

  /** unreg_drep_cert = (17, drep_credential, coin). */
  private static byte[] unregisterDRep(int drep) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(17)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(fill(28, drep))
        .writeUInt(1)
        .toByteArray();
  }

  /** vote_deleg_cert = (9, stake_credential, drep). */
  private static byte[] voteDelegation(int staker, int drep) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(9)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(fill(28, staker))
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(fill(28, drep))
        .toByteArray();
  }

  /** A Conway block: [7, [header, bodies, witness sets, auxiliary data, invalid]]. */
  private static byte[] conwayBlock(byte[]... txBodies) {
    CborWriter b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header())
            .writeArrayHeader(txBodies.length);
    for (byte[] body : txBodies) {
      b.writeEncoded(body);
    }
    b.writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      b.writeMapHeader(0);
    }
    return b.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

  private static byte[] header() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }
}
