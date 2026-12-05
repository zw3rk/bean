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

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyncTimers;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * S3 (fold-l0): the real tracker stack the {@link TrackerLiveLedger} tests fold. A from-genesis
 * stack — empty ledger state, empty governance, an unfed-becoming-fed header monitor and a
 * multi-fork UTxO sink over an off-heap LSM — composed through the production {@link
 * NodeBootstrap#composeFollowSink} order (UTxO, governance, ledger state, then the {@link
 * TipPublisher} last) behind one {@link AdoptionSinkCoordinator}.
 *
 * <p>Blocks are synthetic but real-shaped: empty Conway blocks whose header commits to the empty
 * body ({@link BlockFixtures}), one per kit slot at real slot {@code kitSlot + 1}. The header is
 * folded through {@link HeaderMonitor#foldReplayedHeader} (the validation-free replay seam,
 * mirroring the header-before-body order) before the body reaches the composite, so the
 * point-keyed header history covers every applied point. The header's block number is the
 * constant {@link BlockFixtures} writes; what the tests pin is that the number is plumbed, not
 * its value.
 *
 * <p>Typed priors stay off (the default posture: PastPointWiring disables them before following,
 * and {@code retainedPoints} goes empty with them — the adapter gates on the journal instead):
 * views work through the first-touch priors. Nothing here is production wiring; production
 * builds its stack in the boot stages.
 *
 * <p>{@link Stack#openSeeded} additionally seeds the genesis accounting (pots, empty snapshots
 * at epoch 0, reward params — the LedgerAccountingGenesisSeed shape), so a block at the next
 * epoch's first slot ticks the boundary the way a from-genesis boot does.
 */
final class TrackerLiveLedgerFixtures {

  private TrackerLiveLedgerFixtures() {}

  /** Kit slot {@code s} lives at real slot {@code s + 1}; kit slot 0 is the seed. */
  static long realSlot(long kitSlot) {
    return kitSlot + 1;
  }

  static byte[] headerBytes(long kitSlot) {
    return BlockFixtures.conwayHeader(
        realSlot(kitSlot), 4, BlockFixtures.bodyHashOf(BlockFixtures.EMPTY_BODY));
  }

  static byte[] rawBlock(long kitSlot) {
    return BlockFixtures.conwayBlock(headerBytes(kitSlot), BlockFixtures.EMPTY_BODY);
  }

  /** The chain point of kit slot {@code s}: its real slot with its header hash. */
  static LedgerPoint pointAt(long kitSlot) {
    return new LedgerPoint(realSlot(kitSlot), Blake2b.hash256(headerBytes(kitSlot)));
  }

  /** Fold the header (header-before-body order), then hand the composite the raw block. */
  static PreDecodedBlock blockAt(Stack stack, long kitSlot) {
    stack.monitor.foldReplayedHeader(BlockHeader.decodeConway(headerBytes(kitSlot)));
    return PreDecodedBlock.reDecode(pointAt(kitSlot), rawBlock(kitSlot), List.of());
  }

  /** A synthetic empty block at an absolute slot (for the epoch-boundary test). */
  static LedgerPoint boundaryPoint(long slot) {
    byte[] header = BlockFixtures.conwayHeader(slot, 4, BlockFixtures.bodyHashOf(BlockFixtures.EMPTY_BODY));
    return new LedgerPoint(slot, Blake2b.hash256(header));
  }

  /** Fold the header, then hand the composite the raw block at an absolute slot. */
  static PreDecodedBlock boundaryBlockAt(Stack stack, long slot) {
    byte[] header = BlockFixtures.conwayHeader(slot, 4, BlockFixtures.bodyHashOf(BlockFixtures.EMPTY_BODY));
    byte[] raw = BlockFixtures.conwayBlock(header, BlockFixtures.EMPTY_BODY);
    stack.monitor.foldReplayedHeader(BlockHeader.decodeConway(header));
    return PreDecodedBlock.reDecode(boundaryPoint(slot), raw, List.of());
  }

  /** The live stack, the composite behind the ordering lock, and the adapter over it. */
  record Stack(
      RawUtxoStore base,
      LsmUtxoStore overlay,
      SnapshotUtxoLsm lsm,
      MultiForkUtxoSink sink,
      LedgerStateTracker tracker,
      GovernanceTracker governance,
      HeaderMonitor monitor,
      EpochSchedule epochs,
      TipPublisher publisher,
      AdoptionSinkCoordinator ordering,
      TrackerLiveLedger ledger,
      BlockSink composite)
      implements AutoCloseable {

    static Stack open(Path dir, int k) {
      return open(dir, k, null, true);
    }

    /**
     * As {@link #open}, but with typed priors left on (the LocalStateQuery-serving posture), so
     * a test can pin that the adapter's journal gate names exactly the priors-gated list.
     */
    static Stack openWithPriors(Path dir, int k) {
      return open(dir, k, null, false);
    }

  /** As {@link #open}, but with the genesis accounting seeded (epoch 0, boundary ticks live). */
  static Stack openSeeded(Path dir, int k) {
    return open(
        dir,
        k,
        ledger -> {
          ledger.seedPots(new Pots(0L, 14_999_999_099_000_000L, 0L));
          var empty = new StakeSnapshot(Map.of(), Map.of());
          ledger.seedSnapshots(empty, empty, empty, 0L);
          ledger.seedRewardParams(
              new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 150));
        },
        true);
  }

  private static Stack open(
      Path dir, int k, java.util.function.Consumer<LedgerState> seed, boolean priorsOff) {
    try {
        RawUtxoStore base =
            RawUtxoStore.build(dir.resolve("base"), List.<RawUtxoStore.Entry>of().iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
        SnapshotUtxoLsm lsm =
            new SnapshotUtxoLsm(null, 0, base, overlay, LedgerPoint.GENESIS, 16, 8, null);
        MultiForkUtxo forks = new MultiForkUtxo(lsm.settledBacking(), "main");
        MultiForkUtxoSink sink =
            new MultiForkUtxoSink(forks, "main", lsm, LedgerPoint.GENESIS, k, 1000, null);
        EpochSchedule epochs = EpochSchedule.forNetwork("preview");
        LedgerState ledgerState = new LedgerState();
        if (seed != null) {
          seed.accept(ledgerState);
        }
        LedgerStateTracker tracker =
            new LedgerStateTracker(ledgerState, epochs, 0, 0, 0, k);
        if (priorsOff) {
          // The default node posture (PastPointWiring): typed priors off, so the journal carries
          // untyped frames and the adapter's journal-based gates are what the tests exercise.
          tracker.disableTypedPriors();
        }
        GovernanceTracker governance = new GovernanceTracker();
        HeaderMonitor monitor =
            new HeaderMonitor(
                new PraosNonces(
                    Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL),
                0,
                epochs,
                new PoolDistribution(List.of(), 0),
                Map.of(),
                Ratio.of(1, 20),
                // The header history keeps window·f/4 checkpoints against the journal's k.
                // Production runs exactly k (the window is ⌈4k/f⌉, so window·f/4 = k): equal
                // bounds, which inverts under header-ahead-of-apply folds plus a preempted
                // reader between the retention gate and the point-keyed lookup (diagnosed as
                // capture point=90/applied=133 with the point already unretained). The
                // fixture uses 4k — the production SHAPE with margin — so the concurrent kit
                // run exercises the adapter instead of that scheduling race; the
                // outran-retention guard in the capture is what structurally covers the
                // exactly-k production edge for atTip (S4 owns the real readers there).
                k * 320,
                129_600,
                62,
                (raw, nonce, sigma, coeff, kesPeriods, maxEvolutions, checkLeadership, vrfKey)
                    -> true);
        AdoptionSinkCoordinator[] orderingRef = new AdoptionSinkCoordinator[1];
        TipPublisher publisher =
            new TipPublisher(
                tracker,
                monitor,
                monitor::enactedProtocolMajor,
                () -> orderingRef[0] != null && orderingRef[0].isOrderingHeldByCurrentThread(),
                LedgerPoint.GENESIS);
        BlockSink composite =
            NodeBootstrap.composeFollowSink(
                lsm,
                sink,
                governance,
                null,
                null,
                tracker,
                null,
                null,
                null,
                null,
                null,
                SyncTimers.OFF,
                publisher);
        AdoptionSinkCoordinator ordering = new AdoptionSinkCoordinator(composite);
        orderingRef[0] = ordering;
        TrackerLiveLedger ledger =
            new TrackerLiveLedger(
                tracker, governance, monitor, sink, ordering, publisher::tip);
        Stack stack =
            new Stack(
                base, overlay, lsm, sink, tracker, governance, monitor, epochs, publisher,
                ordering, ledger, composite);
        // The seed: kit slot 0, through the same header-then-body path as every later block.
        ordering.applyDecoded(blockAt(stack, 0));
        return stack;
      } catch (Exception e) {
        throw new AssertionError("fixture stack failed to open", e);
      }
    }

    @Override
    public void close() throws Exception {
      overlay.close();
      base.close();
    }
  }
}
