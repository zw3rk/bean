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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.consensus.ConsensusHeaderProjection;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.ledger.byron.api.ByronTransactionProjection;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.Block;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.BlockTransaction;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.BodyTransaction;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.BoundaryResult;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.BoundaryState;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.ByronTransaction;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.ChainIdentity;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.Configuration;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.EpochSchedule;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.GenesisInputs;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.Point;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.RequiresNetworkMagic;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.InputRef;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint;
import com.zw3rk.bean.node.mithril.history.StreamedChunkWindow;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.GZIPOutputStream;

/**
 * The from-genesis ledger fold of a whole chain: every block from the Byron genesis, through every
 * era, into {@code ledger-conway}'s {@link LedgerAccountingProvider#fromGenesis} (the production
 * accounting fold, not a {@code node-app/replay} harness), writing the ledger state at every epoch
 * boundary so it can be compared with chain truth.
 *
 * <p><b>Input.</b> The chain's ImmutableDB chunks, from a local directory ({@code --immutable}) or
 * streamed and verified against the Mithril-certified digest list ({@code --mithril-stream}, see
 * {@link StreamedChunkWindow}). Blocks are folded in chunk order; Byron epoch-boundary blocks carry
 * no transactions and are skipped (the provider accepts the block-number gap they leave).
 *
 * <p><b>Output</b> ({@code --out}), one row per boundary the fold crossed, taken right after the
 * boundary and before the first block of the new epoch folded its transactions ({@link
 * LedgerAccountingProvider#lastBoundaryState}):
 *
 * <ul>
 *   <li>{@code epochs.csv}: pots, deposits, reward balances, UTxO, stake snapshot totals, the
 *       reward update applied at the boundary, enacted/expired governance actions, the fold's
 *       withdrawal-mismatch counter, and the completed epoch's blocks and transactions;
 *   <li>{@code pool-stake.csv}: the mark snapshot taken at the boundary, per pool;
 *   <li>{@code pool-blocks.csv}: blocks made per pool in the completed epoch;
 *   <li>{@code pool-rewards.csv}: the reward update's per-pool total at the boundary;
 *   <li>{@code accounts.csv}: for each credential of {@code --accounts}, its reward credited at the
 *       boundary and its balance after it;
 *   <li>{@code governance.csv}: enacted and expired action ids per boundary;
 *   <li>{@code rewards-E.csv.gz} / {@code reward-update-E.csv.gz} for each {@code --dump-at} epoch:
 *       every reward balance after the boundary into {@code E}, and every credential's reward from
 *       that boundary's update.
 * </ul>
 *
 * <p><b>Checkpoints.</b> Every {@code --checkpoint-every} boundaries the provider's own checkpoint
 * is written to {@code out/ckpt/}; {@code --resume <file>} continues from one.
 *
 * <pre>
 * GenesisLedgerFoldMain (--immutable DIR | --mithril-stream [--stream-work DIR] [--window N]
 *     [--fetch-threads N]) --network mainnet --genesis-dir DIR --out DIR
 *     [--to-epoch N] [--checkpoint-every N] [--resume FILE] [--accounts FILE] [--dump-at E,E,...]
 * </pre>
 *
 * <p>Exit 0 when the fold reached the end of the input or {@code --to-epoch}; 1 when a block was
 * refused by the fold (the error names it); 2 for a usage or input error.
 */
public final class GenesisLedgerFoldMain {

  private static final HexFormat HEX = HexFormat.of();
  private static final PrintStream OUT = System.out;

  /** Mainnet: Byron is 208 epochs of 21,600 slots; Shelley-based epochs are 432,000 slots. */
  private static final long MAINNET_SHELLEY_EPOCH = 208L;

  private static final long MAINNET_BYRON_EPOCH_SLOTS = 21_600L;
  private static final long MAINNET_SHELLEY_EPOCH_SLOTS = 432_000L;

  /** The ImmutableDB chunk is one Byron epoch, and 21,600 slots after it. */
  private static final long CHUNK_SLOTS = 21_600L;

  private GenesisLedgerFoldMain() {}

  public static void main(String[] args) throws Exception {
    Options o;
    try {
      o = Options.parse(args);
    } catch (IllegalArgumentException e) {
      System.err.println("[ledger-fold] " + e.getMessage());
      System.err.println(Options.USAGE);
      System.exit(2);
      return;
    }
    System.exit(run(o));
  }

  static int run(Options o) throws IOException, InterruptedException {
    GenesisInputs genesis = loadGenesis(o);
    com.zw3rk.bean.node.genesis.ShelleyGenesis shelley =
        com.zw3rk.bean.node.genesis.ShelleyGenesis.parse(genesis.shelleyJson());
    long maxSupply = shelley.maxLovelaceSupply();
    long epochLength = shelley.epochLength();
    long slotCoeffInverse = shelley.slotCoeffInverse();
    Configuration configuration = new Configuration(maxSupply, slotCoeffInverse, epochLength, 4);
    long byronMagic =
        com.zw3rk.bean.node.genesis.ByronGenesis.parse(genesis.byronJson()).protocolMagic();
    ChainIdentity identity =
        ChainIdentity.fromGenesis(o.network, networkId(o.network), byronMagic, genesis);

    Files.createDirectories(o.out.resolve("ckpt"));
    LedgerAccountingProvider provider;
    long resumeSlot = -1L;
    if (o.resume != null) {
      provider = LedgerAccountingProvider.restore(identity, o.resume);
      resumeSlot = provider.frontier().point().orElseThrow().slot();
      OUT.printf(
          "[ledger-fold] resumed %s at slot %d (epoch %d, era %s)%n",
          o.resume, resumeSlot, provider.currentEpoch(), provider.era());
    } else {
      provider = LedgerAccountingProvider.fromGenesis(identity, configuration, genesis);
      OUT.printf(
          "[ledger-fold] from genesis: %s, max supply %d, epoch length %d%n",
          o.network, maxSupply, epochLength);
    }
    Set<LedgerStateEventProjection.Credential> accounts = readAccounts(o.accounts);

    Writers w = new Writers(o.out, o.resume != null);
    long firstChunk = resumeSlot < 0 ? 0 : chunkOfSlot(resumeSlot);
    StreamedChunkWindow stream = null;
    if (o.mithrilStream) {
      stream =
          StreamedChunkWindow.openLive(
              new StreamedChunkWindow.LiveOptions(
                  o.network,
                  null,
                  null,
                  null,
                  null,
                  Duration.ofMinutes(30),
                  o.fetchThreads,
                  o.window,
                  -1L,
                  Long.MAX_VALUE,
                  o.streamWork),
              OUT);
    }
    Fold fold = new Fold(provider, identity, o, w, accounts, resumeSlot);
    try {
      for (long chunk = firstChunk; ; chunk++) {
        byte[] bytes = readChunk(o, stream, chunk);
        if (bytes == null) {
          OUT.printf("[ledger-fold] end of input after chunk %d%n", chunk - 1);
          break;
        }
        if (!fold.chunk(chunk, bytes)) {
          break;
        }
      }
      fold.finish();
      return 0;
    } catch (Fold.Refused refused) {
      return handleRefused(fold, o, refused);
    } finally {
      w.close();
      if (stream != null) {
        stream.close();
      }
    }
  }

  /**
   * Finalize after a refused block: print the refusal and return exit code 1. A refusal after a
   * failed settled fold leaves the provider halted fail-closed (no per-block undo frame can rewind
   * the partial fold), so its final checkpoint and diagnostics would throw {@code
   * IllegalStateException} instead of exiting: skip both, and delete a stale {@code final.ckpt}
   * so an older checkpoint never looks current.
   */
  static int handleRefused(Fold fold, Options o, Fold.Refused refused) throws IOException {
    OUT.println("[ledger-fold] REFUSED " + refused.getMessage());
    refused.getCause().printStackTrace(OUT);
    if (fold.isHalted()) {
      deleteStaleFinalCheckpoint(o.out);
      return 1;
    }
    fold.finish();
    return 1;
  }

  /**
   * Delete a stale {@code final.ckpt} after a halted refusal, so an older checkpoint never looks
   * current. Absent file: no-op.
   */
  static void deleteStaleFinalCheckpoint(Path out) throws IOException {
    Files.deleteIfExists(out.resolve("ckpt").resolve("final.ckpt"));
  }

  // ---- the fold ------------------------------------------------------------------------------

  /** Folds blocks into the provider and writes the boundary rows. */
  static final class Fold {
    /** A block the provider refused. */
    static final class Refused extends RuntimeException {
      private static final long serialVersionUID = 1L;

      Refused(String message, Throwable cause) {
        super(message, cause);
      }
    }

    private final LedgerAccountingProvider provider;
    private final ChainIdentity identity;
    private final Options o;
    private final Writers w;
    private final Set<LedgerStateEventProjection.Credential> accounts;
    private final long resumeSlot;

    private Point tip;
    private byte[] lastEbbHash;
    private long boundariesSinceCheckpoint;
    private long blocks;
    private long txs;
    private long byronRedeemOutputs;
    private final long started = System.nanoTime();
    private long epochStarted = System.nanoTime();
    private Map<String, Long> lastLifetimePoolRewards;
    private boolean stop;

    Fold(
        LedgerAccountingProvider provider,
        ChainIdentity identity,
        Options o,
        Writers w,
        Set<LedgerStateEventProjection.Credential> accounts,
        long resumeSlot) {
      this.provider = provider;
      this.identity = identity;
      this.o = o;
      this.w = w;
      this.accounts = accounts;
      this.resumeSlot = resumeSlot;
      this.tip = provider.frontier().point().orElse(null);
      this.lastLifetimePoolRewards = provider.state().lifetimePoolRewards();
    }

    /** Fold one chunk; false once {@code --to-epoch} is reached. */
    boolean chunk(long chunkNo, byte[] bytes) throws IOException {
      MemorySegment seg = MemorySegment.ofArray(bytes);
      for (ImmutableChunk.BlockSlice slice : ImmutableChunk.blockSlices(seg)) {
        byte[] raw = slice.raw().toArray(ValueLayout.JAVA_BYTE);
        int arm = slice.eraTag();
        if (arm == 0) {
          lastEbbHash = byronEbbHash(raw);
          continue;
        }
        Decoded d = arm == 1 ? decodeByron(raw) : decodeSegwit(arm, raw);
        if (d.point.slot() <= resumeSlot) {
          continue;
        }
        checkLinkage(d);
        long epoch = epochOfSlot(d.point.slot());
        if (o.toEpoch >= 0 && epoch >= o.toEpoch && provider.currentEpoch() >= o.toEpoch) {
          stop = true;
          return false;
        }
        Block block =
            new Block(
                identity,
                d.blockNo,
                Optional.ofNullable(tip),
                d.point,
                epoch,
                d.protocolMajor,
                0,
                d.issuer,
                d.transactions);
        // Settled backfill: this fold never rolls back (resume is from a checkpoint file), so
        // it skips the live path's per-block fingerprint, undo frame and StateView snapshot —
        // the same accepted blocks, boundaries, withdrawals and transaction views, without the
        // per-block provenance bookkeeping.
        LedgerAccountingProvider.SettledApplyResult result;
        try {
          result = provider.applySettled(block, d.witnessSets, null);
        } catch (RuntimeException e) {
          throw new Refused(
              "block "
                  + d.blockNo
                  + " slot "
                  + d.point.slot()
                  + " hash "
                  + HEX.formatHex(d.point.hash())
                  + " (chunk "
                  + chunkNo
                  + ", arm "
                  + arm
                  + ", epoch "
                  + epoch
                  + "): "
                  + e,
              e);
        }
        tip = d.point;
        lastEbbHash = null;
        if (o.dumpAtSlot.contains(d.point.slot())) {
          dumpLedger(d.point);
        }
        blocks++;
        txs += d.transactions.size();
        if (!result.boundaries().isEmpty()) {
          onBoundary(result.boundaries());
          if (o.toEpoch >= 0 && provider.currentEpoch() >= o.toEpoch) {
            // The boundary into --to-epoch is written: stop here (its first block is folded).
            stop = true;
            return false;
          }
        }
      }
      return true;
    }

    /** Whether the provider halted fail-closed after a failed settled fold. */
    boolean isHalted() {
      return provider.isHalted();
    }

    void finish() throws IOException {
      writeCheckpoint("final");
      LedgerAccountingProvider.Diagnostics diag = provider.diagnostics();
      OUT.printf(
          "[ledger-fold] done: %d blocks, %d txs in %.1f min; epoch %d era %s; withdrawal"
              + " mismatches %d (delta %d), overdrawals %d; byron redeem outputs created %d%n",
          blocks,
          txs,
          (System.nanoTime() - started) / 6e10,
          provider.currentEpoch(),
          provider.era(),
          diag.withdrawalMismatches(),
          diag.withdrawalMismatchDelta(),
          diag.withdrawalOverdrawals(),
          byronRedeemOutputs);
    }

    private void checkLinkage(Decoded d) {
      if (tip == null) {
        // The first block of a fold from genesis follows the genesis EBB, which the fold skips:
        // its parent must be that EBB (a missing block 0 or a wrong EBB is refused here).
        if (resumeSlot < 0 && (lastEbbHash == null || !Arrays.equals(d.prevHash, lastEbbHash))) {
          throw new Refused(
              "the first block " + d.blockNo + " does not follow the genesis epoch-boundary block",
              new IllegalStateException("chain linkage"));
        }
        return;
      }
      if (Arrays.equals(d.prevHash, tip.hash())) {
        return;
      }
      if (lastEbbHash != null && Arrays.equals(d.prevHash, lastEbbHash)) {
        return;
      }
      throw new Refused(
          "block "
              + d.blockNo
              + " at slot "
              + d.point.slot()
              + " does not link to the fold tip "
              + HEX.formatHex(tip.hash()),
          new IllegalStateException("chain linkage"));
    }

    private void onBoundary(List<BoundaryResult> boundaries) throws IOException {
      BoundaryState b =
          provider
              .lastBoundaryState()
              .orElseThrow(() -> new IllegalStateException("boundary without a boundary state"));
      BoundaryResult last = boundaries.get(boundaries.size() - 1);
      long epoch = b.enteredEpoch();
      long rewardSum = 0L;
      Map<LedgerStateEventProjection.Credential, Long> update = new HashMap<>();
      List<String> enacted = new ArrayList<>();
      List<String> expired = new ArrayList<>();
      for (BoundaryResult r : boundaries) {
        for (LedgerAccountingProvider.RewardDelta delta : r.rewardDeltas()) {
          rewardSum = Math.addExact(rewardSum, delta.amount());
          update.merge(delta.credential(), delta.amount(), Long::sum);
        }
        r.enactedActionIds().forEach(id -> enacted.add(actionId(id)));
        r.expiredActionIds().forEach(id -> expired.add(actionId(id)));
      }
      LedgerAccountingProvider.Diagnostics diag = provider.diagnostics();
      Runtime rt = Runtime.getRuntime();
      long heapMb = (rt.totalMemory() - rt.freeMemory()) >> 20;
      double wall = (System.nanoTime() - epochStarted) / 1e9;
      epochStarted = System.nanoTime();
      w.epochs.write(
          String.join(
                  ",",
                  List.of(
                      Long.toString(epoch),
                      Long.toString(b.crossingSlot()),
                      Long.toString(b.pots().treasury()),
                      Long.toString(b.pots().reserves()),
                      Long.toString(b.pots().fees()),
                      Long.toString(b.rewardFeeSnapshot()),
                      Long.toString(b.stakeDeposits()),
                      Long.toString(b.bootstrapStakeDeposits()),
                      Long.toString(b.poolDeposits()),
                      Long.toString(b.drepDeposits()),
                      Long.toString(b.proposalDeposits()),
                      Long.toString(b.rewardBalances()),
                      Integer.toString(b.registeredCredentials()),
                      Long.toString(b.utxoLovelace()),
                      Integer.toString(b.utxoOutputs()),
                      Integer.toString(b.registeredPools()),
                      Long.toString(b.markTotal()),
                      Long.toString(b.setTotal()),
                      Long.toString(b.goTotal()),
                      Integer.toString(b.protocolMajor()),
                      Long.toString(rewardSum),
                      Integer.toString(update.size()),
                      Integer.toString(enacted.size()),
                      Integer.toString(expired.size()),
                      Long.toString(diag.withdrawalMismatches()),
                      Long.toString(diag.withdrawalMismatchDelta()),
                      Long.toString(
                          last.completedEpoch().blocksPerPool().values().stream()
                              .mapToLong(Long::longValue)
                              .sum()),
                      Long.toString(last.completedEpoch().transactions()),
                      String.format("%.1f", wall),
                      Long.toString(heapMb),
                      b.decentralisation().replace(',', ';')))
              + "\n");
      for (Map.Entry<String, List<Long>> e : b.poolRewardSplit().entrySet()) {
        List<Long> v = e.getValue();
        w.poolRewardSplit.write(
            epoch
                + ","
                + e.getKey()
                + ","
                + v.get(0)
                + ","
                + v.get(1)
                + ","
                + v.get(2)
                + ","
                + v.get(3)
                + "\n");
      }
      for (Map.Entry<String, Long> e : new TreeMap<>(b.markStakeByPool()).entrySet()) {
        w.poolStake.write(epoch + "," + e.getKey() + "," + e.getValue() + "\n");
      }
      for (Map.Entry<String, Long> e :
          new TreeMap<>(last.completedEpoch().blocksPerPool()).entrySet()) {
        w.poolBlocks.write(
            last.completedEpoch().epoch() + "," + e.getKey() + "," + e.getValue() + "\n");
      }
      Map<String, Long> lifetime = provider.state().lifetimePoolRewards();
      for (Map.Entry<String, Long> e : new TreeMap<>(lifetime).entrySet()) {
        long delta = e.getValue() - lastLifetimePoolRewards.getOrDefault(e.getKey(), 0L);
        if (delta != 0) {
          w.poolRewards.write(epoch + "," + e.getKey() + "," + delta + "\n");
        }
      }
      lastLifetimePoolRewards = lifetime;
      for (LedgerStateEventProjection.Credential c : accounts) {
        LedgerAccountingProvider.AccountView a = provider.account(c);
        w.accounts.write(
            epoch
                + ","
                + credential(c)
                + ","
                + update.getOrDefault(c, 0L)
                + ","
                + a.rewards()
                + ","
                + a.utxoStake()
                + ","
                + a.registered()
                + "\n");
      }
      for (String id : enacted) {
        w.governance.write(epoch + ",enacted," + id + "\n");
      }
      for (String id : expired) {
        w.governance.write(epoch + ",expired," + id + "\n");
      }
      // Every action the boundary removed (enacted, expired, and the siblings/descendants they
      // take down): db-sync's dropped_epoch.
      for (LedgerGovernanceProjection.ActionId id : b.removedActionIds()) {
        w.governance.write(epoch + ",removed," + actionId(id) + "\n");
      }
      if (o.dumpAt.contains(epoch) || (o.dumpEvery > 0 && epoch % o.dumpEvery == 0)) {
        dumpRewards(epoch, update);
      } else if (o.dumpUpdates) {
        dumpUpdate(epoch, update);
      }
      w.flush();
      OUT.printf(
          "[ledger-fold] boundary -> %d: treasury %d reserves %d rewards %d utxo %d mark %d"
              + " | update %d to %d creds | enacted %d | wdrl-mismatch %d | %d blk %d tx | %.0f s"
              + " heap %d MB%n",
          epoch,
          b.pots().treasury(),
          b.pots().reserves(),
          b.rewardBalances(),
          b.utxoLovelace(),
          b.markTotal(),
          rewardSum,
          update.size(),
          enacted.size(),
          diag.withdrawalMismatches(),
          blocks,
          txs,
          wall,
          heapMb);
      if (++boundariesSinceCheckpoint >= o.checkpointEvery) {
        writeCheckpoint("e" + epoch);
        boundariesSinceCheckpoint = 0;
      }
    }

    private void dumpRewards(long epoch, Map<LedgerStateEventProjection.Credential, Long> update)
        throws IOException {
      try (BufferedWriter bw = gz(o.out.resolve("rewards-" + epoch + ".csv.gz"))) {
        bw.write("credential,balance\n");
        for (Map.Entry<LedgerStateEventProjection.Credential, Long> e :
            provider.rewardBalances().entrySet()) {
          bw.write(credential(e.getKey()) + "," + e.getValue() + "\n");
        }
      }
      dumpUpdate(epoch, update);
    }

    private void dumpUpdate(long epoch, Map<LedgerStateEventProjection.Credential, Long> update)
        throws IOException {
      try (BufferedWriter bw = gz(o.out.resolve("reward-update-" + epoch + ".csv.gz"))) {
        bw.write("credential,amount\n");
        TreeMap<String, Long> sorted = new TreeMap<>();
        update.forEach((c, v) -> sorted.put(credential(c), v));
        for (Map.Entry<String, Long> e : sorted.entrySet()) {
          bw.write(e.getKey() + "," + e.getValue() + "\n");
        }
      }
    }

    /**
     * The ledger after the block at {@code point}, in the file set of the chain-truth dumps of a
     * stock node's ledger snapshot (grok/data/rca-rewards/truthdump: accounts, mark/set/go per
     * credential, blocks, scalars), so {@code cmp.py} compares the two directly.
     */
    private void dumpLedger(Point point) throws IOException {
      LedgerAccountingProvider.LedgerDump dump = provider.dump();
      Path dir =
          o.out.resolve("slot-" + point.slot() + "-" + HEX.formatHex(point.hash()).substring(0, 8));
      Files.createDirectories(dir);
      try (BufferedWriter bw = Files.newBufferedWriter(dir.resolve("accounts.tsv"))) {
        for (Map.Entry<String, Long> e : dump.rewardBalances().entrySet()) {
          bw.write(
              e.getKey()
                  + "\t"
                  + e.getValue()
                  + "\t"
                  + dump.delegatedPool().get(e.getKey())
                  + "\n");
        }
      }
      String[] names = {"mark", "set", "go"};
      for (int i = 0; i < dump.stakes().size(); i++) {
        try (BufferedWriter bw = Files.newBufferedWriter(dir.resolve(names[i] + ".tsv"))) {
          for (Map.Entry<String, Long> e : dump.stakes().get(i).entrySet()) {
            bw.write(
                e.getKey()
                    + "\t"
                    + e.getValue()
                    + "\t"
                    + dump.stakePools().get(i).get(e.getKey())
                    + "\n");
          }
        }
      }
      writeCounts(dir.resolve("blocks-prev.tsv"), dump.blocksPrevEpoch());
      writeCounts(dir.resolve("blocks-cur.tsv"), dump.blocksThisEpoch());
      long sum = 0L;
      long nonZero = 0L;
      for (long v : dump.rewardBalances().values()) {
        sum += v;
        nonZero += v != 0 ? 1 : 0;
      }
      List<String> scalars =
          List.of(
              "epoch=" + dump.epoch(),
              "point=" + point.slot() + ":" + HEX.formatHex(point.hash()),
              "treasury=" + dump.pots().treasury(),
              "reserves=" + dump.pots().reserves(),
              "fees=" + dump.pots().fees(),
              "ssFee=" + dump.rewardFeeSnapshot(),
              "registered=" + dump.rewardBalances().size(),
              "rewardBalanceSum=" + sum,
              "rewardBalanceNonZero=" + nonZero,
              "blocksPrevTotal="
                  + dump.blocksPrevEpoch().values().stream().mapToLong(Long::longValue).sum(),
              "blocksCurTotal="
                  + dump.blocksThisEpoch().values().stream().mapToLong(Long::longValue).sum(),
              "poolParams=" + dump.registeredPools());
      Files.write(dir.resolve("scalars.txt"), scalars);
      OUT.printf("[ledger-fold] ledger dump at slot %d -> %s%n", point.slot(), dir);
    }

    private static void writeCounts(Path file, Map<String, Long> counts) throws IOException {
      try (BufferedWriter bw = Files.newBufferedWriter(file)) {
        for (Map.Entry<String, Long> e : new TreeMap<>(counts).entrySet()) {
          bw.write(e.getKey() + "\t" + e.getValue() + "\n");
        }
      }
    }

    private void writeCheckpoint(String label) throws IOException {
      long t0 = System.nanoTime();
      Path dir = o.out.resolve("ckpt");
      Path file = dir.resolve(label + ".ckpt");
      // Streamed: a mainnet checkpoint outgrows a Java array (2 GiB) in the Alonzo era.
      provider.checkpointTo(file);
      OUT.printf(
          "[ledger-fold] checkpoint %s: %d bytes in %.1f s (frontier slot %d)%n",
          label,
          Files.size(file),
          (System.nanoTime() - t0) / 1e9,
          provider.frontier().point().map(Point::slot).orElse(-1L));
      pruneCheckpoints(dir);
    }

    /** Keep the newest {@code --keep-checkpoints} epoch checkpoints, every 50th, and "final". */
    private void pruneCheckpoints(Path dir) throws IOException {
      TreeSet<Long> epochs = new TreeSet<>();
      try (var files = Files.list(dir)) {
        files.forEach(
            p -> {
              String n = p.getFileName().toString();
              if (n.matches("e\\d+\\.ckpt")) {
                epochs.add(Long.parseLong(n.substring(1, n.length() - 5)));
              }
            });
      }
      int kept = 0;
      for (Long e : epochs.descendingSet()) {
        if (kept++ < o.keepCheckpoints || e % 50 == 0) {
          continue;
        }
        Files.deleteIfExists(dir.resolve("e" + e + ".ckpt"));
      }
    }

    // ---- block decode ------------------------------------------------------------------------

    record Decoded(
        long blockNo,
        Point point,
        byte[] prevHash,
        int protocolMajor,
        byte[] issuer,
        List<BlockTransaction> transactions,
        List<byte[]> witnessSets) {}

    private Decoded decodeByron(byte[] raw) {
      CborReader r = new CborReader(MemorySegment.ofArray(raw));
      r.readArrayHeader(); // [tag, block]
      r.readUInt();
      r.readArrayHeader(); // [header, body, extra]
      byte[] header = CborSegments.bytes(r.readRawItem());
      EraHeaderPoint hp = EraHeaderPoint.fromByronHeader(1, header, MAINNET_BYRON_EPOCH_SLOTS);
      List<BlockTransaction> txs = new ArrayList<>();
      for (ByronTransactionProjection.TransactionView tx :
          ByronTransactionProjection.fromBlock(raw)) {
        List<InputRef> inputs = new ArrayList<>(tx.inputs().size());
        for (ByronTransactionProjection.InputReference in : tx.inputs()) {
          inputs.add(new InputRef(in.txId(), in.index()));
        }
        List<LedgerTransactionProjection.Output> outputs = new ArrayList<>(tx.outputs().size());
        for (ByronTransactionProjection.Output out : tx.outputs()) {
          outputs.add(
              new LedgerTransactionProjection.Output(
                  out.address(), new LedgerTransactionProjection.Value(out.coin(), List.of())));
          if (isRedeem(out.address())) {
            byronRedeemOutputs++;
          }
        }
        txs.add(new ByronTransaction(tx.txId(), inputs, outputs));
      }
      return new Decoded(
          hp.blockNo(),
          new Point(hp.slot(), hp.headerHash()),
          hp.prevHash(),
          1,
          null,
          txs,
          List.of());
    }

    private static Decoded decodeSegwit(int arm, byte[] raw) {
      SegwitBlock sb = SegwitBlock.decode(raw);
      byte[] header = sb.header();
      EraHeaderPoint hp = EraHeaderPoint.fromSegwitHeader(arm, header);
      int dv = TxPartGrammar.decoderVersionOfBlockArm(arm);
      List<byte[]> segments = sb.segments();
      if (segments.size() < 3) {
        throw new IllegalArgumentException(
            "arm " + arm + " block has " + segments.size() + " body segments; expected >= 3");
      }
      List<byte[]> bodies = sb.transactionBodies();
      List<byte[]> witnesses =
          TxPartGrammar.items(segments.get(1), TxPartGrammar.Part.WITNESS_SET, dv);
      if (witnesses.size() != bodies.size()) {
        throw new IllegalArgumentException(
            "block has " + bodies.size() + " bodies but " + witnesses.size() + " witness sets");
      }
      Set<Integer> invalid =
          segments.size() > 3 ? ConwayTx.decodeInvalidTransactions(segments.get(3)) : Set.of();
      LedgerStateEventProjection.BodyFormat format =
          arm < 7
              ? LedgerStateEventProjection.BodyFormat.PRE_CONWAY
              : LedgerStateEventProjection.BodyFormat.CONWAY;
      List<BlockTransaction> txs = new ArrayList<>(bodies.size());
      for (int i = 0; i < bodies.size(); i++) {
        txs.add(new BodyTransaction(bodies.get(i), !invalid.contains(i), format));
      }
      return new Decoded(
          hp.blockNo(),
          new Point(hp.slot(), hp.headerHash()),
          hp.prevHash(),
          floorMajorOfArm(arm),
          ConsensusHeaderProjection.issuerPoolId(arm, header),
          txs,
          witnesses);
    }
  }

  // ---- helpers -------------------------------------------------------------------------------

  /** The era's lowest protocol major, by block arm: the provider's era tag. */
  static int floorMajorOfArm(int arm) {
    return switch (arm) {
      case 2 -> 2; // Shelley
      case 3 -> 3; // Allegra
      case 4 -> 4; // Mary
      case 5 -> 5; // Alonzo
      case 6 -> 7; // Babbage
      case 7 -> 9; // Conway
      default -> throw new IllegalArgumentException("unsupported block arm " + arm);
    };
  }

  static long epochOfSlot(long slot) {
    long transition = MAINNET_SHELLEY_EPOCH * MAINNET_BYRON_EPOCH_SLOTS;
    if (slot < transition) {
      return slot / MAINNET_BYRON_EPOCH_SLOTS;
    }
    return MAINNET_SHELLEY_EPOCH + (slot - transition) / MAINNET_SHELLEY_EPOCH_SLOTS;
  }

  static long chunkOfSlot(long slot) {
    return slot / CHUNK_SLOTS;
  }

  private static byte[] byronEbbHash(byte[] raw) {
    CborReader r = new CborReader(MemorySegment.ofArray(raw));
    r.readArrayHeader();
    r.readUInt();
    r.readArrayHeader(); // [header, body, extra]
    byte[] header = CborSegments.bytes(r.readRawItem());
    return EraHeaderPoint.fromByronHeader(0, header, MAINNET_BYRON_EPOCH_SLOTS).headerHash();
  }

  private static boolean isRedeem(byte[] address) {
    return com.zw3rk.bean.ledger.conway.Addresses.decodePaymentAddress(address)
            instanceof com.zw3rk.bean.ledger.conway.Addresses.PaymentAddress.Bootstrap b
        && b.addressType() == 2;
  }

  private static String actionId(LedgerGovernanceProjection.ActionId id) {
    return HEX.formatHex(id.txId()) + "#" + id.index();
  }

  static String credential(LedgerStateEventProjection.Credential c) {
    return (c.script() ? "s:" : "k:") + HEX.formatHex(c.hash());
  }

  private static Set<LedgerStateEventProjection.Credential> readAccounts(Path file)
      throws IOException {
    Set<LedgerStateEventProjection.Credential> out = new LinkedHashSet<>();
    if (file == null) {
      return out;
    }
    for (String line : Files.readAllLines(file)) {
      String t = line.strip();
      if (t.isEmpty() || t.startsWith("#")) {
        continue;
      }
      if (!t.startsWith("k:") && !t.startsWith("s:")) {
        throw new IllegalArgumentException("account line must be k:<hex28> or s:<hex28>: " + t);
      }
      out.add(
          new LedgerStateEventProjection.Credential(
              t.startsWith("s:"), HEX.parseHex(t.substring(2))));
    }
    return out;
  }

  private static byte[] readChunk(Options o, StreamedChunkWindow stream, long chunk)
      throws IOException {
    if (stream != null) {
      return stream.take(chunk);
    }
    Path p = o.immutable.resolve(String.format("%05d.chunk", chunk));
    return Files.isRegularFile(p) ? Files.readAllBytes(p) : null;
  }

  private static String file(Options o, String era) {
    return o.network + "-" + era + "-genesis.json";
  }

  private static GenesisInputs loadGenesis(Options o) throws IOException {
    String byron = Files.readString(o.genesisDir.resolve(file(o, "byron")));
    String shelley = Files.readString(o.genesisDir.resolve(file(o, "shelley")));
    String alonzo = Files.readString(o.genesisDir.resolve(file(o, "alonzo")));
    String conway = Files.readString(o.genesisDir.resolve(file(o, "conway")));
    if (!"mainnet".equals(o.network)) {
      throw new IllegalArgumentException("only --network mainnet has its epoch schedule built in");
    }
    EpochSchedule schedule =
        new EpochSchedule(
            MAINNET_SHELLEY_EPOCH,
            MAINNET_SHELLEY_EPOCH * MAINNET_BYRON_EPOCH_SLOTS,
            MAINNET_BYRON_EPOCH_SLOTS,
            MAINNET_SHELLEY_EPOCH_SLOTS);
    return new GenesisInputs(
        byron,
        shelley,
        alonzo,
        conway,
        schedule,
        RequiresNetworkMagic.REQUIRES_NO_MAGIC,
        o.genesisDir);
  }

  private static int networkId(String network) {
    return "mainnet".equals(network) ? 1 : 0;
  }

  private static BufferedWriter gz(Path p) throws IOException {
    return new BufferedWriter(
        new OutputStreamWriter(
            new GZIPOutputStream(Files.newOutputStream(p)), StandardCharsets.UTF_8),
        1 << 16);
  }

  /** The CSV outputs; appended to on a resume. */
  static final class Writers implements AutoCloseable {
    final BufferedWriter epochs;
    final BufferedWriter poolStake;
    final BufferedWriter poolBlocks;
    final BufferedWriter poolRewards;
    final BufferedWriter accounts;
    final BufferedWriter governance;
    final BufferedWriter poolRewardSplit;

    Writers(Path out, boolean append) throws IOException {
      epochs =
          open(
              out.resolve("epochs.csv"),
              append,
              "epoch,crossing_slot,treasury,reserves,fees,ss_fee,stake_deposits,"
                  + "bootstrap_stake_deposits,pool_deposits,drep_deposits,proposal_deposits,"
                  + "reward_balances,registered_creds,utxo_lovelace,utxo_outputs,registered_pools,"
                  + "mark_total,set_total,go_total,protocol_major,reward_update_sum,"
                  + "reward_update_creds,enacted,expired,wdrl_mismatches,wdrl_mismatch_delta,"
                  + "completed_blocks,completed_txs,wall_s,heap_mb,d");
      poolStake = open(out.resolve("pool-stake.csv"), append, "epoch,pool,mark_stake");
      poolBlocks = open(out.resolve("pool-blocks.csv"), append, "completed_epoch,pool,blocks");
      poolRewards = open(out.resolve("pool-rewards.csv"), append, "epoch,pool,pool_rewards");
      accounts =
          open(
              out.resolve("accounts.csv"),
              append,
              "epoch,credential,reward_applied,reward_balance,utxo_stake,registered");
      governance = open(out.resolve("governance.csv"), append, "epoch,kind,action_id");
      poolRewardSplit =
          open(
              out.resolve("pool-reward-split.csv"),
              append,
              "epoch,pool,leader_computed,leader_paid,member_computed,member_paid");
    }

    private static BufferedWriter open(Path p, boolean append, String header) throws IOException {
      boolean exists = Files.exists(p) && Files.size(p) > 0;
      BufferedWriter bw =
          Files.newBufferedWriter(
              p,
              StandardCharsets.UTF_8,
              StandardOpenOption.CREATE,
              append ? StandardOpenOption.APPEND : StandardOpenOption.TRUNCATE_EXISTING);
      if (!append || !exists) {
        bw.write(header + "\n");
      }
      return bw;
    }

    void flush() throws IOException {
      epochs.flush();
      poolStake.flush();
      poolBlocks.flush();
      poolRewards.flush();
      accounts.flush();
      governance.flush();
      poolRewardSplit.flush();
    }

    @Override
    public void close() throws IOException {
      epochs.close();
      poolStake.close();
      poolBlocks.close();
      poolRewards.close();
      accounts.close();
      governance.close();
      poolRewardSplit.close();
    }
  }

  /** Command-line options. */
  static final class Options {
    static final String USAGE =
        "usage: GenesisLedgerFoldMain (--immutable DIR | --mithril-stream [--stream-work DIR]"
            + " [--window N] [--fetch-threads N]) --network mainnet --genesis-dir DIR --out DIR"
            + " [--to-epoch N] [--checkpoint-every N] [--keep-checkpoints N] [--resume FILE]"
            + " [--accounts FILE] [--dump-at E,E,...] [--dump-every N] [--dump-updates]"
            + " [--dump-at-slot S,S,...]";

    Path immutable;
    boolean mithrilStream;
    Path streamWork;
    int window = 16;
    int fetchThreads = 4;
    String network = "mainnet";
    Path genesisDir;
    Path out;
    long toEpoch = -1;
    long checkpointEvery = 10;
    int keepCheckpoints = 3;
    Path resume;
    Path accounts;
    Set<Long> dumpAt = Set.of();
    long dumpEvery;
    Set<Long> dumpAtSlot = Set.of();
    boolean dumpUpdates;

    static Options parse(String[] args) {
      Options o = new Options();
      for (int i = 0; i < args.length; i++) {
        String a = args[i];
        switch (a) {
          case "--immutable" -> o.immutable = Path.of(next(args, ++i, a));
          case "--mithril-stream" -> o.mithrilStream = true;
          case "--stream-work" -> o.streamWork = Path.of(next(args, ++i, a));
          case "--window" -> o.window = Integer.parseInt(next(args, ++i, a));
          case "--fetch-threads" -> o.fetchThreads = Integer.parseInt(next(args, ++i, a));
          case "--network" -> o.network = next(args, ++i, a);
          case "--genesis-dir" -> o.genesisDir = Path.of(next(args, ++i, a));
          case "--out" -> o.out = Path.of(next(args, ++i, a));
          case "--to-epoch" -> o.toEpoch = Long.parseLong(next(args, ++i, a));
          case "--checkpoint-every" -> o.checkpointEvery = Long.parseLong(next(args, ++i, a));
          case "--keep-checkpoints" -> o.keepCheckpoints = Integer.parseInt(next(args, ++i, a));
          case "--resume" -> o.resume = Path.of(next(args, ++i, a));
          case "--accounts" -> o.accounts = Path.of(next(args, ++i, a));
          case "--dump-every" -> o.dumpEvery = Long.parseLong(next(args, ++i, a));
          case "--dump-at-slot" -> {
            Set<Long> set = new TreeSet<>();
            for (String e : next(args, ++i, a).split(",")) {
              set.add(Long.parseLong(e.strip()));
            }
            o.dumpAtSlot = set;
          }
          case "--dump-updates" -> o.dumpUpdates = true;
          case "--dump-at" -> {
            Set<Long> set = new TreeSet<>();
            for (String e : next(args, ++i, a).split(",")) {
              set.add(Long.parseLong(e.strip()));
            }
            o.dumpAt = set;
          }
          default -> throw new IllegalArgumentException("unknown option " + a);
        }
      }
      if ((o.immutable == null) == !o.mithrilStream) {
        throw new IllegalArgumentException("exactly one of --immutable and --mithril-stream");
      }
      if (o.genesisDir == null || o.out == null) {
        throw new IllegalArgumentException("--genesis-dir and --out are required");
      }
      if (o.mithrilStream && o.streamWork == null) {
        o.streamWork = o.out.resolve("stream");
      }
      if (o.checkpointEvery < 1) {
        throw new IllegalArgumentException("--checkpoint-every must be at least 1");
      }
      return o;
    }

    private static String next(String[] args, int i, String option) {
      if (i >= args.length) {
        throw new IllegalArgumentException(option + " needs a value");
      }
      return args[i];
    }
  }
}
