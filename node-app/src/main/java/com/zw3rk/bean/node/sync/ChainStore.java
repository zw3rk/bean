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
package com.zw3rk.bean.node.sync;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.consensus.HeaderFacts;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.byron.ByronBlock;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint;
import com.zw3rk.bean.node.replay.FoldCheckpoint;
import com.zw3rk.bean.node.replay.GenesisFoldSeed;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * The streaming validate-and-store core of the from-genesis sync (M8-net, stage 1). A batch of
 * era-tagged blocks (as BlockFetch delivers them, in chain order) is:
 *
 * <ol>
 *   <li><b>ledger-validated</b> — through the {@link MultiEraReplay} fold: every vkey witness
 *       present is a valid signature, every input a transaction consumes is in the UTxO, value is
 *       conserved, and every key the consumed outputs and the body name has signed (C7; {@code
 *       FoldValueRule} and {@code FoldWitnessRule} say how far the fold can judge the last two, and
 *       the last one needs a fold that keeps the outputs' credentials, as {@code
 *       GenesisFoldSeed.newFold} builds it). A batch that fails one of them is refused whole;
 *   <li><b>chain-linked</b> — each block's {@code prev_hash} must equal the previously stored
 *       block's header hash (continuity; a break is counted and HALTS the batch — never silently
 *       accepted into the permanent store, A-HIGH-07), and its slot must advance past that block's
 *       (P22; a slot-order break halts the batch the same way). An empty store takes only the
 *       chain's first block as its first block (P23);
 *   <li><b>stored</b> — appended to the {@link ImmutableDb} in chain order, keyed by header hash,
 *       so the settled chain is rebuilt from the network and survives a restart.
 * </ol>
 *
 * <p>Block numbers in the store are this builder's own monotonic counter (bean's ImmutableDb format
 * is independent of the network's block numbering — it only requires +1 per append). Consensus
 * (header) enforcement is layered separately (the staking-ledger long pole); this core does the
 * ledger + structural-continuity half.
 *
 * <p>All eras: segwit (Shelley→Conway, arms 2–7) via {@link EraHeaderPoint}; Byron (arms 0/1, EBB +
 * main) via {@link ByronBlock} — we hold the full block, so its slot/hash/prev_hash come straight
 * from the proven full-block decode (no separate header decode needed). Byron slots-per-epoch is a
 * network parameter (mainnet 21600).
 *
 * <p><b>The fold follows the store (C7).</b> The fold's UTxO is the result of the stored chain: it
 * starts from the genesis outputs ({@link GenesisFoldSeed}) when the chain's first block is taken,
 * and a store that already holds blocks rebuilds it before its first batch, from the newest fold
 * checkpoint ({@link FoldCheckpoint}) and the blocks stored after it, or from the genesis and every
 * stored block when there is no usable checkpoint. A batch the fold took and the store then refused
 * leaves the fold ahead of the store; the store takes no further batch then, and the next open
 * rebuilds the fold.
 *
 * <p>Not thread-safe: drive from one sync thread (the {@link MultiEraReplay} fold is sequential).
 */
public final class ChainStore implements SyncStore {

  /** Byron slots per epoch on mainnet/Preprod (the {@code ProtocolConstants.k * 10} schedule). */
  public static final long MAINNET_BYRON_SLOTS_PER_EPOCH = 21600;

  private final MultiEraReplay replay;
  private final ImmutableDb db;
  private final long byronSlotsPerEpoch;
  private final byte[] byronGenesisHash; // the configured Byron genesis hash; null when not given
  private final GenesisFoldSeed genesisSeed; // the outputs the fold starts with at the chain start
  private final Path foldCheckpointFile; // where the fold is checkpointed; null: nowhere

  /**
   * A fold checkpoint is written once this many blocks were stored since the last one: 100,000, or
   * {@code -Dcardano.bean.sync.checkpointEveryBlocks=<n>} (at least 1,000). A store pruned behind
   * the frontier keeps every block after the newest checkpoint, so on a small disk a shorter
   * interval bounds the store (release item 2: 100,000 Babbage/Conway blocks are several GB, which
   * filled a 16 GB build host's disk).
   */
  static final long CHECKPOINT_EVERY_BLOCKS = checkpointEveryBlocks(System.getProperties());

  static long checkpointEveryBlocks(java.util.Properties props) {
    String v = props.getProperty("cardano.bean.sync.checkpointEveryBlocks");
    if (v == null || v.isBlank()) {
      return 100_000;
    }
    long n = Long.parseLong(v.trim());
    if (n < 1_000) {
      throw new IllegalArgumentException(
          "cardano.bean.sync.checkpointEveryBlocks must be at least 1000, got " + n);
    }
    return n;
  }

  private static final int REFOLD_BATCH_BLOCKS = 2_000;
  private static final long REFOLD_BATCH_BYTES = 64L << 20;

  private boolean foldRestored; // the fold stands at the stored tip (set by the first batch)
  // The fold does not stand at the stored tip: it took a batch the store then refused, or its
  // rebuild failed part-way. No further batch is taken and no checkpoint is written.
  private boolean foldAhead;
  private long blocksSinceCheckpoint; // stored (or re-folded) blocks the checkpoint does not hold
  private volatile long foldCheckpointSlot; // slot of the block the checkpoint on disk stands at

  private long nextBlockNo;
  private byte[] lastHash; // header hash of the last stored block; null when the store is empty
  private long lastSlot; // slot of the last stored block; unread while the store is empty
  private boolean lastIsBoundary; // the last stored block is a Byron epoch boundary block
  private long storedBlocks;
  private long chainLinkViolations;
  // The from-genesis validation-cost split (ValidationTimers): null unless a driver arms it with
  // setValidationTimers. The store attributes the batch meta decode, the continuity check and the
  // append+fsync; the ledger fold (shared {@code replay} instance) attributes its own spans.
  private ValidationTimers validationTimers;
  // Default off: -Dcardano.bean.sync.epochProbe=<file> writes the fold's UTxO at every epoch
  // boundary (release item 2, the comparison with chain truth). Off, it is one applyBlocks call.
  private final EpochLedgerProbe epochProbe = EpochLedgerProbe.fromProperty();

  /** Mainnet-default Byron epoch length (21600). */
  public ChainStore(MultiEraReplay replay, ImmutableDb db) {
    this(replay, db, MAINNET_BYRON_SLOTS_PER_EPOCH);
  }

  public ChainStore(MultiEraReplay replay, ImmutableDb db, long byronSlotsPerEpoch) {
    this(replay, db, byronSlotsPerEpoch, null);
  }

  /**
   * @param byronGenesisHash the network's configured Byron genesis hash (32 bytes; {@code
   *     ByronGenesisHash} of the node configuration), or {@code null}. When given, the epoch
   *     boundary block that starts a Byron chain must name it as its predecessor (P23). It is a
   *     configured value, never one read from the blocks being stored.
   */
  public ChainStore(
      MultiEraReplay replay, ImmutableDb db, long byronSlotsPerEpoch, byte[] byronGenesisHash) {
    this(replay, db, byronSlotsPerEpoch, byronGenesisHash, GenesisFoldSeed.NONE);
  }

  /**
   * @param genesisSeed the genesis outputs of the network (C7). The store puts them into {@code
   *     replay} when it takes the chain's first block, so that the first transaction that spends a
   *     genesis output finds it. {@link GenesisFoldSeed#NONE} for a caller that seeds {@code
   *     replay} itself.
   */
  public ChainStore(
      MultiEraReplay replay,
      ImmutableDb db,
      long byronSlotsPerEpoch,
      byte[] byronGenesisHash,
      GenesisFoldSeed genesisSeed) {
    this(replay, db, byronSlotsPerEpoch, byronGenesisHash, genesisSeed, null);
  }

  /**
   * @param foldCheckpointFile where the fold's UTxO is checkpointed (C7), or {@code null} for no
   *     checkpoint. With a file, a reopened store rebuilds its fold from the checkpoint and the
   *     blocks stored after it; without one, from the genesis and every stored block.
   */
  public ChainStore(
      MultiEraReplay replay,
      ImmutableDb db,
      long byronSlotsPerEpoch,
      byte[] byronGenesisHash,
      GenesisFoldSeed genesisSeed,
      Path foldCheckpointFile) {
    if (byronGenesisHash != null && byronGenesisHash.length != 32) {
      throw new IllegalArgumentException(
          "the Byron genesis hash is 32 bytes, got " + byronGenesisHash.length);
    }
    this.replay = replay;
    this.db = db;
    this.byronSlotsPerEpoch = byronSlotsPerEpoch;
    this.byronGenesisHash = byronGenesisHash == null ? null : byronGenesisHash.clone();
    this.genesisSeed = java.util.Objects.requireNonNull(genesisSeed, "genesisSeed");
    this.foldCheckpointFile = foldCheckpointFile;
    // Resume: continue numbering after the stored TIP — `tip.blockNo()+1`, exactly what
    // ImmutableDb.append expects next. NOT db.size() (the distinct-hash count): if a buggy run ever
    // re-appended already-stored blocks, their duplicate hashes leave size() frozen below the tip,
    // so size() would mis-number the next append and crash with an out-of-order append (M8-net
    // #28).
    Optional<ImmutableDb.StoredBlock> tip = db.tip();
    this.nextBlockNo = tip.map(b -> b.blockNo() + 1).orElse(0L);
    this.lastHash = tip.map(ImmutableDb.StoredBlock::hash).orElse(null);
    this.lastSlot = tip.map(ImmutableDb.StoredBlock::slotNo).orElse(0L);
    this.lastIsBoundary = tip.map(b -> isByronBoundary(b.body())).orElse(false);
  }

  /**
   * The ChainSync intersect point to resume the header stream from — the stored tip (its slot +
   * header hash) — or empty for a fresh store. Resuming the header stream <em>at the tip</em> (not
   * at {@link Point#ORIGIN}) is what makes a restart fetch only the new blocks instead of
   * re-streaming the whole chain from genesis and re-appending what is already stored (M8-net #28).
   */
  public Optional<Point> resumePoint() {
    return db.tip().map(b -> Point.at(b.slotNo(), b.hash()));
  }

  /** The block number the next {@link #applyAndStore} append will use (the resumed tip + 1). */
  public long nextBlockNo() {
    return nextBlockNo;
  }

  /**
   * Resume a batch that a killed run stored in part (P38): the blocks of {@code blocks} that are
   * already stored are dropped, so the rest continues from the stored tip. A batch whose first
   * block links onto the tip, or that holds no stored tip, is returned as it is; the chain-link
   * check of {@link #applyAndStore} still judges what remains, so a batch that neither links nor
   * contains the tip is refused as before.
   */
  public List<byte[]> dropStoredPrefix(List<byte[]> blocks) {
    return dropStoredPrefix(decodeBatch(blocks)).blocks();
  }

  /**
   * Decode a batch once, keeping each block aligned with its {@link Meta}. A caller that chains
   * {@link #dropStoredPrefix(DecodedBatch)} and {@link #applyAndStore(DecodedBatch)} decodes every
   * block exactly once instead of re-decoding the remaining suffix after the prefix drop.
   */
  /**
   * Arm the from-genesis validation-cost split ({@code null} disarms). Changes no verdict: every
   * hook is a clock read around work the store does anyway.
   */
  public void setValidationTimers(ValidationTimers timers) {
    this.validationTimers = timers;
  }

  /** Start a validation-timers span, or {@code null} when they are disarmed. */
  private ValidationTimers.Span validationSpan() {
    ValidationTimers timers = this.validationTimers;
    return timers != null ? timers.start() : null;
  }

  DecodedBatch decodeBatch(List<byte[]> blocks) {
    ValidationTimers.Span decodeSpan = validationSpan();
    DecodedBatch batch =
        new DecodedBatch(blocks, blocks.parallelStream().map(this::decodeMeta).toList());
    if (validationTimers != null) {
      validationTimers.stop(ValidationTimers.Phase.BODY_DECODE, decodeSpan);
    }
    return batch;
  }

  /**
   * The {@link DecodedBatch} form of {@link #dropStoredPrefix(List)}: drops the stored prefix by
   * hash comparison and returns the remaining blocks together with their already-decoded metas,
   * still aligned, so a chained {@link #applyAndStore(DecodedBatch)} reuses them.
   */
  DecodedBatch dropStoredPrefix(DecodedBatch batch) {
    List<byte[]> blocks = batch.blocks();
    if (lastHash == null || blocks.isEmpty()) {
      return batch;
    }
    List<Meta> metas = batch.metas();
    if (Arrays.equals(metas.get(0).prevHash(), lastHash)) {
      return batch;
    }
    for (int i = 0; i < metas.size(); i++) {
      if (Arrays.equals(metas.get(i).hash(), lastHash)) {
        return new DecodedBatch(
            blocks.subList(i + 1, blocks.size()), metas.subList(i + 1, metas.size()));
      }
    }
    return batch;
  }

  /** The {@code cardanoBlock} arm of a Byron epoch boundary block. */
  private static final int BYRON_BOUNDARY_ARM = 0;

  /** The {@code cardanoBlock} arm of a Byron main block. */
  private static final int BYRON_MAIN_ARM = 1;

  /**
   * One block's arm, chain-point metadata + its verbatim header bytes (for re-serving). {@code
   * byronEpoch} is the epoch a Byron block names, and -1 for every other block.
   */
  /**
   * One decoded block header plus its body hash. {@code bodyHash} is the header-committed {@code
   * block_body_hash} recomputed from the body segments during decode (null for Byron, which carries
   * no such commitment). Package-visible so {@link TurboChunkSync} can decode a chunk once and hand
   * the batch to {@link #applyAndStore(DecodedBatch)} without re-decoding the blocks {@link
   * #dropStoredPrefix} already walked.
   */
  record Meta(
      int arm,
      long byronEpoch,
      long slot,
      byte[] hash,
      byte[] prevHash,
      byte[] header,
      byte[] bodyHash) {}

  /** A chunk's blocks together with their already-decoded {@link Meta}s, in the same order. */
  record DecodedBatch(List<byte[]> blocks, List<Meta> metas) {}

  /**
   * Validate a batch of era-tagged blocks (in chain order) and append them to the store. The
   * batch's continuity is checked FIRST (fail-closed), then the whole batch's witnesses verify in
   * one parallel pass ({@link MultiEraReplay#applyBlocks}), then every block is appended.
   *
   * <p><b>A-HIGH-07 (2026-08-17 catalogue): fail-closed, like the residue path.</b> A chain-link
   * break used to be counted, logged {@code [CLINK]} and the non-linking block appended
   * <b>anyway</b> — poisoning the permanent resumable {@link ImmutableDb}, so the next run resumed
   * from the poisoned tip. A witness violation was likewise only counted. Both now HALT the batch,
   * exactly as {@code ResidueLedgerStore.applyAndStore} does (#200): settled history never has a
   * real break, so a break means a peer served a partial/misaligned range or a fork, and the
   * correct answer is to refuse the batch and let the next pass re-fetch from the last stored
   * block.
   *
   * <p>The refusal is atomic per batch: {@link MultiEraReplay#applyBlocks} folds the whole batch in
   * one pass and cannot be partially undone, so appending a linking prefix of a batch whose ledger
   * fold covered more blocks would leave the durable store and the fold inconsistent. Checking
   * continuity before the fold also means a bad batch costs no witness verification at all.
   */
  public void applyAndStore(List<byte[]> eraTaggedBlocks) {
    applyAndStore(decodeBatch(eraTaggedBlocks));
  }

  /**
   * The {@link DecodedBatch} form of {@link #applyAndStore(List)}: validates and stores blocks
   * whose {@link Meta}s are already decoded (e.g. by a chained {@link #dropStoredPrefix}), so the
   * remaining suffix is not decoded a second time.
   */
  void applyAndStore(DecodedBatch batch) {
    List<byte[]> eraTaggedBlocks = batch.blocks();
    // Phase 1 — each block's (slot, hash, prevHash, header, bodyHash) was decoded in PARALLEL by
    // decodeBatch. The per-block Blake2b header hash is pure + independent and was a serial store
    // cost; the parallel map keeps encounter order so the in-order checks + append below are
    // unchanged (M8-net #29).
    List<Meta> metas = batch.metas();
    // Phase 2 — continuity, BEFORE any ledger fold or append (A-HIGH-07). Each block must link onto
    // its predecessor in this batch, and the first onto the stored tip. The first block of an empty
    // store has no stored predecessor: it must be the chain's first block (P23).
    //
    // C20: a prev_hash that is the genesis marker (CBOR null, read as an empty array) names no
    // block, so it links onto no predecessor either. It used to be exempt from the comparison.
    // cardano-ledger prtlSeqChecks (TPraos/Rules/Prtcl.hs): after a block, the expected previous
    // hash is lastAppliedHash = BlockHash, never GenesisHash.
    byte[] expectedPrev = lastHash;
    long prevSlot = lastSlot;
    boolean prevIsBoundary = lastIsBoundary;
    ValidationTimers.Span linkSpan = validationSpan();
    Meta chainStart = null;
    for (Meta m : metas) {
      if (expectedPrev == null) {
        requireChainStart(m);
        chainStart = m;
      } else if (!Arrays.equals(m.prevHash(), expectedPrev)) {
        chainLinkViolations++;
        throw new ProtocolException(
            String.format(
                "[CLINK] from-genesis chain-link break at slot %d: prevHash=%s does not link onto"
                    + " %s (storedBlocks=%d) — refusing the batch rather than appending a gap into"
                    + " the permanent store; the next pass re-fetches from the stored tip",
                m.slot(),
                m.prevHash().length == 0
                    ? "nil (the genesis marker)"
                    : HexFormat.of().formatHex(m.prevHash(), 0, Math.min(8, m.prevHash().length)),
                HexFormat.of().formatHex(expectedPrev, 0, Math.min(8, expectedPrev.length)),
                storedBlocks));
      }
      requireSlotAdvances(m, expectedPrev != null, prevSlot, prevIsBoundary);
      expectedPrev = m.hash();
      prevSlot = m.slot();
      prevIsBoundary = m.arm() == BYRON_BOUNDARY_ARM;
    }
    if (validationTimers != null) {
      validationTimers.stop(ValidationTimers.Phase.CHAIN_LINK, linkSpan);
    }
    // C7: the fold of a chain starts from the genesis outputs. They are put when the chain's
    // first block is taken, because only that block says whether the chain starts in Byron (the
    // Shelley initialFunds are outputs only when it does not). Putting them again after a refused
    // batch is harmless: a put of the same output writes the same coin.
    if (foldAhead) {
      throw new IllegalStateException(
          "the fold no longer follows the stored chain (it took a batch this store refused, or"
              + " its rebuild failed): open the store again to rebuild it");
    }
    foldAhead = true; // until this batch is stored: a failure below leaves the fold ahead
    restoreFold();
    if (chainStart != null) {
      genesisSeed.seedInto(replay, chainStart.arm() <= BYRON_MAIN_ARM);
    }
    // Phase 3 — ledger validation (UTXOW + conservation + UTxO fold) over the whole batch. An
    // invalid witness HALTS before anything is persisted (the residue path's phase-1 posture): the
    // replay's counter counts offending blocks, so a rise across this call is this batch's.
    long witnessesBefore = replay.witnessViolations();
    long danglingBefore = replay.danglingInputs();
    long valueBefore = replay.conservationViolations();
    long missingBefore = replay.missingWitnesses();
    long byronRuleBefore = replay.byronRuleViolations();
    epochProbe.apply(replay, eraTaggedBlocks, metas);
    long batchWitnessViolations = replay.witnessViolations() - witnessesBefore;
    if (batchWitnessViolations > 0) {
      throw new ProtocolException(
          "from-genesis batch failed witness verification ("
              + batchWitnessViolations
              + " block(s), the first bad signature in transaction "
              + replay.firstWitnessViolation()
              + ") — refusing to append it to the permanent store; the next pass re-fetches from"
              + " the stored tip");
    }
    // C7: every input a transaction consumes is in the UTxO (cardano-ledger
    // validateBadInputsUTxO, Shelley/Rules/Utxo.hs: inputs ⊆ dom utxo). The fold starts from the
    // genesis outputs and follows the stored chain, so an input it cannot resolve does not exist.
    long batchDanglingInputs = replay.danglingInputs() - danglingBefore;
    if (batchDanglingInputs > 0) {
      throw new ProtocolException(
          "[UTXO] from-genesis batch consumes "
              + batchDanglingInputs
              + " input(s) that are not in the UTxO (BadInputsUTxO), the first "
              + replay.firstDanglingInput()
              + " — refusing to append it to the permanent store");
    }
    // C7: value is conserved (cardano-ledger validateValueNotConservedUTxO, Shelley/Rules/Utxo.hs:
    // consumed == produced), as far as the fold can judge it: FoldValueRule says how far.
    long batchValueViolations = replay.conservationViolations() - valueBefore;
    if (batchValueViolations > 0) {
      throw new ProtocolException(
          "[UTXO] from-genesis batch holds "
              + batchValueViolations
              + " transaction(s) that do not conserve value (ValueNotConservedUTxO), the first "
              + replay.firstValueViolation()
              + ", judged with "
              + replay.deposits()
              + " — refusing to append it to the permanent store");
    }
    // HC12 (c): a Byron transaction is within maxTxSize, pays the minimum fee, and carries known
    // attributes and the network's magic (cardano-ledger validateTxAux / validateTx,
    // Byron/Chain/UTxO/Validation.hs), as far as the fold can judge it: ByronTxRules says how far.
    long batchByronRuleViolations = replay.byronRuleViolations() - byronRuleBefore;
    if (batchByronRuleViolations > 0) {
      throw new ProtocolException(
          "[UTXO] from-genesis batch holds "
              + batchByronRuleViolations
              + " Byron transaction(s) that fail validateTxAux/validateTx, the first "
              + replay.firstByronRuleViolation()
              + ", judged with "
              + replay.byronRuleParameters()
              + " — refusing to append it to the permanent store");
    }
    // C7: every key a transaction needs has signed it (cardano-ledger validateNeededWitnesses,
    // Shelley/Rules/Utxow.hs), as far as the fold can judge it: FoldWitnessRule says how far. The
    // fold applies the rule when it keeps the outputs' credentials, as the import tools build it
    // (GenesisFoldSeed.newFold); a fold of coins only cannot, and this count stays 0.
    long batchMissingWitnesses = replay.missingWitnesses() - missingBefore;
    if (batchMissingWitnesses > 0) {
      throw new ProtocolException(
          "[UTXOW] from-genesis batch holds "
              + batchMissingWitnesses
              + " transaction(s) without a signature they need (MissingVKeyWitnessesUTXOW), the"
              + " first key hash "
              + replay.firstMissingWitness()
              + " — refusing to append it to the permanent store");
    }
    // Phase 4 — persist, in order. Append the whole batch without a per-block fsync, then fsync
    // once at the end — the throughput lever for tiny (Byron) blocks, where a fsync per block
    // otherwise dominates. Crash-safe for a bulk sync: a power loss drops the un-fsync'd tail,
    // which the next run re-fetches from the last stored block.
    ValidationTimers.Span commitSpan = validationSpan();
    for (int i = 0; i < metas.size(); i++) {
      Meta m = metas.get(i);
      db.append(nextBlockNo, m.slot(), m.hash(), m.header(), eraTaggedBlocks.get(i), false);
      nextBlockNo++;
      storedBlocks++;
      lastHash = m.hash();
      lastSlot = m.slot();
      lastIsBoundary = m.arm() == BYRON_BOUNDARY_ARM;
    }
    db.sync();
    if (validationTimers != null) {
      validationTimers.stop(ValidationTimers.Phase.STORE_COMMIT, commitSpan);
    }
    foldAhead = false;
    blocksSinceCheckpoint += metas.size();
    if (foldCheckpointFile != null && blocksSinceCheckpoint >= CHECKPOINT_EVERY_BLOCKS) {
      writeFoldCheckpoint();
    }
  }

  /**
   * C7: bring the fold to the stored tip, once, before the first batch. An empty store has nothing
   * to rebuild: its fold starts when the chain's first block is taken.
   *
   * <p>A store that holds blocks rebuilds from the checkpoint file when that file is whole and
   * stands at a block of this store, and re-folds the blocks stored after it. Otherwise it starts
   * from the genesis outputs and re-folds every stored block, which needs the chain's first block:
   * a store whose old blocks were pruned and that has no usable checkpoint cannot rebuild its fold
   * and is refused. The stored blocks passed the fold's rules when they were stored, so the re-fold
   * does not verify their signatures again ({@link MultiEraReplay#refoldBlocks}).
   *
   * @throws IllegalStateException if the fold cannot be rebuilt from this store
   */
  private void restoreFold() {
    if (foldRestored) {
      return;
    }
    Optional<ImmutableDb.StoredBlock> tip = db.tip();
    if (tip.isEmpty()) {
      foldRestored = true;
      return;
    }
    long from = -1;
    if (foldCheckpointFile != null) {
      Optional<FoldCheckpoint.Tip> at = FoldCheckpoint.readTip(foldCheckpointFile, replay);
      if (at.isPresent() && isStored(at.get())) {
        FoldCheckpoint.load(foldCheckpointFile, replay);
        from = at.get().blockNo() + 1;
        foldCheckpointSlot = at.get().slot();
      }
    }
    if (from < 0) {
      if (!db.holdsGenesis()) {
        throw new IllegalStateException(
            "the fold of this store cannot be rebuilt: its first blocks were pruned and there is"
                + " no usable fold checkpoint"
                + (foldCheckpointFile == null ? "" : " at " + foldCheckpointFile)
                + ". Start a new store, or restore the checkpoint that belongs to this one.");
      }
      genesisSeed.seedInto(replay, armOf(db.atNumber(0).orElseThrow().body()) <= BYRON_MAIN_ARM);
      from = 0;
    }
    long tipNo = tip.get().blockNo();
    long danglingBefore = replay.danglingInputs();
    long valueBefore = replay.conservationViolations();
    long byronRuleBefore = replay.byronRuleViolations();
    List<byte[]> batch = new ArrayList<>();
    long batchBytes = 0;
    for (long n = from; n <= tipNo; n++) {
      long blockNo = n;
      byte[] block =
          db.atNumber(n)
              .orElseThrow(
                  () ->
                      new IllegalStateException(
                          "the fold of this store cannot be rebuilt: stored block "
                              + blockNo
                              + " is missing"))
              .body();
      batch.add(block);
      batchBytes += block.length;
      if (batch.size() >= REFOLD_BATCH_BLOCKS || batchBytes >= REFOLD_BATCH_BYTES || n == tipNo) {
        replay.refoldBlocks(batch);
        batch = new ArrayList<>();
        batchBytes = 0;
      }
    }
    if (replay.danglingInputs() != danglingBefore) {
      throw new IllegalStateException(
          "the fold of this store cannot be rebuilt: its stored blocks "
              + from
              + ".."
              + tipNo
              + " consume "
              + (replay.danglingInputs() - danglingBefore)
              + " input(s) that are not in the UTxO they are folded onto, the first "
              + replay.firstDanglingInput()
              + ". The genesis files or the fold checkpoint are not this store's, or the store"
              + " was built without them.");
    }
    if (replay.conservationViolations() != valueBefore) {
      throw new IllegalStateException(
          "the fold of this store cannot be rebuilt: its stored blocks "
              + from
              + ".."
              + tipNo
              + " hold "
              + (replay.conservationViolations() - valueBefore)
              + " transaction(s) that do not conserve value, the first "
              + replay.firstValueViolation()
              + ", judged with "
              + replay.deposits()
              + ". The Shelley genesis is not this store's, or the store was built without the"
              + " value rule.");
    }
    if (replay.byronRuleViolations() != byronRuleBefore) {
      throw new IllegalStateException(
          "the fold of this store cannot be rebuilt: its stored blocks "
              + from
              + ".."
              + tipNo
              + " hold "
              + (replay.byronRuleViolations() - byronRuleBefore)
              + " Byron transaction(s) that fail validateTxAux/validateTx, the first "
              + replay.firstByronRuleViolation()
              + ", judged with "
              + replay.byronRuleParameters()
              + ". The Byron genesis is not this store's, or the store was built without the"
              + " Byron transaction rules.");
    }
    blocksSinceCheckpoint = tipNo - from + 1;
    foldRestored = true;
    if (foldCheckpointFile != null && blocksSinceCheckpoint >= CHECKPOINT_EVERY_BLOCKS) {
      writeFoldCheckpoint(); // a long re-fold is not paid again by the next open
    }
  }

  /** Whether a checkpoint's block is a block of this store: same number, same header hash. */
  private boolean isStored(FoldCheckpoint.Tip at) {
    java.util.OptionalLong blockNo = db.blockNo(at.hash());
    return blockNo.isPresent() && blockNo.getAsLong() == at.blockNo();
  }

  private void writeFoldCheckpoint() {
    FoldCheckpoint.write(
        foldCheckpointFile, new FoldCheckpoint.Tip(nextBlockNo - 1, lastSlot, lastHash), replay);
    foldCheckpointSlot = lastSlot;
    blocksSinceCheckpoint = 0;
  }

  /**
   * C7: write the fold checkpoint now, at the stored tip. For the end of a run, so that the next
   * one re-folds nothing. Does nothing without a checkpoint file, when no block was stored since
   * the last checkpoint, or when the fold is ahead of the store (a refused batch): that fold is not
   * the stored chain's and must not be kept.
   */
  public void checkpointFold() {
    if (foldCheckpointFile == null || !foldRestored || foldAhead || blocksSinceCheckpoint == 0) {
      return;
    }
    writeFoldCheckpoint();
  }

  /**
   * The slot below which this store's blocks are no longer needed to rebuild the fold: the slot of
   * the block the checkpoint on disk stands at, and 0 while there is none. Whoever prunes the store
   * behind the frontier must not prune at or above it. Safe to read from another thread.
   */
  public long foldCheckpointSlot() {
    return foldCheckpointSlot;
  }

  /**
   * P23: the first block of an empty store must be the first block of its chain. Any other block
   * would be numbered from 0 with no stored predecessor, and the store would claim to hold the
   * chain from its start.
   *
   * <ul>
   *   <li>A Shelley-family chain starts with a header whose prev_hash is the genesis marker (CBOR
   *       null): cardano-ledger {@code lastAppliedHash Origin = GenesisHash}
   *       (TPraos/BlockHeader.hs).
   *   <li>A Byron chain starts with the epoch boundary block of epoch 0, whose prev_hash is the
   *       genesis hash: cardano-ledger {@code updateChainBoundary} (Chain/Block/Validation.hs)
   *       starts from {@code Left (configGenesisHash config)}, and a boundary header carries a
   *       genesis hash only for epoch 0 (Chain/Block/Header.hs). The hash is compared when one is
   *       configured ({@code ChainValidationGenesisHashMismatch}). A main block always names a
   *       block, so it is never first.
   * </ul>
   *
   * <p>Stricter than the ledger in one case that no public network has: a boundary block of a later
   * epoch that carries the genesis tag is refused as the first block.
   */
  private void requireChainStart(Meta m) {
    String refusal = null;
    if (m.arm() > BYRON_MAIN_ARM) {
      if (m.prevHash().length != 0) {
        refusal = "its prev_hash names a block (" + shortHex(m.prevHash()) + "), not the genesis";
      }
    } else if (m.arm() == BYRON_MAIN_ARM) {
      refusal = "it is a Byron main block, and a Byron chain starts with a boundary block";
    } else if (m.byronEpoch() != 0) {
      refusal =
          "it is the boundary block of epoch "
              + Long.toUnsignedString(m.byronEpoch())
              + ", not of epoch 0";
    } else if (byronGenesisHash != null && !Arrays.equals(m.prevHash(), byronGenesisHash)) {
      refusal =
          "its prev_hash "
              + shortHex(m.prevHash())
              + " is not the configured genesis hash "
              + shortHex(byronGenesisHash);
    }
    if (refusal != null) {
      chainLinkViolations++;
      throw new ProtocolException(
          String.format(
              "[CLINK] from-genesis chain-link break at the chain start (slot %d): the first"
                  + " block of an empty store must be the first block of the chain, and %s —"
                  + " refusing the batch rather than numbering a block with no stored predecessor"
                  + " from 0",
              m.slot(), refusal));
    }
  }

  private static String shortHex(byte[] hash) {
    return HexFormat.of().formatHex(hash, 0, Math.min(8, hash.length));
  }

  /**
   * P22: a block's slot must advance past its predecessor's, checked with the chain link and before
   * any fold or append. cardano-ledger {@code prtlSeqChecks} (TPraos/Rules/Prtcl.hs): {@code unless
   * (sL < slot)} fails with {@code WrongSlotIntervalPrtclSeq}. One pair shares a slot: a Byron
   * epoch boundary block and the main block after it (ouroboros-consensus
   * Byron/Ledger/HeaderValidation.hs, {@code minimumNextSlotNo}: only the {@code (IsEBB, IsNotEBB)}
   * transition keeps the slot).
   *
   * <p>A slot above the signed 64-bit range is refused for every block, the first of an empty store
   * included: the settled store indexes slots as non-negative longs and its open refuses a record
   * that carries any other.
   */
  private void requireSlotAdvances(
      Meta m, boolean hasPredecessor, long prevSlot, boolean prevIsBoundary) {
    if (m.slot() < 0) {
      throw new ProtocolException(
          String.format(
              "[SLOT] from-genesis block %s carries slot %s, above the range the settled store"
                  + " indexes (storedBlocks=%d) — refusing the batch",
              HexFormat.of().formatHex(m.hash(), 0, Math.min(8, m.hash().length)),
              Long.toUnsignedString(m.slot()),
              storedBlocks));
    }
    if (!hasPredecessor) {
      return;
    }
    boolean mayShareTheSlot = prevIsBoundary && m.arm() == BYRON_MAIN_ARM;
    if (mayShareTheSlot ? m.slot() < prevSlot : m.slot() <= prevSlot) {
      throw new ProtocolException(
          String.format(
              "[SLOT] from-genesis slot order break: block %s at slot %d does not advance past"
                  + " its predecessor's slot %d (storedBlocks=%d) — refusing the batch rather than"
                  + " appending it to the permanent store",
              HexFormat.of().formatHex(m.hash(), 0, Math.min(8, m.hash().length)),
              m.slot(),
              prevSlot,
              storedBlocks));
    }
  }

  /**
   * Whether a stored body is a Byron epoch boundary block, {@code [0, block]}. A body that is not
   * an era-tagged block (one this store did not write) is not: no block may share its slot.
   */
  private static boolean isByronBoundary(byte[] storedBody) {
    return armOf(storedBody) == BYRON_BOUNDARY_ARM;
  }

  /** The {@code cardanoBlock} arm of a stored body, or -1 when it is not an era-tagged block. */
  private static long armOf(byte[] storedBody) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(storedBody));
      r.readArrayHeader(); // [arm, eraBlock]
      return r.readUInt();
    } catch (RuntimeException notAnEraTaggedBlock) {
      return -1;
    }
  }

  /**
   * The header hash of an era-tagged block — the identity BlockFetch {@link Point}s name and this
   * store keys blocks by. Exposed so the fetch stage can bind a served range to the points it
   * actually requested (A-HIGH-07) without re-implementing the era dispatch.
   */
  public static byte[] headerHashOf(byte[] eraTaggedBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(eraTaggedBlock));
    r.readArrayHeader(); // [arm, eraBlock]
    long rawArm = r.readUInt();
    if (rawArm < 0 || rawArm > 8) { // AD74: rawArm >= 2^63 reads negative
      throw new IllegalArgumentException(
          "unexpected cardanoBlock era arm "
              + Long.toUnsignedString(rawArm)
              + " (arms run 0–8, Dijkstra); refusing a tag that would narrow to another era");
    }
    int arm = (int) rawArm;
    if (arm < 2) {
      return ByronBlock.decode(eraTaggedBlock).hash();
    }
    r.readArrayHeader(); // eraBlock = [header, bodies, witnessSets, aux, invalid?]
    byte[] header = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    return EraHeaderPoint.fromSegwitHeader(arm, header).headerHash();
  }

  /** Extract (slot, hash, prevHash, header) from an era-tagged block — Byron or segwit. */
  private Meta decodeMeta(byte[] eraTaggedBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(eraTaggedBlock));
    r.readArrayHeader(); // [arm, eraBlock]
    long rawArm = r.readUInt();
    if (rawArm < 0 || rawArm > 8) {
      throw new ProtocolException(
          "[BODY] from-genesis block has an out-of-range cardanoBlock era arm "
              + Long.toUnsignedString(rawArm)
              + " (arms run 0–8, Dijkstra); refusing a tag that would narrow to another era");
    }
    int arm = (int) rawArm;
    if (arm < 2) {
      // Byron (0 EBB / 1 main): the proven full-block decode gives slot/hash/prev_hash.
      ByronBlock b = ByronBlock.decode(eraTaggedBlock);
      byte[] inner = r.readRawItem().toArray(ValueLayout.JAVA_BYTE); // [header, body, extra]
      CborReader ir = new CborReader(MemorySegment.ofArray(inner));
      ir.readArrayHeader();
      byte[] byronHeader = ir.readRawItem().toArray(ValueLayout.JAVA_BYTE);
      if (!b.ebb()) {
        // AD75: a main block's body must match the header's body proof (tx / delegation / update),
        // as upstream's validateHeaderMatchesBody; the header hash does not cover the body, so an
        // unbound body could be swapped under a genuine header by one peer.
        byte[] byronBody = ir.readRawItem().toArray(ValueLayout.JAVA_BYTE);
        boolean bound;
        try {
          bound = ByronBodyProof.matches(byronHeader, byronBody);
        } catch (RuntimeException e) {
          throw new ProtocolException(
              "[BODY] from-genesis Byron block "
                  + shortHex(b.hash())
                  + " has a body or header that cannot be read for the body-proof check: "
                  + e.getMessage());
        }
        if (!bound) {
          throw new ProtocolException(
              "[BODY] from-genesis Byron block "
                  + shortHex(b.hash())
                  + ": the body does not match the header's body proof — refusing the batch"
                  + " rather than appending it to the permanent store");
        }
      }
      return new Meta(
          arm,
          b.epoch(),
          b.absoluteSlot(byronSlotsPerEpoch),
          b.hash(),
          b.prevHash(),
          byronHeader,
          null); // Byron carries no block_body_hash commitment; the body proof is checked above
    }
    long blockFields =
        r.readArrayHeader(); // eraBlock = [header, bodies, witnessSets, aux, invalid?]
    byte[] header = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    EraHeaderPoint p = EraHeaderPoint.fromSegwitHeader(arm, header);
    // The reader is now positioned at element 1 (the first body section): hash the body
    // segments directly instead of re-decoding the whole block from byte 0. Null only for a
    // CIP-176 non-segregated Dijkstra body, whose accept-either framing needs the full decode.
    // A Meta only exists for a block whose body hashed to its header's commitment.
    byte[] bodyHash;
    boolean matches;
    try {
      byte[] committed = HeaderFacts.decodeBlockArm(arm, header).blockBodyHash();
      bodyHash = computeSegwitBodyHash(r, blockFields, arm);
      if (bodyHash == null) {
        BlockView v = BlockView.decode(eraTaggedBlock);
        matches = v.bodyHashMatches(committed);
        bodyHash = v.computedBodyHash();
      } else {
        matches = Arrays.equals(bodyHash, committed);
      }
    } catch (RuntimeException e) {
      throw new ProtocolException(
          "[BODY] from-genesis block "
              + shortHex(p.headerHash())
              + " has a body or header that cannot be read for the body-hash check: "
              + e.getMessage());
    }
    if (!matches) {
      throw new ProtocolException(
          "[BODY] from-genesis block "
              + shortHex(p.headerHash())
              + " at slot "
              + Long.toUnsignedString(p.slot())
              + ": the body does not hash to the header's block_body_hash — refusing the batch"
              + " rather than appending it to the permanent store");
    }
    return new Meta(arm, -1, p.slot(), p.headerHash(), p.prevHash(), header, bodyHash);
  }

  /**
   * Recompute {@code block_body_hash} = Blake2b256(|| Blake2b256(segment)) over the eraBlock body
   * segments, reading them straight from the positioned reader: each segment starts where the
   * previous ended and ends where the node's decoder ({@link TxPartGrammar#skipBodySegment} for
   * segregated bodies, one whole item for a CIP-176 body) ends it — the exact cuts {@link
   * SegwitBlock#computedBodyHash} and {@link BlockView#computedBodyHash} hash, so the result is
   * byte-identical without decoding a single transaction, witness set, or auxiliary entry.
   *
   * @param r reader positioned at element 1 of the eraBlock array (just after the header)
   * @param blockFields the eraBlock array header: definite length, or -1 when indefinite
   * @return the body hash, or null for a CIP-176 non-segregated Dijkstra body (a single whole
   *     segment), whose accept-either framing rule has no segment form
   */
  private static byte[] computeSegwitBodyHash(CborReader r, long blockFields, int arm) {
    boolean indefinite = blockFields < 0;
    long segmentCount;
    boolean segregated;
    if (arm >= 2 && arm <= 4) {
      if (!indefinite && blockFields != 4) {
        throw new IllegalArgumentException("no block record arity for block arm " + arm);
      }
      segmentCount = 3;
      segregated = true;
    } else if (arm == 5 || arm == 6 || arm == 7) {
      if (!indefinite && blockFields != 5) {
        throw new IllegalArgumentException("no block record arity for block arm " + arm);
      }
      segmentCount = 4;
      segregated = true;
    } else if (arm == 8) {
      if (indefinite || blockFields == 2) {
        return null; // CIP-176 non-segregated body: the full-decode fallback verifies it
      }
      if (blockFields != 5 && blockFields != 7) {
        throw new IllegalArgumentException("no block record arity for block arm " + arm);
      }
      segmentCount = blockFields - 1;
      segregated = true;
    } else {
      throw new IllegalArgumentException("no block record arity for block arm " + arm);
    }
    int decoderVersion = TxPartGrammar.decoderVersionOfBlockArm(arm);
    byte[] concat = new byte[(int) segmentCount * 32];
    for (int i = 0; i < segmentCount; i++) {
      long start = r.position();
      if (segregated) {
        TxPartGrammar.skipBodySegment(r, i, decoderVersion);
      } else {
        r.skipValue();
      }
      System.arraycopy(Blake2b.hash256(r.copyBytes(start, r.position())), 0, concat, i * 32, 32);
    }
    if (indefinite && !r.tryReadBreak()) {
      throw new IllegalArgumentException("excess terms in indefinite-length era block");
    }
    return Blake2b.hash256(concat);
  }

  // Note: body-hash verification now happens inside decodeMeta via computeSegwitBodyHash
  // (segment hashing, no full decode), with the CIP-176 non-segregated Dijkstra accept-either
  // rule falling back to the full BlockView decode there. There is no separate post-decode
  // check: a Meta only exists for a block whose body hashed to its header's commitment.

  /**
   * P24: the body must hash to the {@code block_body_hash} the header commits to. cardano-ledger
   * BBODY: {@code hashBlockBody == bhash} else {@code InvalidBodyHashBBODY} (a8202cd7f3 {@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Bbody.hs:288}). Neither the chain link
   * (header hash only) nor the vkey witnesses (they sign the transaction id) bind the body to its
   * header. Byron's body proof is not checked here.
   */
  // Note: the old requireBodyMatchesHeader full-decode check now lives inside decodeMeta (see
  // computeSegwitBodyHash): the body hash is verified while the segments are still under the
  // reader, and only the CIP-176 non-segregated Dijkstra accept-either rule still needs the
  // full BlockView decode.

  /** Blocks appended to the store this run + over its lifetime. */
  public long storedBlocks() {
    return storedBlocks;
  }

  /**
   * Blocks whose {@code prev_hash} did not match the previously stored block (0 on a clean chain).
   */
  public long chainLinkViolations() {
    return chainLinkViolations;
  }

  /** The underlying validating replay — for its witness/conservation counters. */
  public MultiEraReplay replay() {
    return replay;
  }

  /** Blocks that carried an invalid vkey witness — the validating replay's counter (SyncStore). */
  @Override
  public long witnessViolations() {
    return replay.witnessViolations();
  }

  /** Register the ledger-peer relay sink on the validating replay (SyncStore). */
  @Override
  public void onPoolRelays(java.util.function.Consumer<List<String>> sink) {
    replay.onPoolRelays(sink);
  }
}
