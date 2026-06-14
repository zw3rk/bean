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

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.OverlayUtxoMap;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.Witnessing;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Phase-1 validation of an <b>adopted</b> block's transactions against the live UTxO — the
 * follow-path complement to the mempool's admission validation (CONS-2). The follow loop currently
 * applies a followed block's UTxO diffs without re-checking witnesses / value conservation /
 * inputs; a malicious peer (absent header validation, CONS-1) could thereby get bean to adopt a
 * block whose transactions the network rejects.
 *
 * <p><b>Mode.</b> This runs in {@code monitor} mode by default: it <em>detects and reports</em>
 * divergences (each tx in an adopted block that bean's phase-1 would reject) without blocking
 * adoption, so an operator/soak can confirm bean's phase-1 agrees with the network on real blocks
 * before {@code enforce} mode (reject the block) is switched on. Enforcing before that confirmation
 * risks halting the node on a valid block if any phase-1 rule here is subtly stricter than the
 * network (e.g. a check that depends on ledger state bean does not yet track — see TX-5/6/7); the
 * known reject-divergences (e.g. pool-registration conservation, TX-11) have been removed, and the
 * checks that depend on untracked state degrade gracefully, but a live cross-check is the gate for
 * enforcement.
 *
 * <p>Validation is read-only: it runs over a throwaway {@link OverlayUtxoMap} layered on the live
 * view, never mutating it (the actual application stays the {@code BlockSink}'s job). Plutus {@code
 * is_valid} is trusted here (bean cannot run phase-2 yet), which is only sound once header
 * validation (CONS-1) guarantees the block was legitimately produced.
 */
public final class BlockValidator {

  private static final HexFormat HEX = HexFormat.of();

  private final Map<Transaction.Input, UtxoEntry> liveView;
  private final ProtocolParams pparams;
  private final int networkId;
  private final boolean enforce;

  /** Monitor mode (log divergences, never block adoption). */
  public BlockValidator(
      Map<Transaction.Input, UtxoEntry> liveView, ProtocolParams pparams, int networkId) {
    this(liveView, pparams, networkId, false);
  }

  public BlockValidator(
      Map<Transaction.Input, UtxoEntry> liveView,
      ProtocolParams pparams,
      int networkId,
      boolean enforce) {
    this.liveView = liveView;
    this.pparams = pparams;
    this.networkId = networkId;
    this.enforce = enforce;
  }

  public boolean enforcing() {
    return enforce;
  }

  /**
   * The phase-1 divergences in {@code body} as applied at {@code slot}: each entry is a transaction
   * the network included but bean's phase-1 would reject (txid + reason). Empty means bean agrees.
   * Does not mutate the live view.
   */
  public List<String> divergences(long slot, ConwayBlockBody body) {
    LedgerValidator validator =
        new LedgerValidator(new OverlayUtxoMap(liveView), pparams, networkId);
    validator.beginBlock();
    // T2: verify every transaction's vkey witnesses in ONE parallel batch up front. Witness
    // verification is pure (a signature over the txid), independent of the sequential UTxO
    // application, and CPU-heavy at block scale (hundreds–thousands of Ed25519 verifies). When all
    // pass, the per-tx UTXOW path skips the redundant serial re-verify (~4× faster on a busy block;
    // WitnessVerifyBench). When any fails, this stays false and the per-tx loop below runs the
    // verify itself, recording exactly which transaction diverged — so behaviour is unchanged.
    List<Witnessing.TxWitnesses> witnessBatch = new ArrayList<>();
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      witnessBatch.add(new Witnessing.TxWitnesses(bt.tx(), bt.witnessSet()));
    }
    validator.setVkeyWitnessesPreVerified(Witnessing.allVkeyWitnessesValid(witnessBatch));
    List<String> out = new ArrayList<>();
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      try {
        validator.applyBlockTransaction(bt, slot);
      } catch (ValidationException rejected) {
        out.add(HEX.formatHex(bt.tx().txId()) + ": " + rejected.getMessage());
      }
    }
    validator.endBlock();
    return out;
  }

  /**
   * Check an adopted block: in monitor mode, log any divergences and return {@code true} (allow
   * adoption); in enforce mode, throw {@link ValidationException} on the first divergence so the
   * follower rejects the block. Returns {@code true} when bean's phase-1 agrees with the network.
   */
  public boolean check(long slot, ConwayBlockBody body) {
    List<String> divergences = divergences(slot, body);
    if (divergences.isEmpty()) {
      return true;
    }
    System.err.println(
        "⚠ block phase-1 divergence at slot "
            + slot
            + " ("
            + divergences.size()
            + " tx"
            + (divergences.size() == 1 ? "" : "s")
            + (enforce ? ", REJECTING" : ", monitor-only")
            + "): "
            + String.join("; ", divergences));
    if (enforce) {
      throw new ValidationException("adopted block fails phase-1 at slot " + slot);
    }
    return false;
  }
}
