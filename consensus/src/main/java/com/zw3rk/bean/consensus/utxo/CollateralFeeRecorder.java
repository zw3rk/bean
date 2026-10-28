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
package com.zw3rk.bean.consensus.utxo;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.CollateralFeeStore;
import com.zw3rk.bean.storage.UtxoKey;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * The UTxO sink's half of the collateral fee (WS44): a decorator around the UTxO sink that, for
 * each block it applies, resolves the collateral balance of every phase-2-invalid transaction
 * against the UTxO <b>at the block's parent</b> and records it in the {@link CollateralFeeStore},
 * which the σ fold then reads for the same block.
 *
 * <p><b>The rule</b> (cardano-ledger {@code a8202cd7f3}). {@code Babbage/Rules/Utxo.hs:477-499}
 * ({@code updateUTxOState}, the {@code Phase2Invalid} arm, which Conway calls from {@code
 * Conway/Rules/Utxo.hs:255}): {@code utxoDel} is the collateral inputs restricted to the UTxO
 * ({@code :492}), and {@code utxosFees} grows by {@code collAdaBalance txBody utxoDel} ({@code
 * :494,499}) — their coin minus the collateral-return coin ({@code Babbage/Collateral.hs:30-41}).
 * Alonzo adds the full balance ({@code Alonzo/Rules/Utxo.hs:796}); an Alonzo body cannot carry a
 * return, so "minus the return when present" is the same number. Key 17 ({@code total_collateral})
 * is never read: it is only checked equal when present ({@code Babbage/Rules/Utxo.hs:251}).
 *
 * <p><b>The UTxO at the parent.</b> Transactions apply in order, so a collateral input may be an
 * output of an earlier transaction of the same block; those are resolved from the block itself.
 * Every other input is read from {@code parentUtxo} before the wrapped sink applies the block. An
 * input this cannot resolve (spent earlier in the block, or absent from the UTxO) cannot be part of
 * a block the network accepted ({@code validateBadInputsUTxO} over all inputs, {@code
 * Babbage/Rules/Utxo.hs:388-390}), so it means bean's UTxO is not the ledger's; that transaction is
 * not recorded, and the σ fold quarantines on the missing record rather than guess.
 *
 * <p>Under W42 a closure entry with {@code is_valid = false} forfeits collateral too.
 * cardano-ledger {@code 9df9f98c} has no Leios apply module; {@code collAdaBalance} is still {@code
 * Babbage/Collateral.hs:30-41} and {@code Dijkstra/Rules/Utxo.hs:421} reaches {@code
 * Babbage.updateUTxOState}. The apply order is ouroboros-consensus {@code 840e789b} {@code
 * Forker.hs:632-685}: {@code resolveAndApplyLeiosClosure} folds the closure onto the unticked
 * parent ({@code Leios.hs:173-186}, entries in reference order), then {@code tickThenApply}s the
 * CertRB. That body's wire form is empty ({@code Forker.hs:632-633}). {@link UtxoBlockDiff#of}
 * still folds ranking-block transactions first and the closure after them. This recorder uses that
 * order, so a collateral input created by an earlier ranking-block transaction or an earlier
 * closure entry resolves from the block. On a CertRB the body is empty and the two orders see the
 * same coins. In MONITOR a non-empty CertRB is folded RB-first, the accepted count-first trade-off.
 * Below W42 an {@code is_valid = false} closure entry is still refused and is not recorded. The key
 * is the ranking block's point plus the transaction id.
 *
 * <p>Recording never throws into the UTxO path: a failure is logged and leaves the record absent;
 * WS81: a storage failure also halts the node (NodeFatal), as upstream does for one anywhere. A
 * block the wrapped sink already holds (its per-point idempotency skip) is not recomputed.
 */
public final class CollateralFeeRecorder implements BlockSink {

  private static final System.Logger LOG = System.getLogger(CollateralFeeRecorder.class.getName());

  /** Reads an output's coin from the UTxO the wrapped sink is at (the block's parent). */
  @FunctionalInterface
  public interface CoinLookup {
    OptionalLong coinOf(Transaction.Input input);
  }

  /** The coin lookup of a live UTxO view (the query view, which follows the selected fork). */
  public static CoinLookup of(LiveUtxo utxo) {
    return input -> {
      UtxoEntry e = utxo.liveView().get(input);
      return e == null ? OptionalLong.empty() : OptionalLong.of(e.coin());
    };
  }

  /** What one block forfeited: the resolved fees, and the transactions that could not resolve. */
  public record Balances(List<CollateralFeeStore.Fee> fees, List<String> unresolved) {
    public Balances {
      fees = List.copyOf(fees);
      unresolved = List.copyOf(unresolved);
    }
  }

  private static final Balances NONE = new Balances(List.of(), List.of());

  private final BlockSink utxoSink;
  private final CoinLookup parentUtxo;
  private final CollateralFeeStore store;

  public CollateralFeeRecorder(
      BlockSink utxoSink, CoinLookup parentUtxo, CollateralFeeStore store) {
    this.utxoSink = utxoSink;
    this.parentUtxo = parentUtxo;
    this.store = store;
  }

  /** The wrapped UTxO sink. */
  public BlockSink delegate() {
    return utxoSink;
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    Optional<Balances> balances = beforeApply(point, () -> bodyOf(rawBlock), List.of());
    utxoSink.applyBlock(point, rawBlock);
    afterApply(point, balances);
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
    Optional<Balances> balances = beforeApply(point, () -> bodyOf(rawBlock), endorserBlockTxBodies);
    utxoSink.applyBlock(point, rawBlock, endorserBlockTxBodies);
    afterApply(point, balances);
  }

  @Override
  public void applyCertifiedBlock(
      LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
    Optional<Balances> balances = beforeApply(point, () -> bodyOf(rawBlock), certifiedClosure);
    utxoSink.applyCertifiedBlock(point, rawBlock, certifiedClosure);
    afterApply(point, balances);
  }

  @Override
  public void applyDecoded(PreDecodedBlock pre) {
    Optional<Balances> balances =
        beforeApply(
            pre.point(),
            () -> pre.decoded() ? pre.body() : bodyOf(pre.rawBlock()),
            pre.endorserBlockTxBodies());
    utxoSink.applyDecoded(pre);
    afterApply(pre.point(), balances);
  }

  @Override
  public void rollbackTo(LedgerPoint point) {
    utxoSink.rollbackTo(point);
  }

  @Override
  public AdoptionScope adoptionScope() {
    return utxoSink.adoptionScope();
  }

  @Override
  public void beginReorgBatch() {
    utxoSink.beginReorgBatch();
  }

  @Override
  public void endReorgBatch() {
    utxoSink.endReorgBatch();
  }

  @Override
  public Optional<LedgerPoint> appliedPoint() {
    return utxoSink.appliedPoint();
  }

  @Override
  public boolean realignTo(LedgerPoint resumePoint) {
    return utxoSink.realignTo(resumePoint);
  }

  // ------------------------------------------------------------------------------------------

  private Optional<Balances> beforeApply(
      LedgerPoint point, java.util.function.Supplier<ConwayBlockBody> body, List<byte[]> closure) {
    Optional<LedgerPoint> at = utxoSink.appliedPoint();
    if (at.isPresent() && point.slot() <= at.get().slot()) {
      return Optional.empty(); // the wrapped sink skips a block it already holds
    }
    try {
      ConwayBlockBody b = body.get();
      if (b == null) {
        return Optional.empty();
      }
      return Optional.of(balances(b, closure, TxLevelProjection.active(), parentUtxo));
    } catch (RuntimeException e) {
      com.zw3rk.bean.network.mux.NodeFatal.failIfNodeWide("collateral-fee balance", e);
      LOG.log(
          System.Logger.Level.WARNING,
          "collateral-fee: could not compute the forfeited collateral of block "
              + point
              + " — not recorded; σ quarantines if it needs it: "
              + e);
      return Optional.empty();
    }
  }

  private void afterApply(LedgerPoint point, Optional<Balances> balances) {
    if (balances.isEmpty()) {
      return;
    }
    Balances b = balances.get();
    if (!b.unresolved().isEmpty()) {
      LOG.log(
          System.Logger.Level.WARNING,
          "⚠️ collateral-fee: block "
              + point
              + " has phase-2-invalid transaction(s) whose collateral the UTxO cannot resolve: "
              + b.unresolved()
              + " — bean's UTxO is not the ledger's; no fee recorded for them, σ quarantines");
    }
    if (b.fees().isEmpty()) {
      return;
    }
    try {
      store.record(point.slot(), point.hash(), b.fees());
    } catch (RuntimeException e) {
      // WS81 item 3: a storage failure is node-wide wherever it occurs (upstream
      // Node/RethrowPolicy.hs:55-90); the sink apply also runs on a peer's thread for a fork
      // switch.
      com.zw3rk.bean.network.mux.NodeFatal.failIfNodeWide("collateral-fee record", e);
      LOG.log(
          System.Logger.Level.WARNING,
          "⚠️ collateral-fee: recording block "
              + point
              + " failed — σ quarantines on the missing record: "
              + e);
    }
  }

  private static ConwayBlockBody bodyOf(byte[] rawBlock) {
    BlockView view = BlockView.decode(rawBlock);
    // The same era gate the UTxO sinks apply (SnapshotUtxoLsm.applyBlock): pre-Conway folds
    // nothing.
    return view.isConway() || view.isDijkstra() ? ConwayShapedBody.of(view) : null;
  }

  /**
   * The collateral balance of every phase-2-invalid transaction of {@code body}, walking the block
   * in transaction order exactly as {@link UtxoBlockDiff} folds it, with inputs not created earlier
   * in the block resolved through {@code parentUtxo}. Pure apart from those lookups.
   */
  public static Balances balances(
      ConwayBlockBody body, TxLevelProjection levels, CoinLookup parentUtxo) {
    return balances(body, List.of(), levels, parentUtxo);
  }

  /**
   * {@link #balances(ConwayBlockBody, TxLevelProjection, CoinLookup)} plus, under W42, the closure
   * entries {@link UtxoBlockDiff#of} folds after the ranking-block transactions. Below W42 {@code
   * closure} is ignored: an {@code is_valid = false} entry is refused there and forfeits nothing.
   */
  public static Balances balances(
      ConwayBlockBody body, List<byte[]> closure, TxLevelProjection levels, CoinLookup parentUtxo) {
    // The common block is all-valid: prove it off the already-typed ranking-block flags and the
    // cheap closure-entry probe BEFORE decoding the closure — the discarded decode only runs when
    // a fee is actually forfeited.
    if (noneInvalid(body, closure)) {
      return NONE; // no phase-2-invalid transaction: nothing forfeited (almost every block)
    }
    List<ConwayBlockBody.BlockTransaction> decodedClosure = decodeClosure(closure, levels);
    Map<UtxoKey, Long> created = new HashMap<>();
    Set<UtxoKey> spent = new HashSet<>();
    List<CollateralFeeStore.Fee> fees = new ArrayList<>();
    List<String> unresolved = new ArrayList<>();
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      absorb(bt, levels, created, spent, parentUtxo, fees, unresolved);
    }
    for (ConwayBlockBody.BlockTransaction bt : decodedClosure) {
      absorb(bt, levels, created, spent, parentUtxo, fees, unresolved);
    }
    return new Balances(fees, unresolved);
  }

  /** W42 closure entries, decoded as {@code block_transaction}. Empty below W42. */
  private static List<ConwayBlockBody.BlockTransaction> decodeClosure(
      List<byte[]> closure, TxLevelProjection levels) {
    if (closure == null
        || closure.isEmpty()
        || !LeiosPrototype.active().atLeast(LeiosPrototype.W42)) {
      return List.of();
    }
    List<ConwayBlockBody.BlockTransaction> decoded = new ArrayList<>(closure.size());
    for (byte[] entry : closure) {
      decoded.add(ConwayBlockBody.decodeBlockTransaction(entry, levels));
    }
    return decoded;
  }

  /**
   * Whether every transaction is phase-2-valid: the ranking-block flags are already typed, and each
   * raw closure entry is probed (grammar + flag) without decoding its body or witness set. Every
   * entry is evaluated even past an {@code is_valid == false} one, so malformed CBOR in any entry
   * still throws {@link CborException} exactly as the decode would.
   */
  private static boolean noneInvalid(ConwayBlockBody body, List<byte[]> closure) {
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (!bt.valid()) {
        return false;
      }
    }
    boolean allValid = true;
    if (closure != null
        && !closure.isEmpty()
        && LeiosPrototype.active().atLeast(LeiosPrototype.W42)) {
      for (byte[] entry : closure) {
        // No early exit: a later entry's malformed CBOR must still throw.
        if (!ConwayBlockBody.blockTransactionIsValid(entry)) {
          allValid = false;
        }
      }
    }
    return allValid;
  }

  /** One transaction, ranking block or closure, in the order {@link UtxoBlockDiff#applyTx} uses. */
  private static void absorb(
      ConwayBlockBody.BlockTransaction bt,
      TxLevelProjection levels,
      Map<UtxoKey, Long> created,
      Set<UtxoKey> spent,
      CoinLookup parentUtxo,
      List<CollateralFeeStore.Fee> fees,
      List<String> unresolved) {
    // A hierarchy, or a raw-parts transaction the projection claims: as UtxoBlockDiff.applyTx.
    if (levels.isHierarchy(bt.bodyBytes())
        || (!bt.decoded() && levels.claimsRawParts(bt.bodyBytes(), bt.witnessBytes()))) {
      List<TxLevelProjection.TxLevel> hierarchy;
      try {
        hierarchy = levels.levelsOf(bt.bodyBytes());
      } catch (RuntimeException refused) {
        return; // the UTxO fold skips a refused hierarchy whole (UtxoBlockDiff.applyTx)
      }
      if (bt.valid()) {
        for (TxLevelProjection.TxLevel level : hierarchy) {
          spendAndCreate(level.tx(), level.txId(), created, spent);
        }
      } else {
        TxLevelProjection.TxLevel parent = hierarchy.get(hierarchy.size() - 1);
        forfeit(parent.tx(), parent.txId(), created, spent, parentUtxo, fees, unresolved);
      }
      return;
    }
    if (!bt.decoded()) {
      return; // the UTxO fold skips a body bean cannot decode (UtxoBlockDiff.applyTx)
    }
    // As in UtxoBlockDiff.applyTx: the id is hashed from the body bytes, never trusted from
    // the paired transaction (which fixtures may shorthand).
    byte[] txId = ConwayTx.txId(bt.bodyBytes());
    if (bt.valid()) {
      spendAndCreate(bt.tx(), txId, created, spent);
    } else {
      forfeit(bt.tx(), txId, created, spent, parentUtxo, fees, unresolved);
    }
  }

  private static void spendAndCreate(
      Transaction tx, byte[] txId, Map<UtxoKey, Long> created, Set<UtxoKey> spent) {
    for (Transaction.Input in : tx.inputs()) {
      UtxoKey k = new UtxoKey(in.txIdReadOnly(), in.index());
      created.remove(k);
      spent.add(k);
    }
    List<Transaction.Output> outs = tx.outputs();
    for (int i = 0; i < outs.size(); i++) {
      created.put(new UtxoKey(txId, i), outs.get(i).value().coin());
    }
  }

  private static void forfeit(
      Transaction tx,
      byte[] txId,
      Map<UtxoKey, Long> created,
      Set<UtxoKey> spent,
      CoinLookup parentUtxo,
      List<CollateralFeeStore.Fee> fees,
      List<String> unresolved) {
    Transaction.Collateral col = tx.collateral();
    if (col == null || col.isEmpty()) {
      return; // nothing consumed, nothing forfeited (the UTxO fold does the same)
    }
    Transaction.Output ret = col.returnOutput();
    if (col.inputs().isEmpty()) {
      // No collateral input, so nothing forfeited and nothing for σ to accrue (upstream rejects
      // such a transaction outright, NoCollateralInputs). The UTxO fold still creates a return.
      if (ret != null) {
        created.put(new UtxoKey(txId, tx.outputs().size()), ret.value().coin());
      }
      return;
    }
    long balance = 0;
    boolean resolved = true;
    for (Transaction.Input in : col.inputs()) {
      UtxoKey k = new UtxoKey(in.txIdReadOnly(), in.index());
      Long coin = created.remove(k);
      if (coin == null && !spent.contains(k)) {
        OptionalLong parent = parentUtxo.coinOf(in);
        coin = parent.isPresent() ? parent.getAsLong() : null;
      }
      if (coin == null) {
        resolved = false;
      } else {
        balance = Math.addExact(balance, coin);
      }
      spent.add(k);
    }
    if (ret != null) {
      balance = Math.subtractExact(balance, ret.value().coin());
      created.put(new UtxoKey(txId, tx.outputs().size()), ret.value().coin());
    }
    if (!resolved) {
      unresolved.add(HexFormat.of().formatHex(txId));
      return;
    }
    fees.add(new CollateralFeeStore.Fee(txId, balance));
  }
}
