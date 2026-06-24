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
package com.zw3rk.bean.sentry.validator;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The deep dry-run validator's <b>live ledger state</b> (ADR-0023, foundation #86): a real,
 * resolvable UTxO + the current protocol parameters at the chain tip, against which a captured
 * transaction is judged by the full Conway rules.
 *
 * <p>The UTxO is a single {@link LsmUtxoStore} holding <em>Conway TxOut bytes</em> end-to-end — its
 * oldest run is bootstrapped from a Mithril snapshot ({@link SnapshotUtxoScan}) and post-snapshot
 * activity (the winning chain's creates/spends) lands in the memtable + newer runs, so the heap
 * stays bounded to the volatile window however long it runs (ADR-0022). A lookup ({@link #resolve})
 * is therefore overlay-first-then-base for free — the store merges its layers — and the bytes it
 * returns decode uniformly via {@link ConwayTx#decodeTxOutEntry}, whether they came from the
 * snapshot (re-encoded MemPack→Conway at scan time) or a followed block (raw outputs).
 *
 * <p><b>Quarantine (ADR-0023).</b> This view is read-only with respect to the network: it is fed by
 * the captured/winning-chain feed and never admits, diffuses, or forges anything. {@link
 * #applyBlock} mirrors the node's canonical {@code SnapshotUtxo} application (spend inputs, create
 * outputs; a phase-2-invalid tx consumes its collateral and emits its collateral return) so the
 * evolved set matches the node's — the cross-check oracle (#76) is the standing guard against
 * divergence.
 *
 * <p><b>Threading.</b> Single-writer: {@link #applyBlock} is the sole mutator (serialized here),
 * matching {@link LsmUtxoStore}'s contract. The validator applies a block then validates against
 * the resulting tip on the same thread, so reads never race a half-applied block.
 */
public final class LiveLedgerState implements AutoCloseable {

  private final LsmUtxoStore utxo;
  private final ProtocolParams pparams;
  private final String pparamsHash; // Blake2b-256 of the on-chain pparams CBOR, lowercase hex
  private LedgerPoint tip; // the chain point this UTxO is current at (may be the snapshot point)

  /**
   * Wrap an already-bootstrapped UTxO store + protocol parameters. The store's oldest run is the
   * snapshot; {@code basePoint} is the snapshot's chain point (the tip until blocks are applied).
   * The injectable form is what {@link SnapshotUtxoScan}-based bootstrap and the unit tests share.
   *
   * @param utxo the off-heap UTxO (Conway TxOut bytes), owned by this state and closed by {@link
   *     #close()}
   * @param pparams the deployed protocol parameters at the tip
   * @param pparamsRaw the on-chain pparams CBOR the {@link #protocolParamsHash()} is taken over
   *     (the bytes a verdict row records, so a reject is attributable to an exact parameter set)
   * @param basePoint the chain point the UTxO is current at, or {@code null} at origin
   */
  public LiveLedgerState(
      LsmUtxoStore utxo, ProtocolParams pparams, byte[] pparamsRaw, LedgerPoint basePoint) {
    this.utxo = utxo;
    this.pparams = pparams;
    this.pparamsHash = HexFormat.of().formatHex(Blake2b.hash256(pparamsRaw.clone()));
    this.tip = basePoint;
  }

  /**
   * Bootstrap a live state from a node ledger snapshot directory (its {@code state} file + UTxO
   * {@code tables}). The UTxO is scanned off-heap into a fresh {@link LsmUtxoStore} under {@code
   * lsmDir} ({@link SnapshotUtxoScan}); the protocol parameters + their raw CBOR (for the verdict
   * hash) and the chain point come from the snapshot state ({@link SnapshotLoader}). The snapshot
   * is the one a co-located bean node produced and already verified (ADR-0013/0014); this side-car
   * does not re-verify it.
   *
   * @param snapshotDir the snapshot directory ({@code state} + {@code tables}/{@code tables/tvar})
   * @param networkId 0 testnet / 1 mainnet (to reconstruct compact ada-only addresses)
   * @param lsmDir a fresh working directory for the off-heap UTxO store
   */
  public static LiveLedgerState bootstrap(Path snapshotDir, int networkId, Path lsmDir)
      throws IOException {
    Path stateFile = snapshotDir.resolve("state");
    if (!Files.isRegularFile(stateFile)) {
      throw new NoSuchFileException("no snapshot state file at " + stateFile);
    }
    byte[] stateBytes = Files.readAllBytes(stateFile);
    LedgerPoint point = SnapshotLoader.loadChainPoint(stateBytes); // null at origin
    ProtocolParams pparams = SnapshotLoader.loadProtocolParams(stateBytes);
    byte[] pparamsRaw = SnapshotLoader.rawProtocolParams(stateBytes);
    Path tables = resolveTables(snapshotDir);
    long baseSlot = point != null ? point.slot() : 0;
    LsmUtxoStore utxo = SnapshotUtxoScan.bootstrap(tables, networkId, lsmDir, baseSlot);
    return new LiveLedgerState(utxo, pparams, pparamsRaw, point);
  }

  /**
   * Resolve the snapshot's UTxO tables file: {@code tables/tvar} (UTxO-HD) or a flat {@code
   * tables}.
   */
  private static Path resolveTables(Path snapshotDir) throws IOException {
    Path tvar = snapshotDir.resolve("tables").resolve("tvar");
    if (Files.isRegularFile(tvar)) {
      return tvar;
    }
    Path flat = snapshotDir.resolve("tables");
    if (Files.isRegularFile(flat)) {
      return flat;
    }
    throw new NoSuchFileException(
        "no UTxO tables file under " + snapshotDir + " (expected tables/tvar or tables)");
  }

  // ------------------------------------------------------------------ resolve

  /**
   * Resolve an input to its unspent output, or empty if it is spent or was never in the captured
   * window. Empty does <em>not</em> distinguish "spent" from "unknown" — both mean the input does
   * not resolve <em>at this tip</em>, which is exactly the phase-1 "input not found" signal.
   */
  public Optional<UtxoEntry> resolve(Transaction.Input in) {
    return utxo.get(in.txId(), in.index()).map(ConwayTx::decodeTxOutEntry);
  }

  /**
   * Resolve a set of inputs to a {@code Map<Input, UtxoEntry>} of those that resolve — the exact
   * shape {@link com.zw3rk.bean.ledger.conway.LedgerValidator} / {@code Phase2Validator}
   * consume. Inputs that do not resolve are simply absent from the map (the caller treats a missing
   * input as a reject-at-tip).
   */
  public Map<Transaction.Input, UtxoEntry> resolveInputs(Collection<Transaction.Input> inputs) {
    Map<Transaction.Input, UtxoEntry> resolved = new LinkedHashMap<>(inputs.size());
    for (Transaction.Input in : inputs) {
      resolve(in).ifPresent(e -> resolved.put(in, e));
    }
    return resolved;
  }

  /** The deployed protocol parameters at the current tip. */
  public ProtocolParams protocolParams() {
    return pparams;
  }

  /**
   * Blake2b-256 (lowercase hex) of the on-chain protocol-params CBOR — the verdict's pparams tag.
   */
  public String protocolParamsHash() {
    return pparamsHash;
  }

  /** The chain point the UTxO is current at, or empty at origin. */
  public Optional<LedgerPoint> tip() {
    return Optional.ofNullable(tip);
  }

  // ------------------------------------------------------- block application

  /**
   * Evolve the UTxO by a followed winning-chain block (raw block bytes). Conway-only; non-Conway
   * blocks are ignored. Idempotent per chain point: a block at or before the current tip is a
   * no-op, so a re-delivery after a transient follow failure cannot double-spend / double-create.
   */
  public synchronized void applyBlock(LedgerPoint point, byte[] rawBlock) {
    BlockView view = BlockView.decode(rawBlock);
    if (!view.isConway()) {
      return; // we evolve only the Conway tip
    }
    if (tip != null && point.slot() <= tip.slot()) {
      return; // already applied this (or a later) point — idempotent
    }
    ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      applyTx(bt.bodyBytes(), bt.valid(), point.slot());
    }
    tip = point;
  }

  /**
   * Evolve the UTxO by a followed block, deriving its chain point from the block header (the
   * convenience the live feed uses, where the block carries its own point). Conway-only.
   */
  public synchronized void applyBlock(byte[] rawBlock) {
    BlockView view = BlockView.decode(rawBlock);
    if (!view.isConway()) {
      return;
    }
    applyBlock(new LedgerPoint(view.header().slot(), view.headerHash()), rawBlock);
  }

  /**
   * Evolve the UTxO by a single transaction's raw body (spend inputs, create outputs; a
   * phase-2-invalid tx consumes its collateral and emits its collateral return at index = the
   * number of regular outputs — the Babbage rule, identical to the node's {@code SnapshotUtxo}).
   * Does <em>not</em> move the tip — the caller advances it ({@link #advanceTip}) after a block's
   * txs. Enables per-tx validate-then-apply replay (the #76 oracle), where a later tx in a block
   * can spend an earlier one's output.
   */
  public synchronized void applyTx(byte[] rawBody, boolean valid, long slot) {
    byte[] txId = ConwayTx.txId(rawBody);
    Transaction tx = ConwayTx.decodeBody(rawBody);
    if (valid) {
      for (Transaction.Input in : tx.inputs()) {
        utxo.delete(in.txId(), in.index(), slot);
      }
      List<byte[]> outs = ConwayTx.rawOutputs(rawBody);
      for (int i = 0; i < outs.size(); i++) {
        utxo.put(txId, i, outs.get(i), slot);
      }
    } else {
      Transaction.Collateral col = tx.collateral();
      if (col != null && !col.isEmpty()) {
        for (Transaction.Input in : col.inputs()) {
          utxo.delete(in.txId(), in.index(), slot);
        }
        byte[] ret = ConwayTx.rawCollateralReturn(rawBody);
        if (ret != null) {
          utxo.put(txId, tx.outputs().size(), ret, slot);
        }
      }
    }
  }

  /** Advance the tip forward to {@code point} (a no-op if it is not strictly ahead). */
  public synchronized void advanceTip(LedgerPoint point) {
    if (tip == null || point.slot() > tip.slot()) {
      tip = point;
    }
  }

  @Override
  public void close() throws IOException {
    utxo.close();
  }
}
