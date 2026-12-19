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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.runtime.StandaloneTxEnvelope;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.leios.LeiosEbReuseSet;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.function.LongUnaryOperator;

/**
 * The Endorser Block closures a candidate branch certifies, as {@link AnchoredBranchLedger} needs
 * them to judge a fork below the tip (P10).
 *
 * <p><b>Why the judge needs them.</b> On a Leios chain most transactions are not in a ranking
 * block's body. A block whose header sets {@code leios_certified} applies the transactions of the
 * Endorser Block its parent announced, and {@link EbFoldingBlockSink} folds them when the block is
 * adopted. A judge that folded the ranking block alone judged the next block on a state adoption
 * never produces: it accepted a later spend of an input the closure had already spent, and it
 * reported a spend of an output the closure created as missing.
 *
 * <p><b>The rule, and where it comes from.</b> cardano-ledger has no rule for this: neither the
 * revision bean follows ({@code a8202cd7f3}) nor the one the relays run ({@code
 * cardano-ledger-conway-1.22.1.0}) applies an Endorser Block. The Leios prototype's consensus layer
 * does (ouroboros-consensus {@code 7db3f7c02b291fc5434b56bc3ea0fbefc372ffab}):
 *
 * <ul>
 *   <li>a certifying block applies the closure its parent announced to the parent's state, then the
 *       block itself to the state after the closure ({@code
 *       Ouroboros/Consensus/Storage/LedgerDB/Forker.hs:596-664});
 *   <li>a certifying block whose parent announced nothing is invalid ({@code Forker.hs:612-617});
 *   <li>that apply does not validate the closure ({@code Forker.hs:821-842}); the voters did, each
 *       transaction in full, at the Endorser Block's slot, on the announcing block's state ({@code
 *       LeiosVoting.hs:436-477, 514}).
 * </ul>
 *
 * <p>The owner ruled on 2026-10-13 what bean's branch judge does ("hold the switch"): it folds a
 * certified closure it holds under the rules it applies to a ranking block's transactions, phase-1
 * included; when it does not hold the closure it does not judge and the node does not switch. It
 * starts a bounded fetch, and the branch is judged again the next time it is a candidate. bean
 * never adopts a branch it could not judge in full. So this class answers, per certifying block:
 *
 * <ul>
 *   <li><b>held</b>: the closure, reduced by the work-reuse set of the candidate chain as the
 *       adopting fold reduces it, and the transactions of it the judge validates. They are judged
 *       at the announce slot, before the block, as the voters judge them;
 *   <li><b>not held</b>: {@link AnchoredBranchLedger.Outcome#CLOSURE_NOT_HELD}. Every missing
 *       closure of the branch is handed to the fetch in the same pass;
 *   <li><b>not identifiable</b> (the parent announced nothing, or its header cannot be read):
 *       {@link AnchoredBranchLedger.Outcome#STATE_UNAVAILABLE}.
 * </ul>
 *
 * <p><b>The bound on the fetch.</b> The judge never waits. The fetch is {@link
 * EbFoldingBlockSink.ClosurePrefetcher#schedule}: in production the closure prefetch pool, which
 * runs one sweep of the closure sources per Endorser Block at a time on a background thread, at
 * most a few at once, each dial under its own reply timeout. A sweep that fails changes nothing:
 * the node stays on its chain, and the next judgement of the branch schedules another.
 *
 * <p><b>Only where adoption folds closures.</b> {@link AnchoredBranchLedger} holds one of these
 * only when the node's UTxO fold is an {@link EbFoldingBlockSink}. Without it adoption folds the
 * ranking block alone, and the judge keeps doing the same. A block that is not Dijkstra has no
 * {@link Link}, so a Conway branch never reaches this class.
 *
 * <p>Thread-safe: the gate's MONITOR worker judges off the follow thread.
 */
final class BranchClosures {

  private static final System.Logger LOG = System.getLogger(BranchClosures.class.getName());

  private static final byte[] NO_WITNESS_BYTES = {(byte) 0xA0};

  /**
   * What one block's header says about Endorser Blocks.
   *
   * @param announces the Endorser Block this block announces, or null
   * @param certifies whether the header sets {@code leios_certified}: the block applies the closure
   *     its parent announced
   * @param readable false when the block is Dijkstra and its header could not be read, so neither
   *     of the other two is known
   */
  record Link(EbFoldingBlockSink.Announced announces, boolean certifies, boolean readable) {}

  /**
   * The link of a decoded block: null when it is not Dijkstra (no other era carries the fields),
   * and unreadable rather than "certifies nothing" when a Dijkstra header cannot be read.
   */
  static Link linkOf(BlockView view) {
    if (!view.isDijkstra()) {
      return null;
    }
    return EbFoldingBlockSink.branchLink(view).orElse(new Link(null, false, false));
  }

  /**
   * One certifying block's closure.
   *
   * @param eb the Endorser Block the block certifies
   * @param toApply the closure entries the adopting fold applies: the held closure without the
   *     references the candidate chain already applied
   * @param judged the transactions among {@code toApply} that the judge validates, in order
   */
  record Certified(EbFoldingBlockSink.Announced eb, List<byte[]> toApply, ConwayBlockBody judged) {}

  /**
   * @param refusal null when every certifying block of the branch has its closure; otherwise why
   *     the branch cannot be judged
   * @param byBlock one entry per branch block, null where the block certifies nothing
   */
  record Resolved(AnchoredBranchLedger.Outcome refusal, List<Certified> byBlock) {}

  /**
   * The closures of a forward chunk (X20).
   *
   * @param judgeable how many leading blocks of the chunk the judge can build the state of: all of
   *     them, or those before the first block that certifies an Endorser Block whose closure is not
   *     held (CN55; see {@link #forward})
   * @param byBlock one entry per judgeable block, null where the block's closure is not folded by
   *     the judge; null as a whole when no judgeable block has a closure to fold
   */
  record Forward(int judgeable, List<Certified> byBlock) {}

  private final EbFoldingBlockSink.ClosureResolver held;
  private final Function<byte[], Optional<EbFoldingBlockSink.Announced>> announcedBy;
  private final LongFunction<LeiosEbReuseSet> reuseAsOf;
  private final EbFoldingBlockSink.ClosurePrefetcher fetch;
  private final AtomicLong heldBack = new AtomicLong();

  /** The Endorser Block last reported as not held, so one wait is one log line. */
  private volatile String lastReported = "";

  /** As {@link #lastReported}, for the forward judge's cut (X20). */
  private volatile String lastCutReported = "";

  /**
   * @param held the closure store the adopting fold reads
   * @param announcedBy the announcement in the header of a block on our chain, by header hash; used
   *     for the common ancestor only (a branch block's own header is read from the branch)
   * @param reuseAsOf the work-reuse set of our chain as it stood at a slot ({@link
   *     EbFoldingBlockSink#reuseAsOf}); null when nothing was ever folded
   * @param fetch starts a bounded background fetch of one closure and returns at once; null fetches
   *     nothing
   */
  BranchClosures(
      EbFoldingBlockSink.ClosureResolver held,
      Function<byte[], Optional<EbFoldingBlockSink.Announced>> announcedBy,
      LongFunction<LeiosEbReuseSet> reuseAsOf,
      EbFoldingBlockSink.ClosurePrefetcher fetch) {
    this.held = held == null ? EbFoldingBlockSink.ClosureResolver.NONE : held;
    this.announcedBy = announcedBy == null ? hash -> Optional.empty() : announcedBy;
    this.reuseAsOf = reuseAsOf == null ? slot -> new LeiosEbReuseSet() : reuseAsOf;
    this.fetch = fetch == null ? EbFoldingBlockSink.ClosurePrefetcher.NONE : fetch;
  }

  /**
   * The closures the branch judge of this boot folds: present exactly when the node's UTxO fold is
   * an {@link EbFoldingBlockSink}, that is, when adopting a certifying block applies its closure.
   * The judge then reads the store that fold reads, the reuse set that fold keeps, and fetches
   * through the pool that fold prefetches with. Null otherwise (no Leios wire): adoption folds
   * ranking blocks alone there, and so does the judge.
   */
  static BranchClosures of(FoldSinkStage.FoldSinks folds) {
    return folds.foldedUtxoSink() instanceof EbFoldingBlockSink utxoFold
        ? new BranchClosures(
            folds.ebClosure(),
            folds.parentAnnouncement(),
            utxoFold::reuseAsOf,
            folds.closurePrefetchPool())
        : null;
  }

  /** Judgements that ended {@link AnchoredBranchLedger.Outcome#CLOSURE_NOT_HELD}. */
  long heldBack() {
    return heldBack.get();
  }

  /**
   * The closures of {@code branch} (oldest first), which descends from {@code anchor}. Reads the
   * store once per certifying block and never waits.
   */
  Resolved resolve(LedgerPoint anchor, List<BlockValidator.BranchBlock> branch) {
    List<Certified> byBlock = new ArrayList<>(branch.size());
    LeiosEbReuseSet reuse = null;
    EbFoldingBlockSink.Announced firstMissing = null;
    long firstMissingAt = 0;
    int missing = 0;
    for (int i = 0; i < branch.size(); i++) {
      BlockValidator.BranchBlock block = branch.get(i);
      Link link = block.leios();
      if (link != null && !link.readable()) {
        LOG.log(
            System.Logger.Level.WARNING,
            "⚠ branch judge: the Leios header fields of the block at slot "
                + block.slot()
                + " cannot be read, so what it certifies is unknown — the branch is not judged");
        return new Resolved(AnchoredBranchLedger.Outcome.STATE_UNAVAILABLE, List.of());
      }
      if (link == null || !link.certifies()) {
        byBlock.add(null);
        continue;
      }
      EbFoldingBlockSink.Announced eb =
          i == 0 ? announcedBy.apply(anchor.hash()).orElse(null) : announcedBy(branch.get(i - 1));
      if (eb == null) {
        LOG.log(
            System.Logger.Level.WARNING,
            "⚠ branch judge: the block at slot "
                + block.slot()
                + " certifies an Endorser Block, and its parent announces none that bean can read —"
                + " the branch is not judged");
        return new Resolved(AnchoredBranchLedger.Outcome.STATE_UNAVAILABLE, List.of());
      }
      List<byte[]> closure = heldClosure(eb);
      if (closure == null) {
        if (missing++ == 0) {
          firstMissing = eb;
          firstMissingAt = block.slot();
        }
        startFetch(eb);
        byBlock.add(null);
        continue;
      }
      if (missing > 0) {
        byBlock.add(null); // nothing is judged; the walk goes on only to start the other fetches
        continue;
      }
      if (reuse == null) {
        reuse = reuseAsOf.apply(anchor.slot());
      }
      LeiosEbReuseSet.Unseen unseen = reuse.unseen(closure);
      reuse.markFolded(block.slot(), unseen.referenceHashes());
      byBlock.add(new Certified(eb, unseen.closure(), judgedTransactions(unseen.closure())));
    }
    if (missing > 0) {
      heldBack.incrementAndGet();
      reportHeldBack(firstMissing, firstMissingAt, missing);
      return new Resolved(AnchoredBranchLedger.Outcome.CLOSURE_NOT_HELD, List.of());
    }
    return new Resolved(null, byBlock);
  }

  /**
   * X20: the closures of a forward {@code chunk} (oldest first), which extends {@code anchor}, our
   * tip. The forward judge folds each before it judges the next block, as {@link #resolve} does for
   * a fork; each held closure is reduced by our chain's work-reuse set, then marked along the
   * chunk, as the adopting fold does.
   *
   * <p>CN55 (OWNER ruling 2026-12-06, supersedes the 2026-10-14 "never held back" ruling): a block
   * that certifies an Endorser Block whose closure bean does not hold is HELD, never judged or
   * applied without it, as upstream does ({@code Forker.hs:507-555}: a certifying block is applied
   * only after the Endorser Block it certifies). The chunk is judgeable up to, EXCLUDING, that
   * block. The adopting fold likewise holds it ({@link EbFoldingBlockSink}), and the block is judged
   * on a later round once the closure has landed. A closure that is not held is handed to the
   * fetch, so that round comes. Unchanged: a block that certifies an Endorser Block bean cannot
   * name, or whose Leios header fields cannot be read, names no closure to wait for; the chunk is
   * judgeable up to and including it (the adopting fold applies it body-only). Reads the store once
   * per certifying block and never waits.
   */
  Forward forward(LedgerPoint anchor, List<BlockValidator.BranchBlock> chunk) {
    List<Certified> byBlock = new ArrayList<>(chunk.size());
    boolean any = false;
    LeiosEbReuseSet reuse = null;
    for (int i = 0; i < chunk.size(); i++) {
      BlockValidator.BranchBlock block = chunk.get(i);
      if (!certifiesOrUnknown(block.leios())) {
        byBlock.add(null);
        continue;
      }
      EbFoldingBlockSink.Announced eb = certifiedEb(anchor, chunk, i);
      List<byte[]> closure = eb == null ? null : heldClosure(eb);
      if (eb == null) {
        // No EB to name, so no closure to hold the block for (the fold applies it body-only).
        notFolded(null, block.slot());
        byBlock.add(null);
        return new Forward(i + 1, any ? byBlock : null);
      }
      if (closure == null) {
        notFolded(eb, block.slot());
        return new Forward(i, any ? byBlock : null);
      }
      if (reuse == null) {
        reuse = reuseAsOf.apply(anchor.slot());
      }
      LeiosEbReuseSet.Unseen unseen = reuse.unseen(closure);
      reuse.markFolded(block.slot(), unseen.referenceHashes());
      byBlock.add(new Certified(eb, unseen.closure(), judgedTransactions(unseen.closure())));
      any = true;
    }
    return new Forward(chunk.size(), any ? byBlock : null);
  }

  /**
   * X20: {@link Forward#judgeable} of {@link #forward} alone, for the cut of a fetched chunk, which
   * also ends after a first block whose held closure was announced in the epoch before that block
   * ({@link #announcedInEpochBefore}): the judge takes that closure as a leg of its own, and the
   * account, certificate and governance state the blocks after it are judged on exists only once
   * that block is adopted. Reads only whether each closure is held; decodes none.
   *
   * @param epochOfSlot the judge's slot → epoch map; null: no closure is of another epoch
   */
  int forwardJudgeable(
      LedgerPoint anchor, List<BlockValidator.BranchBlock> chunk, LongUnaryOperator epochOfSlot) {
    for (int i = 0; i < chunk.size(); i++) {
      BlockValidator.BranchBlock block = chunk.get(i);
      if (!certifiesOrUnknown(block.leios())) {
        continue;
      }
      EbFoldingBlockSink.Announced eb = certifiedEb(anchor, chunk, i);
      if (eb == null) {
        notFolded(null, block.slot());
        return i + 1; // no EB to name: judged through it, as before
      }
      if (heldClosure(eb) == null) {
        notFolded(eb, block.slot());
        return i; // CN55: the certifying block itself is held, not judged
      }
      if (i == 0 && announcedInEpochBefore(eb.announceSlot(), block.slot(), epochOfSlot)) {
        return 1;
      }
    }
    return chunk.size();
  }

  /**
   * X20: whether the closure of an Endorser Block announced at {@code announceSlot} and certified
   * by a block at {@code slot} lies in an earlier epoch than that block. It was voted on in its own
   * epoch ({@code LeiosVoting.hs:436-477}) and is applied on the parent's state before the
   * certifying block's fold crosses the epoch boundary ({@code Forker.hs:596-664}). Only the first
   * block of a judged leg can certify one: a leg lies in one epoch, so every later block's parent,
   * the announcer, is in the block's own epoch. False without a slot → epoch map.
   */
  static boolean announcedInEpochBefore(
      long announceSlot, long slot, LongUnaryOperator epochOfSlot) {
    return epochOfSlot != null
        && epochOfSlot.applyAsLong(announceSlot) != epochOfSlot.applyAsLong(slot);
  }

  /** A Dijkstra block that certifies, or whose Leios header fields cannot be read. */
  private static boolean certifiesOrUnknown(Link link) {
    return link != null && (!link.readable() || link.certifies());
  }

  /**
   * The Endorser Block chunk block {@code i} certifies: what its parent announced, read from the
   * previous block's header or, for the first block, from the anchor's header on our chain. Null
   * when the block's Leios header cannot be read or its parent announces nothing bean can read.
   */
  private EbFoldingBlockSink.Announced certifiedEb(
      LedgerPoint anchor, List<BlockValidator.BranchBlock> chunk, int i) {
    if (!chunk.get(i).leios().readable()) {
      return null;
    }
    return i == 0 ? announcedBy.apply(anchor.hash()).orElse(null) : announcedBy(chunk.get(i - 1));
  }

  /**
   * Start the fetch of a closure the forward judge cannot fold, and say so once per Endorser Block:
   * a certifying block is held (CN55) until the closure lands; one that names no Endorser Block cuts
   * the chunk after it.
   */
  private void notFolded(EbFoldingBlockSink.Announced eb, long slot) {
    if (eb != null) {
      startFetch(eb);
    }
    String name = eb == null ? "slot " + slot : HexFormat.of().formatHex(eb.ebHash());
    if (name.equals(lastCutReported)) {
      return;
    }
    lastCutReported = name;
    LOG.log(
        System.Logger.Level.WARNING,
        "🌿 forward judge: the block at slot "
            + slot
            + (eb == null
                ? " certifies an Endorser Block bean cannot name, or its Leios header cannot be"
                    + " read"
                : String.format(
                    " certifies Endorser Block %s (announce slot %d), whose closure bean does not"
                        + " hold (a bounded background fetch was started)",
                    name.substring(0, Math.min(12, name.length())), eb.announceSlot()))
            + (eb == null
                ? ". The chunk is judged up to and including that block."
                : ". HELD (CN55): that block is neither judged nor applied without its closure; the"
                    + " chunk is judged up to it, and from it once the closure has landed."));
  }

  /**
   * X20: fold a closure's UTxO effect into {@code view} as the adopting fold applies it: the net
   * diff of {@code UtxoBlockDiff.of}, the one {@link MultiForkUtxoSink} applies with the certifying
   * block, every entry of the closure included (a {@code sub_transactions} hierarchy, which the
   * judge does not judge, and a transaction it refused, which a certificate licenses). An output
   * bean cannot decode is left as it is: only a spend of it could tell, and that spend is then
   * judged without it.
   */
  static void foldInto(Map<Transaction.Input, UtxoEntry> view, List<byte[]> closure) {
    for (Map.Entry<UtxoKey, UtxoLookup> change :
        UtxoBlockDiff.of(NO_TRANSACTIONS, closure).entrySet()) {
      Transaction.Input input = new Transaction.Input(change.getKey().txId(), change.getKey().ix());
      if (change.getValue() instanceof UtxoLookup.Present created) {
        try {
          view.put(input, ConwayTx.decodeTxOutEntry(created.value()));
        } catch (RuntimeException undecodable) {
          // See above: left as the judge's own pass left it.
        }
      } else {
        view.remove(input);
      }
    }
  }

  private static final ConwayBlockBody NO_TRANSACTIONS = new ConwayBlockBody(List.of());

  private static EbFoldingBlockSink.Announced announcedBy(BlockValidator.BranchBlock parent) {
    return parent.leios() == null ? null : parent.leios().announces();
  }

  /** As {@code EbFoldingBlockSink#heldClosure}: an empty closure is not a held one. */
  private List<byte[]> heldClosure(EbFoldingBlockSink.Announced eb) {
    Optional<List<byte[]>> closure = held.resolve(eb.announceSlot(), eb.ebHash());
    return closure.isPresent() && !closure.get().isEmpty() ? closure.get() : null;
  }

  private void startFetch(EbFoldingBlockSink.Announced eb) {
    try {
      fetch.scheduleCertified(eb.announceSlot(), eb.ebHash());
    } catch (RuntimeException fetchBug) {
      // The contract is never-throw. A violation costs this attempt, not the judgement.
      LOG.log(
          System.Logger.Level.WARNING,
          "⚠ branch judge: scheduling a closure fetch threw (ignored): " + fetchBug);
    }
  }

  private void reportHeldBack(EbFoldingBlockSink.Announced eb, long certifiedAt, int missing) {
    String name = HexFormat.of().formatHex(eb.ebHash());
    if (name.equals(lastReported)) {
      return;
    }
    lastReported = name;
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "🌿 branch judge HOLDS THE SWITCH: the candidate branch certifies Endorser Block %s"
                + " (announce slot %d) at slot %d and bean does not hold its closure (%d of the"
                + " branch's closures are missing). The branch is not judged and not adopted; a"
                + " bounded background fetch was started, and the branch is judged the next time"
                + " it is a candidate.",
            name.substring(0, Math.min(12, name.length())),
            eb.announceSlot(),
            certifiedAt,
            missing));
  }

  /**
   * The transactions of a closure that the judge validates, in closure order. Entry by entry this
   * is the case split of {@code UtxoBlockDiff.applyEndorserTx}, the fold of the same list, so that
   * an entry the fold applies is one the judge validates:
   *
   * <ul>
   *   <li>a standalone transaction ({@code [body, witness_set, (is_valid,) aux]}) the fold decodes
   *       with {@link ConwayTx#decodeTransaction} is judged as that transaction;
   *   <li>a bare body map, which the fold applies as a valid transaction, is judged as a
   *       transaction with an empty witness set. It has no witness, so a spend that needs one is
   *       refused;
   *   <li>an entry the fold applies nothing of is left out: bytes that do not decode (the magic-164
   *       synthetic load), and an entry carrying {@code is_valid = false}.
   * </ul>
   *
   * <p>One kind of entry is folded and not Conway-judged here: a body {@link
   * TxLevelProjection#foldsAsLevels} routes (a {@code sub_transactions} hierarchy, or a
   * single-level body carrying key 24, 25, 26 or 27). The Conway decoder refuses it, and decoding
   * it here only logs the probe. {@link BlockHierarchyJudge} claims the same body through {@link
   * TxLevelProjection#claimsRawParts} and validates its levels.
   */
  static ConwayBlockBody judgedTransactions(List<byte[]> closure) {
    return judgedTransactions(closure, LeiosPrototype.active());
  }

  /**
   * {@link #judgedTransactions(List)} under an explicit generation. Under W42 each entry is a
   * 4-element {@code block_transaction} and its {@code is_valid} is kept, including {@code false}.
   * A 3-element entry, a bare body, and any other refusal throw: the closure is not judged as a
   * shorter valid list. Below W42 the mempool-envelope split is unchanged.
   */
  static ConwayBlockBody judgedTransactions(List<byte[]> closure, LeiosPrototype prototype) {
    if (prototype.atLeast(LeiosPrototype.W42)) {
      TxLevelProjection levels = TxLevelProjection.active();
      List<ConwayBlockBody.BlockTransaction> transactions = new ArrayList<>(closure.size());
      for (byte[] entry : closure) {
        transactions.add(ConwayBlockBody.decodeBlockTransaction(entry, levels));
      }
      return new ConwayBlockBody(transactions);
    }
    return judgedMempoolClosure(closure);
  }

  /**
   * The pre-W42 closure: a mempool envelope or a bare body. {@code is_valid = false} is left out.
   */
  private static ConwayBlockBody judgedMempoolClosure(List<byte[]> closure) {
    TxLevelProjection levels = TxLevelProjection.active();
    WitnessSet noWitnesses = null;
    List<ConwayBlockBody.BlockTransaction> transactions = new ArrayList<>(closure.size());
    for (byte[] entry : closure) {
      try {
        if (levels.foldsAsLevels(StandaloneTxEnvelope.open(entry).rawBody())) {
          continue;
        }
        if (isCborArray(entry)) {
          ConwayTx.DecodedTransaction tx = ConwayTx.decodeTransaction(entry);
          if (tx.valid()) {
            transactions.add(
                new ConwayBlockBody.BlockTransaction(
                    tx.body(),
                    tx.rawBody(),
                    tx.witnessSet(),
                    tx.rawWitnessSet(),
                    tx.rawAuxiliaryData(),
                    true));
          }
        } else {
          if (noWitnesses == null) {
            noWitnesses = ConwayTx.decodeWitnessSet(NO_WITNESS_BYTES);
          }
          transactions.add(
              new ConwayBlockBody.BlockTransaction(
                  ConwayTx.decodeBody(entry), entry, noWitnesses, NO_WITNESS_BYTES, null, true));
        }
      } catch (RuntimeException notATransaction) {
        // The fold skips this entry too (UtxoBlockDiff.of, #172-B): there is nothing to judge.
      }
    }
    return new ConwayBlockBody(transactions);
  }

  private static boolean isCborArray(byte[] cbor) {
    return cbor.length > 0 && new CborReader(MemorySegment.ofArray(cbor)).peekMajorType() == 4;
  }
}
