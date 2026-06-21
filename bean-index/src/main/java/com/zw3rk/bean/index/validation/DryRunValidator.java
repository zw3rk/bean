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
package com.zw3rk.bean.index.validation;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.OverlayUtxoMap;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Map;

/**
 * Labels a captured transaction <b>accept / reject at a tip</b> by replaying it through bean's real
 * Conway phase-1 rules ({@link LedgerValidator}) <em>without propagating it</em> — the quarantined
 * dry-run validator of Workstream D (lode/plan/bean-sentry-enrichment-design.md §D). The
 * adversarial-detection payoff: catch malformed / conflicting / expired txs and trace their entry
 * point, by labelling each captured tx with what a real node would do <em>at this tip</em>.
 *
 * <h2>Quarantine (the critical non-contamination rule, design §D.2)</h2>
 *
 * Every {@link #validateDryRun} call wraps the base UTxO in an ephemeral {@link OverlayUtxoMap} — a
 * per-call, non-shared view whose writes (the validator's spends/produces) land only on a throwaway
 * heap overlay and are discarded when the call returns. The base map handed to the constructor is
 * <b>never written back</b>. Consequently:
 *
 * <ul>
 *   <li>this validator is <b>never wired to mempool diffusion / N2N propagation</b> — it is a pure
 *       label-producing function over CBOR;
 *   <li>two concurrent dry-runs over the same base never see each other's tentative writes (each
 *       has its own overlay);
 *   <li>a dry run can never contaminate a real mempool or reach the network.
 * </ul>
 *
 * <h2>"Reject" means at this tip — never invalid-everywhere (design §D)</h2>
 *
 * A {@link ValidationResult.Reject} is a <em>signal relative to {@code tip}</em>, not a verdict.
 * The same tx may accept once the UTxO catches up (an input it spends is created) or at a later
 * tip, and may reject again if a competing tx spends its inputs first. A reject is therefore never
 * a gate and never dropped — it is fed to analytics carrying the {@code tip} it was judged at. The
 * result records the {@code tip} + {@code network} on both arms so a downstream consumer always
 * reads it as "result, at T".
 *
 * <h2>Phase-2 (Plutus) is deferred (design §D.3)</h2>
 *
 * {@link LedgerValidator}'s phase-2 evaluation is deferred-authorized until M5 enforcement lands,
 * so phase-2 scripts pass and an {@code Accept} is a <b>phase-1 accept</b> (phase-2-deferred), not
 * a full accept. When phase-2 enforcement is wired into the validator this label tightens with no
 * API change here.
 *
 * <p><b>Infra-gated (deliberately not built here, design §D status note):</b> fetching the live tip
 * + protocol parameters over N2C {@code LocalStateQuery}; loading / syncing a real UTxO snapshot to
 * back the base map; and the continuous capture → validate → spool-into-ClickHouse loop. This class
 * is the buildable, pure seam — given a UTxO map, pparams, a network id, a slot-time and a tx's
 * CBOR, it returns a labelled {@link ValidationResult}.
 *
 * <p><b>Thread safety:</b> the base map is read-only from this validator's perspective (never
 * mutated — see Quarantine), so a single {@code DryRunValidator} may be shared across threads as
 * long as the base map itself is safe for concurrent reads. Each {@link #validateDryRun} call
 * builds its own overlay + {@link LedgerValidator}, so there is no shared mutable validation state.
 */
public final class DryRunValidator {

  private final Map<Transaction.Input, UtxoEntry> base;
  private final ProtocolParams pparams; // null => skip the fee/size/min-UTxO checks
  private final int networkId; // -1 => skip the network-id check
  private final SlotTime slotTime; // null => phase-2 validRange emits raw slots (legacy/tests)

  /**
   * Construct over the base UTxO the dry runs validate against — the same shape {@link
   * LedgerValidator} takes. The base is <b>never mutated</b> (see the class doc's Quarantine
   * section); it is read through a fresh per-call overlay.
   *
   * @param utxo the base UTxO map (typically a tip snapshot view); read-only here
   * @param pparams the protocol parameters, or {@code null} to skip fee/size/min-UTxO rules
   * @param networkId the expected network id (0 testnet, 1 mainnet), or {@code -1} to skip
   * @param slotTime the network slot→POSIX mapping for phase-2 validRange, or {@code null}
   */
  public DryRunValidator(
      Map<Transaction.Input, UtxoEntry> utxo,
      ProtocolParams pparams,
      int networkId,
      SlotTime slotTime) {
    this.base = utxo;
    this.pparams = pparams;
    this.networkId = networkId;
    this.slotTime = slotTime;
  }

  /**
   * Dry-run {@code txCbor} against the base UTxO at {@code tip}, labelling it accept / reject. The
   * base UTxO is never mutated (an ephemeral {@link OverlayUtxoMap} absorbs the validator's
   * writes).
   *
   * <ol>
   *   <li>decode the standalone Conway tx CBOR — a decode failure is a {@code Reject} reason
   *       starting {@code "malformed transaction: …"}, with no structured error (it is not a
   *       modelled ledger predicate failure);
   *   <li>run phase-1 {@link LedgerValidator#applyTransaction} over the quarantine overlay;
   *   <li>success → {@link ValidationResult.Accept}; a {@link ValidationException} → {@link
   *       ValidationResult.Reject} carrying its message and its structured {@link
   *       com.zw3rk.bean.ledger.conway.ConwayApplyTxErr} (when modelled).
   * </ol>
   *
   * The returned reject (if any) is <b>relative to {@code tip}</b>: a reject at tip T1 does not
   * imply a reject at T2 — never treat it as a permanent verdict, and never drop it (design §D).
   */
  public ValidationResult validateDryRun(byte[] txCbor, LedgerPoint tip, String network) {
    // Step 1: decode. A standalone Conway tx is [body, witness_set, is_valid, auxiliary_data/null];
    // decode failures (malformed/truncated CBOR, wrong shape) surface as a RuntimeException from
    // the
    // codec — we catch it and label the tx malformed rather than letting it crash the dry run. The
    // tx id is unknown for an undecodable tx, so it is recorded as empty bytes.
    Mempool.Tx decoded;
    try {
      decoded = Mempool.Tx.decode(txCbor);
    } catch (RuntimeException decodeFailure) {
      return ValidationResult.reject(
          new byte[0], tip, network, "malformed transaction: " + decodeFailure.getMessage());
    }

    byte[] txId = decoded.transaction().txId();

    // Step 2: QUARANTINE. Wrap the base in a per-call overlay so the validator's spends/produces
    // land
    // only on a throwaway heap view; the base is never written back, so this dry run cannot
    // contaminate a real mempool or be diffused. A fresh overlay per call also isolates concurrent
    // dry-runs from each other's tentative writes.
    OverlayUtxoMap quarantine = new OverlayUtxoMap(base);
    LedgerValidator validator = new LedgerValidator(quarantine, pparams, networkId, slotTime);

    // Step 3: replay phase-1. Accept on clean application; map a ledger predicate failure to a
    // Reject carrying the message + the structured ApplyTxErr (when bean models one, e.g.
    // BadInputsUtxo / FeeTooSmall). The reject is a signal AT THIS TIP — never invalid-everywhere.
    try {
      validator.applyTransaction(decoded.transaction(), decoded.witnessSet());
      return ValidationResult.accept(txId, tip, network);
    } catch (ValidationException rejected) {
      return ValidationResult.reject(
          txId, tip, network, rejected.getMessage(), rejected.structuredError());
    }
  }
}
