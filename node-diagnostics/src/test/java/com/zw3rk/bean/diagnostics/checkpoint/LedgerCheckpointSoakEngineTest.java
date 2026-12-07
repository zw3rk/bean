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
package com.zw3rk.bean.diagnostics.checkpoint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointSoakEngine.Config;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointSoakEngine.RestoredTrackers;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointSoakEngine.RestoredTrackersFactory;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointSoakEngine.SoakReport;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Plumbing/logic unit tests for {@link LedgerCheckpointSoakEngine} — the reusable core of the #157
 * real-db VERIFY soak — driven against a small <b>in-memory</b> {@link ChainDb} (the same synthetic
 * chain shape as {@code Synthetic157VerifySoakTest}: reg/delegate + a scheduled reap + a dereg,
 * crossing 3 epoch boundaries). These pin the boundary detection, the write→load→validate→restore
 * round-trip, the shadow tail-fold gate, and the report, offline and at unit speed. The harness's
 * production wiring ({@code LedgerCheckpointRealDbSoak}) has NOT been run against a large real db
 * here — that is the operator's job (see the run command in the report).
 */
final class LedgerCheckpointSoakEngineTest {

  private static final int NET = 0;
  private static final long B1 = 86_500L; // epoch 1
  private static final long B2 = 173_000L; // epoch 2
  private static final long B3 = 259_300L; // epoch 3

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");

  /**
   * The core gate: replaying a real-shaped chain through the engine with a CORRECT restore factory
   * (restore σ + re-derive incremental stake from the overlay) crosses all 3 boundaries with
   * byte-exact σ+gov everywhere — 0 divergence.
   */
  @Test
  void correctRestoreAcrossThreeBoundariesIsZeroDivergence(@TempDir Path dir) throws Exception {
    try (Chain chain = buildChain(dir.resolve("chain"))) {
      Stores stores = newStores(dir.resolve("overlay"), chain);
      SoakReport report =
          LedgerCheckpointSoakEngine.run(
              chain.db,
              stores.utxo,
              seededTracker(),
              seededGov(),
              PREVIEW,
              chain.snapshot,
              dir.resolve("work"),
              correctFactory(),
              Config.defaults(),
              quiet());
      stores.close();

      assertEquals(3, report.boundariesCrossed(), "the chain crosses 3 epoch boundaries");
      assertEquals(0, report.totalDivergences(), "a correct re-derivation diverges nowhere");
      assertTrue(report.clean(), "0 divergence");
      assertTrue(report.tipShadowMatch(), "the to-tip shadow lands byte-exact at the tip");
      assertTrue(report.rederiveChecks() >= 3, "the re-derive round-trip ran at every boundary");
      assertTrue(
          report.shadowCrossings() >= 2,
          "the shadow spawned at the first boundary crossed the later two");
      assertTrue(report.blocksFolded() >= 4, "the tail past the snapshot base was folded");
    }
  }

  /**
   * The negative gate: a BROKEN restore factory that skips the incremental-stake re-derivation
   * ({@code forEachLiveOutput}) must be caught. The settled-point encode compare passes (the σ blob
   * omits incremental stake), but a shadow folding across the NEXT boundary bakes the (missing)
   * stake into a wrong frozen mark — so the engine reports a loud DIVERGENCE.
   */
  @Test
  void brokenRederivationIsCaughtAtTheNextBoundaryCrossing(@TempDir Path dir) throws Exception {
    try (Chain chain = buildChain(dir.resolve("chain"))) {
      Stores stores = newStores(dir.resolve("overlay"), chain);
      SoakReport report =
          LedgerCheckpointSoakEngine.run(
              chain.db,
              stores.utxo,
              seededTracker(),
              seededGov(),
              PREVIEW,
              chain.snapshot,
              dir.resolve("work"),
              brokenFactory(), // skips forEachLiveOutput → missing incremental stake
              Config.defaults(),
              quiet());
      stores.close();

      assertEquals(3, report.boundariesCrossed());
      assertFalse(report.clean(), "a missing incremental-stake re-derivation MUST be caught");
      assertTrue(
          report.shadowDivergences() > 0 || !report.tipShadowMatch(),
          "the shadow crossing a later boundary detects the drifted mark");
    }
  }

  /** The report/verdict plumbing: divergence counting + clean() compose. */
  @Test
  void reportAggregatesDivergences() {
    SoakReport clean = new SoakReport(50, 0, 1000, 10, 11, 4096, 3, 3, 0, 4, 0, true, List.of());
    assertTrue(clean.clean());
    assertEquals(0, clean.totalDivergences());

    SoakReport dirty = new SoakReport(50, 0, 1000, 10, 11, 4096, 3, 3, 1, 4, 2, false, List.of());
    assertFalse(dirty.clean());
    assertEquals(1 + 2 + 1, dirty.totalDivergences());
  }

  @Test
  void scanLimitCountsEveryVisitedBlockIncludingThoseAtTheSnapshotBase(@TempDir Path dir)
      throws Exception {
    try (Chain chain = buildChain(dir.resolve("chain"))) {
      Stores stores = newStores(dir.resolve("overlay"), chain);
      try {
        assertThrows(
            IllegalArgumentException.class,
            () ->
                LedgerCheckpointSoakEngine.run(
                    chain.db,
                    stores.utxo,
                    seededTracker(),
                    seededGov(),
                    PREVIEW,
                    chain.snapshot,
                    dir.resolve("work"),
                    correctFactory(),
                    new Config(1, 6, 3, 1, Long.MAX_VALUE),
                    quiet()));
      } finally {
        stores.close();
      }
    }
  }

  @Test
  void immutableByteLimitIsEnforcedDuringTheScan(@TempDir Path dir) throws Exception {
    try (Chain chain = buildChain(dir.resolve("chain"))) {
      Stores stores = newStores(dir.resolve("overlay"), chain);
      try {
        assertThrows(
            IllegalArgumentException.class,
            () ->
                LedgerCheckpointSoakEngine.run(
                    chain.db,
                    stores.utxo,
                    seededTracker(),
                    seededGov(),
                    PREVIEW,
                    chain.snapshot,
                    dir.resolve("work"),
                    correctFactory(),
                    new Config(1, 6, 3, Long.MAX_VALUE, 1),
                    quiet()));
      } finally {
        stores.close();
      }
    }
  }

  /** describeDiff surfaces the byte length + first-diff offset for a loud, actionable log line. */
  @Test
  void describeDiffReportsLengthsAndFirstOffset() {
    String same =
        LedgerCheckpointSoakEngine.describeDiff(new byte[] {1, 2, 3}, new byte[] {1, 2, 3});
    assertEquals("identical", same);
    String diff =
        LedgerCheckpointSoakEngine.describeDiff(new byte[] {1, 2, 3, 4}, new byte[] {1, 2, 9, 4});
    assertTrue(diff.contains("first diff @offset 2"), diff);
    assertTrue(diff.contains("4B"), diff);
  }

  // ── factories ──────────────────────────────────────────────────────────────────────────────────

  /** The production-faithful restore: decode σ, re-derive incremental stake from the overlay. */
  private static RestoredTrackersFactory correctFactory() {
    return (validated, overlay) -> {
      LedgerState ls = new LedgerState();
      ls.restore(LedgerStateCheckpointCodec.decode(validated.checkpoint().sigma()));
      overlay.forEachLiveOutput(ls::seedUtxo); // the incremental-stake re-derivation
      LedgerStateTracker sigma = new LedgerStateTracker(ls, PREVIEW);
      var gc = LedgerCheckpointResume.restoreGovernance(validated);
      GovernanceTracker gov = new GovernanceTracker(gc.gov(), gc.voteDelegation());
      return new RestoredTrackers(sigma, gov);
    };
  }

  /** The bug: restore σ but SKIP the incremental-stake re-derivation (the #149 desync class). */
  private static RestoredTrackersFactory brokenFactory() {
    return (validated, overlay) -> {
      LedgerState ls = new LedgerState();
      ls.restore(LedgerStateCheckpointCodec.decode(validated.checkpoint().sigma()));
      // deliberately NOT calling overlay.forEachLiveOutput — the incremental stake stays empty.
      LedgerStateTracker sigma = new LedgerStateTracker(ls, PREVIEW);
      var gc = LedgerCheckpointResume.restoreGovernance(validated);
      GovernanceTracker gov = new GovernanceTracker(gc.gov(), gc.voteDelegation());
      return new RestoredTrackers(sigma, gov);
    };
  }

  private static PrintStream quiet() {
    return new PrintStream(new ByteArrayOutputStream());
  }

  // ── the synthetic chain (mirrors Synthetic157VerifySoakTest)
  // ─────────────────────────────────────

  private static LedgerStateTracker seededTracker() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    return new LedgerStateTracker(ls, PREVIEW);
  }

  private static GovernanceTracker seededGov() {
    var id = new com.zw3rk.bean.ledger.conway.Governance.GovActionId(fill(32, 0x09), 0);
    var proc =
        new com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure(
            5_000L,
            rewardAcct(fill(28, 0x10)),
            new com.zw3rk.bean.ledger.conway.Governance.GovAction.InfoAction());
    Credential drep = Credential.keyHash(fill(28, 0x50));
    Credential scriptDRep = Credential.scriptHash(fill(28, 0x51));
    // With the expiries of its two DReps: the checkpoint gate resumes only from a state that
    // tracks them. No folded block moves one.
    GovState gov =
        GovState.restore(Map.of(id, proc), Map.of(), Map.of())
            .withDRepActivity(DRepActivity.of(Map.of(drep, 20L, scriptDRep, 20L), 0L));
    VoteDelegationState deleg =
        VoteDelegationState.restore(
            Map.of(Credential.keyHash(fill(28, 0x60)), new DRep.Credentialed(drep)),
            Set.of(drep, scriptDRep));
    return new GovernanceTracker(gov, deleg);
  }

  private static byte[] rewardAcct(byte[] keyHash28) {
    byte[] acct = new byte[29];
    acct[0] = (byte) 0xE0;
    System.arraycopy(keyHash28, 0, acct, 1, 28);
    return acct;
  }

  private record Stores(SnapshotUtxoLsm utxo, AutoCloseable[] toClose) {
    void close() throws Exception {
      for (AutoCloseable c : toClose) {
        c.close();
      }
    }
  }

  private static Stores newStores(Path dir, Chain chain) throws Exception {
    RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            List.of(new RawUtxoStore.Entry(txid(0xAA), 0, conwayTxOut(enterpriseAddr(1), 9_000L)))
                .iterator());
    LsmUtxoStore overlay =
        LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
    SnapshotUtxoLsm utxo =
        new SnapshotUtxoLsm(null, NET, base, overlay, chain.snapshot, 16, 8, null);
    return new Stores(utxo, new AutoCloseable[] {overlay, base});
  }

  private static final class Chain implements AutoCloseable {
    final ChainDb db;
    final LedgerPoint snapshot;

    Chain(ChainDb db, LedgerPoint snapshot) {
      this.db = db;
      this.snapshot = snapshot;
    }

    @Override
    public void close() throws Exception {
      db.close();
    }
  }

  private Chain buildChain(Path dir) throws Exception {
    byte[] pool1 = fill(28, 0xAA);
    byte[] pool2 = fill(28, 0xBB);
    byte[] c1 = fill(28, 0x55);
    byte[] c2 = fill(28, 0x66);

    byte[] b0 =
        conwayBlockWithTxs(
            poolRegBody(pool1, fill(32, 0x01)),
            bodyWithOutput(baseAddress(0x55), 100L),
            delegationBody(c1, pool1),
            poolRegBody(pool2, fill(32, 0x02)),
            bodyWithOutput(baseAddress(0x66), 50L),
            delegationBody(c2, pool2));
    byte[] b1 = conwayBlockWithTxs(poolRetireBody(pool2, 2L));
    byte[] b2 = conwayBlockWithTxs();
    byte[] b3 = conwayBlockWithTxs(deregBody(c1));
    byte[] b4 = conwayBlockWithTxs();
    byte[] b5 = conwayBlockWithTxs();

    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1);
    db.addBlock(new ChainDb.Block(0, 100, hashFor(1), hashFor(0), bareHeader(), b0));
    db.addBlock(new ChainDb.Block(1, 200, hashFor(2), hashFor(1), bareHeader(), b1));
    db.addBlock(new ChainDb.Block(2, B1, hashFor(3), hashFor(2), bareHeader(), b2));
    db.addBlock(new ChainDb.Block(3, B2, hashFor(4), hashFor(3), bareHeader(), b3));
    db.addBlock(new ChainDb.Block(4, B3, hashFor(5), hashFor(4), bareHeader(), b4));
    db.addBlock(new ChainDb.Block(5, B3 + 10, hashFor(6), hashFor(5), bareHeader(), b5));
    db.awaitSettled();
    return new Chain(db, new LedgerPoint(50, hashFor(0)));
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] delegationBody(byte[] staker, byte[] poolId) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(staker)
        .writeBytes(poolId)
        .toByteArray();
  }

  private static byte[] deregBody(byte[] staker) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(staker)
        .toByteArray();
  }

  private static byte[] poolRetireBody(byte[] poolId, long epoch) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(4)
        .writeBytes(poolId)
        .writeUInt(epoch)
        .toByteArray();
  }

  private static byte[] poolRegBody(byte[] poolId, byte[] vrf) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(poolId)
        .writeBytes(vrf)
        .writeUInt(0)
        .writeUInt(170_000_000L)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1)
        .writeBytes(fill(29, 0xE0))
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeNull()
        .toByteArray();
  }

  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static byte[] bodyWithOutput(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(170_000L)
        .toByteArray();
  }

  private static byte[] conwayBlockWithTxs(byte[]... txBodies) {
    CborWriter b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(bareHeader())
            .writeArrayHeader(txBodies.length);
    for (byte[] body : txBodies) {
      b.writeEncoded(body);
    }
    // transaction_witness_sets: one empty witness set per body (b == w, D-BVEC).
    b.writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      b.writeMapHeader(0);
    }
    return b.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

  private static byte[] bareHeader() {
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

  /**
   * AD153: the soak's governance comparison bytes include the snapshot pulser, so a restore that
   * drops it mismatches. (+) identical pulser-bearing trackers agree, (-) a tracker without the
   * pulser differs, (regression) the 2-arg codec bytes (the old blind comparison) do NOT differ.
   */
  @Test
  void ad153_soakGovEncodingSeesTheSnapshotPulser() {
    GovernanceTracker withPulser = new GovernanceTracker();
    GovernanceTracker without = new GovernanceTracker();
    GovernanceTracker alsoWith = new GovernanceTracker();
    Map<com.zw3rk.bean.ledger.conway.Governance.GovActionId, byte[]> raw =
        Map.of(
            new com.zw3rk.bean.ledger.conway.Governance.GovActionId(fill(32, 7), 0),
            new byte[] {1, 2, 3});
    withPulser.seedSnapshotPulser(5, raw);
    alsoWith.seedSnapshotPulser(5, raw);

    assertTrue(
        Arrays.equals(
            LedgerCheckpointSoakEngine.encodeGov(withPulser),
            LedgerCheckpointSoakEngine.encodeGov(alsoWith)));
    assertFalse(
        Arrays.equals(
            LedgerCheckpointSoakEngine.encodeGov(withPulser),
            LedgerCheckpointSoakEngine.encodeGov(without)),
        "a dropped pulser must be visible to the soak comparison");
    assertTrue(
        Arrays.equals(
            com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec.encode(
                withPulser.govState(), withPulser.delegationState()),
            com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec.encode(
                without.govState(), without.delegationState())),
        "the old 2-arg encoding was blind to the pulser");
  }

  private static byte[] enterpriseAddr(int fillByte) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) fillByte);
    return a;
  }

  private static byte[] conwayTxOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] txid(int fillByte) {
    return fill(32, fillByte);
  }

  private static byte[] hashFor(long n) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (n >>> (8 * i));
    }
    return h;
  }
}
