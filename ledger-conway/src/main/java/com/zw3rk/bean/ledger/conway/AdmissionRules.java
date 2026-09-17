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
package com.zw3rk.bean.ledger.conway;

/**
 * The phase-1 <b>admission rules</b> — the UTXO predicates a transaction body must satisfy on its
 * own, before conservation is computed and before anything is applied. Each is a pure function of
 * the decoded body plus the validator's fixed {@link ProtocolParams} / network id: it reads no UTxO
 * entry, no certificate state and no governance state, and mutates nothing.
 *
 * <p><b>Why this interface exists.</b> Conway runs this set inline inside {@code
 * LedgerValidator.applyTransaction} / {@code applyBlockTransaction}, between the phase-2 split and
 * value conservation. Dijkstra cannot call either of those: a transaction carrying {@code
 * sub_transactions} (body key 23) conserves value in the <em>aggregate</em> across its levels, so
 * driving a level through {@code applyTransaction} would impose per-level conservation and
 * false-reject a well-formed hierarchy. Before this seam existed {@code DijkstraLedgerValidator}
 * therefore <em>mirrored</em> five of these rules — copied bodies, kept in step only by a 494-line
 * {@code Phase1RuleMirrorAgreementTest} that had already caught one real over-acceptance drift (the
 * withdrawal half of the network rule, {@code Regression_dry6_wrong_network_withdrawal}). This
 * interface is the seam that test's javadoc asked for, so the mirror could be deleted rather than
 * policed.
 *
 * <p><b>Seed of the future {@code ledger-api}.</b> ADR-0012 §Decision-2 anticipates "a thin {@code
 * ledger-api} module + {@code ledger-conway} / {@code ledger-dijkstra} siblings — to be confirmed",
 * and defers it. Until it is confirmed the seam lives here, in the module that owns the rules and
 * that {@code ledger-dijkstra} already depends on; no new module, no new dependency edge. When the
 * era split is taken, THIS is the type that moves: it is deliberately named by the rule family it
 * exposes and carries no Conway-only concept in its signatures.
 *
 * <p><b>What is deliberately NOT here.</b> The seam is the set that is decidable from the body
 * alone, so a caller cannot use it to skip anything stateful:
 *
 * <ul>
 *   <li><b>fee and size</b> ({@code validateFeeTooSmallUTxO} / {@code validateMaxTxSizeUTxO}) need
 *       the transaction's serialized size, which the two eras compute differently — Dijkstra
 *       charges a canonical 3-element envelope regardless of the submitted arity. They keep their
 *       own caller-supplies-the-size seam, {@link LedgerValidator#requireFeeAndSize}.
 *   <li><b>inputs and witnessing</b> (UTXO existence + the whole UTXOW family) need the UTxO view
 *       and already have a public seam, {@link LedgerValidator#requireInputsAndWitnesses}.
 *   <li><b>the validity interval</b> needs the containing slot: {@link
 *       LedgerValidator#requireValidityInterval}.
 *   <li><b>the parent-state rules</b> (pool-registration conservation, proposal deposits, voter
 *       roles) need live ledger state: {@link LedgerValidator#requireParentStateRules}.
 *   <li><b>certificate deposits</b> are a CERTS/DELEG rule, not a UTXO one.
 * </ul>
 *
 * <p><b>Ordering within the set is free.</b> Every rule here is a pure predicate over immutable
 * decode state and no validator state mutates until all of them have passed, so they commute for
 * accept/reject and for the post-state. Order decides only which reason surfaces first on a
 * multi-violation transaction — and upstream's STS accumulates every failure, so the relative order
 * of two rejections is unconstrained there too. That is why Conway's three internal call sites may
 * run them in three different orders without the verdicts diverging.
 *
 * @see LedgerValidator
 */
public interface AdmissionRules {

  /**
   * The rules whose subject is what the body <em>produces</em> — its outputs and its declared
   * network — and which therefore bind on <b>every</b> body that produces outputs. Conway has one
   * such body per transaction; a Dijkstra hierarchy has one per level, and cardano-ledger runs the
   * same four reference rules at both ({@code Dijkstra/Rules/Utxo.hs dijkstraUtxoTransition} for
   * the top level, {@code Dijkstra/Rules/SubUtxo.hs dijkstraSubUtxoTransition} for each sub level):
   *
   * <ul>
   *   <li>{@code Babbage.validateOutputTooSmallUTxO} — every output holds at least {@code (160 +
   *       serializedSize) * coinsPerUtxoByte} ({@code BabbageOutputTooSmallUTxO});
   *   <li>{@code Alonzo.validateOutputTooBigUTxO} — no output's value serializes beyond {@code
   *       maxValueSize} ({@code OutputTooBigUTxO});
   *   <li>{@code Shelley.validateWrongNetwork} plus {@code validateWrongNetworkWithdrawal} — every
   *       output address, every withdrawal reward account and the collateral return output are on
   *       the configured network ({@code WrongNetwork});
   *   <li>{@code Alonzo.validateWrongNetworkInTxBody} — the body's declared {@code network_id} (key
   *       15), when present, is the configured network.
   * </ul>
   *
   * <p>It also carries bean's own structural address check (DEF-03 / W-2): a newly created output
   * address must decode to a well-formed shape. That is not an upstream predicate, but it is part
   * of the set Conway enforces at admission, and a per-level caller that skipped it would accept a
   * malformed address the single-level path rejects — the exact asymmetry this seam exists to
   * prevent.
   *
   * <p>A rule whose parameter is absent (no {@link ProtocolParams}, no configured network) is a
   * no-op, as on the Conway path.
   *
   * @throws ValidationException on the first violated rule
   */
  void requireOutputRules(Transaction tx);

  /**
   * The rules whose subject is the <b>whole transaction</b>: budget caps that bind once, at the top
   * level, however many bodies the transaction carries.
   *
   * <ul>
   *   <li>{@code Alonzo.validateExUnitsTooBigUTxO} — the redeemers' summed execution units stay
   *       within {@code maxTxExUnits} in both dimensions. This one is also the cheap gate that must
   *       precede phase-2 evaluation, which runs each redeemer inside its
   *       <em>attacker-declared</em> budget (LED-1 / C2 / POOL-02);
   *   <li>{@code Alonzo.validateTooManyCollateralInputs} — at most {@code maxCollateralInputs}
   *       collateral inputs.
   * </ul>
   *
   * <p>{@code dijkstraSubUtxoTransition} omits both at the sub level, and the collateral rule has
   * no sub-level subject to omit: a {@code sub_transaction_body} carries no collateral at all (keys
   * 13/16/17, like the fee at key 2, are refused by presence at decode).
   *
   * @throws ValidationException on the first violated rule
   */
  void requireTransactionCaps(Transaction tx, WitnessSet witnessSet);
}
