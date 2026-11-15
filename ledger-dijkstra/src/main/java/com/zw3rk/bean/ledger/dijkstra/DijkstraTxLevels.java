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
package com.zw3rk.bean.ledger.dijkstra;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The Dijkstra implementation of {@link TxLevelProjection} — the object {@code node-app} arms so
 * that {@code consensus}, which may not depend on this module (both are ADR-0009 layer 4), folds a
 * {@code sub_transactions} hierarchy level by level.
 *
 * <p><b>Confined by construction.</b> {@link #isHierarchy} is {@code true} only for a top-level
 * body that carries key 23, so "more than one level" stays that question. The Dijkstra decoder is
 * <em>not</em> a drop-in replacement for the Conway one (it rejects certificate tags 0/1, which
 * Conway and every pre-Dijkstra chain block accept), so a body that does not carry a Dijkstra-only
 * key stays on the Conway path. {@link #foldsAsLevels} is the routing question: key 23, or a
 * single-level body carrying key 24, 25, 26 or 27. Those keys are absent from every Conway body, so
 * sending them through this decoder does not re-judge history. {@link #claimsRawParts} claims every
 * such body, and also a single-level transaction the Conway decoder already refused whose only
 * novelty is a guarding redeemer (from prototype-2026w36) or Plutus V4 witness scripts (from
 * rc-2026w41), and a single-level body whose {@code guards} (key 14) hold a script guard {@code [1,
 * scriptHash]} (M2, in every generation). {@link #judgesRawParts} keeps the witness novelty on the
 * W41 judge and judges the script guard.
 *
 * <p><b>The generation.</b> {@link #INSTANCE} decodes under this process's armed {@code
 * LeiosPrototype} ({@link LeiosPrototype#active()}), read at every call: it is the instance the
 * boot sequence arms. {@link #of(LeiosPrototype)} fixes the generation instead, for a caller that
 * judges a generation it cannot arm ({@link LeiosPrototype#W42} until its rules are all
 * implemented); in production the two decode alike.
 *
 * <p>Stateless and thread-safe; production holds {@link #INSTANCE}.
 *
 * @see DijkstraLedgerValidator#conwayLevels(DijkstraTx.DecodedTransaction)
 */
public final class DijkstraTxLevels implements TxLevelProjection {

  /** The instance of the armed generation, the one the boot sequence arms. */
  public static final DijkstraTxLevels INSTANCE = new DijkstraTxLevels(null);

  /** One instance per fixed generation, so that arming the same one twice is idempotent. */
  private static final Map<LeiosPrototype, DijkstraTxLevels> FIXED = fixedInstances();

  /** The generation this instance decodes under, or {@code null} for the armed one. */
  private final LeiosPrototype fixed;

  private DijkstraTxLevels(LeiosPrototype fixed) {
    this.fixed = fixed;
  }

  private static Map<LeiosPrototype, DijkstraTxLevels> fixedInstances() {
    Map<LeiosPrototype, DijkstraTxLevels> instances = new EnumMap<>(LeiosPrototype.class);
    for (LeiosPrototype generation : LeiosPrototype.values()) {
      instances.put(generation, new DijkstraTxLevels(generation));
    }
    return instances;
  }

  /**
   * The projection that decodes under {@code generation} whatever this process armed. Used where a
   * generation is judged that cannot be armed yet ({@link LeiosPrototype#W42}); the same instance
   * for the same generation.
   */
  public static DijkstraTxLevels of(LeiosPrototype generation) {
    return FIXED.get(java.util.Objects.requireNonNull(generation, "generation"));
  }

  /** The generation this projection decodes under now. */
  public LeiosPrototype generation() {
    return fixed != null ? fixed : LeiosPrototype.active();
  }

  @Override
  public com.zw3rk.bean.ledger.conway.TxAdmissionSeam admissionSeam() {
    return fixed == null ? DijkstraTxAdmission.INSTANCE : DijkstraTxAdmission.of(fixed);
  }

  /** True exactly for a top-level {@code transaction_body} carrying {@code sub_transactions}. */
  @Override
  public boolean isHierarchy(byte[] rawBody) {
    return DijkstraTx.hasSubTransactions(rawBody);
  }

  /**
   * At W42, the redeemers of each sub-transaction, in wire order. Below W42, and for a body that is
   * not a hierarchy, empty: {@code getTotalExUnits} sums the top only until then ({@code 9df9f98c}
   * {@code Dijkstra/Tx.hs:417-422}). A hierarchy this generation cannot decode throws.
   */
  @Override
  public List<WitnessSet.Redeemer> subTransactionRedeemers(byte[] rawBody) {
    if (rawBody == null
        || !generation().atLeast(LeiosPrototype.W42)
        || !DijkstraTx.hasSubTransactions(rawBody)) {
      return List.of();
    }
    DijkstraTransaction body = DijkstraTx.decodeBody(rawBody, generation());
    List<WitnessSet.Redeemer> out = new ArrayList<>();
    for (SubTransaction sub : body.subTransactionsDecoded().orElse(List.of())) {
      WitnessSet typed =
          sub.witnessSet()
              .orElseGet(
                  () -> DijkstraPhase2.Witnesses.of(sub.rawWitnessSet(), generation()).typed());
      out.addAll(typed.redeemers());
    }
    return List.copyOf(out);
  }

  /**
   * True when the fold must use {@link #levelsOf} rather than {@link
   * com.zw3rk.bean.ledger.conway.ConwayTx#decodeBody}: a hierarchy (key 23), or a single-level
   * body carrying key 24, 25, 26 or 27. Key 14 stays on the Conway path. A key at 28 or above is
   * not routed here and stays a refusal.
   */
  @Override
  public boolean foldsAsLevels(byte[] rawBody) {
    return DijkstraTx.hasDijkstraFoldKey(rawBody);
  }

  /**
   * A body {@link #foldsAsLevels} routes (keys 23 to 27), a single-level body holding a script
   * guard in key 14 ({@link #scriptGuardClaim}, every generation), or a single-level transaction whose only
   * Dijkstra novelty is in its witness set, beside a body of Conway's keys alone (0 to 22) and a
   * witness set of keys this generation reads. From {@link LeiosPrototype#W42} that novelty is a
   * guarding redeemer ({@code redeemer_tag} 6) or Plutus V4 witness scripts (key 8). Such a
   * transaction is applied as any other: BBODY runs LEDGERS over every transaction (cardano-ledger
   * pin {@code a8202cd7f3} {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Bbody.hs:358-366}; {@code
   * cardano-ledger-conway-1.22.1.0} {@code :342-345}), and its UTXO spends the inputs and creates
   * the outputs, or takes the collateral ({@code Dijkstra/Rules/Utxo.hs:456-457}; relays {@code
   * :284-285}). Typing tag 6 as {@code GUARD} stays W41 (the 2026-10-14 ruling: no W36 script can
   * validly guard), and {@link #judgesRawParts} keeps phase 1 on that ruling. Claiming the raw
   * parts from W36 is what folds the body the live chain already adopted, instead of leaving a
   * permanent σ hole. A witness key this generation does not read (key 8 before W41, or any key
   * past that) is not claimed: tag 6 must not hide it. A body with a Dijkstra-only key (23 to 27)
   * is claimed by {@link #foldsAsLevels} above, not by this witness rule.
   */
  @Override
  public boolean claimsRawParts(byte[] rawBody, byte[] rawWitnessSet) {
    if (foldsAsLevels(rawBody) || scriptGuardClaim(rawBody, rawWitnessSet)) {
      return true;
    }
    return witnessNoveltyClaim(rawBody, rawWitnessSet, LeiosPrototype.W42);
  }

  /**
   * Phase 1 judges a body {@link #foldsAsLevels} routes, a script guard in key 14 (every
   * generation, {@link #scriptGuardClaim}), and from {@link LeiosPrototype#W42} the
   * same witness novelty {@link #claimsRawParts} folds. Before W41 a guarding redeemer is folded
   * and not judged: {@code requireTypedWitnessSet} still defers the untyped guard, and reporting
   * that deferral would refuse a block the chain already adopted.
   */
  @Override
  public boolean judgesRawParts(byte[] rawBody, byte[] rawWitnessSet) {
    if (foldsAsLevels(rawBody) || scriptGuardClaim(rawBody, rawWitnessSet)) {
      return true;
    }
    return witnessNoveltyClaim(rawBody, rawWitnessSet, LeiosPrototype.W42);
  }

  /**
   * The witness-novelty arm of {@link #claimsRawParts} and {@link #judgesRawParts}, from {@code
   * earliest}. False unless the body is Conway's keys alone and every witness-set key is one this
   * generation reads.
   */
  private boolean witnessNoveltyClaim(
      byte[] rawBody, byte[] rawWitnessSet, LeiosPrototype earliest) {
    LeiosPrototype generation = generation();
    // Tag 6 is recognised in every generation. The fold claims it from W42 (the W36-introduced
    // gate W42 retains): magic-164 adopted one such transaction, and dropping it quarantines
    // forging. The judge claims it only from W41.
    // Key 8 stays unrecognised before W41, so neither gate folds Plutus V4 scripts early, and a
    // witness that also carries a key this generation does not read is not claimed at all.
    if (rawWitnessSet == null
        || !generation.atLeast(earliest)
        || !witnessKeysThisGenerationReads(rawWitnessSet, generation)) {
      return false;
    }
    DijkstraWitnessSet.Novelty novelty = DijkstraWitnessSet.recognise(rawWitnessSet, generation);
    return (novelty == DijkstraWitnessSet.Novelty.GUARDING_REDEEMER
            || novelty == DijkstraWitnessSet.Novelty.PLUTUS_V4_SCRIPTS)
        && conwayBodyKeysOnly(rawBody);
  }

  /**
   * A single-level body of Conway's keys whose {@code guards} (key 14) hold a script guard {@code
   * [1, scriptHash]} (M2). The Conway reader drops that element, so the guard script would be
   * neither required nor run; upstream requires and runs it (see {@link
   * DijkstraTx#hasScriptGuard}). In every generation, {@link LeiosPrototype#NONE} included: the
   * node never decodes a Dijkstra block without {@code --leios} (the intake refuses it), but a
   * replay, tool or test that decodes Dijkstra data unarmed must not drop the guard either. A body
   * or witness set with a key this generation does not read is not claimed here: it stays a
   * refusal.
   */
  private boolean scriptGuardClaim(byte[] rawBody, byte[] rawWitnessSet) {
    LeiosPrototype generation = generation();
    return (rawWitnessSet == null || witnessKeysThisGenerationReads(rawWitnessSet, generation))
        && DijkstraTx.hasScriptGuard(rawBody)
        && conwayBodyKeysOnly(rawBody);
  }

  /** The largest {@code transaction_body} key the Conway decoder reads (key 22, the donation). */
  private static final long LAST_CONWAY_BODY_KEY = 22;

  /**
   * The largest {@code transaction_witness_set} key the Conway decoder reads (key 7, Plutus V3).
   * Key 8 is Plutus V4 and is readable only from {@link LeiosPrototype#W42}.
   */
  private static final long LAST_CONWAY_WITNESS_KEY = 7;

  /** Witness-set key 8, {@code plutus_v4_script}, readable from {@link LeiosPrototype#W42}. */
  private static final long PLUTUS_V4_WITNESS_KEY = 8;

  /** Whether every top-level key of {@code rawBody} is a Conway one; false when it is no map. */
  private static boolean conwayBodyKeysOnly(byte[] rawBody) {
    try {
      CborReader r =
          new CborReader(
              MemorySegment.ofArray(TxPartGrammar.normalize(rawBody, TxPartGrammar.Part.BODY)));
      long n = r.readMapHeader();
      boolean indef = n < 0;
      for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
        long key = r.readUInt();
        if (key < 0 || key > LAST_CONWAY_BODY_KEY) {
          return false;
        }
        r.skipValue();
      }
      return true;
    } catch (RuntimeException notAWellFormedBody) {
      return false;
    }
  }

  /**
   * Whether every top-level key of {@code rawWitnessSet} is one {@code generation} reads. Conway's
   * keys are 0 to 7. Key 8 is readable from W41. Any other key, or a witness set that is not a map,
   * is not claimed: {@link DijkstraWitnessSet#recognise} returns on the first tag-6 redeemer and
   * would otherwise hide the unread key.
   */
  private static boolean witnessKeysThisGenerationReads(
      byte[] rawWitnessSet, LeiosPrototype generation) {
    long last =
        generation.atLeast(LeiosPrototype.W42) ? PLUTUS_V4_WITNESS_KEY : LAST_CONWAY_WITNESS_KEY;
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(rawWitnessSet));
      long n = r.readMapHeader();
      boolean indef = n < 0;
      for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
        long key = r.readUInt();
        if (key < 0 || key > last) {
          return false;
        }
        r.skipValue();
      }
      return true;
    } catch (RuntimeException notAWellFormedWitness) {
      return false;
    }
  }

  /**
   * Sub levels first in wire order, then the parent — {@link
   * DijkstraLedgerValidator#conwayLevels(byte[], DijkstraTransaction)}.
   *
   * <p>The body is decoded with the Dijkstra decoder under this projection's {@link #generation},
   * which is what makes the sub-transaction set, its distinctness rule and the level-aware key sets
   * available at all. A body this decoder refuses, or a hierarchy bean will not fold (a sub-level
   * withdrawal, or sub-level certificates/governance — see {@code conwayLevels}), throws, and the
   * caller counts it exactly as it counts a body it cannot decode.
   */
  @Override
  public List<TxLevel> levelsOf(byte[] rawBody) {
    return DijkstraLedgerValidator.conwayLevels(
        rawBody, DijkstraTx.decodeBody(rawBody, generation()));
  }

  /**
   * The Dijkstra decoder's verdict on a block transaction the Conway decoder refused: the whole
   * transaction as {@code decodeDijkstraTopTxInBlock} reads it (cardano-ledger {@code a8202cd7f3},
   * {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:167-173}, each transaction of a
   * block body through it, {@code Dijkstra/BlockBody/Internal.hs:198-201}), as far as bean's
   * Dijkstra decoder goes.
   *
   * <p>The body is decoded at the top level under this projection's {@link #generation}, and every
   * field {@link DijkstraTransaction} keeps raw is decoded too: the guards (key 14), the
   * sub-transactions (key 23: each sub body at the sub level, each sub witness set), and keys 24 to
   * 27. Then the witness set is typed ({@link DijkstraTx#typeWitnessSet}) through the single
   * authoritative W42 witness-set decoder. The first refusal propagates, and {@code
   * ConwayBlockBody} refuses the block with it.
   *
   * <p>Decode only. A hierarchy {@link #levelsOf} will not fold (a sub-level withdrawal, sub-level
   * certificates or governance) decodes, so it returns normally here and the fold sites count it.
   * The auxiliary data is not read here: the transaction-part walk has typed it by the time a body
   * reaches this method ({@code TxPartGrammar}).
   */
  @Override
  public void requireEraDecodes(
      byte[] rawBody, byte[] rawWitnessSet, RuntimeException conwayRefusal) {
    LeiosPrototype generation = generation();
    DijkstraTransaction body = DijkstraTx.decodeBody(rawBody, generation);
    decodeRawFields(body);
    // Each sub-transaction: its body at the sub level and its witness set (SubTransaction), then
    // the fields its body keeps raw.
    body.subTransactionsDecoded()
        .ifPresent(subs -> subs.forEach(sub -> decodeRawFields(sub.body())));
    // The witness set is typed under W42, not under this projection's generation: a Dijkstra block
    // is a W42 block by era, so its guarding redeemers and key-8 scripts are fields (decoder
    // version 12), whatever the process default is. Typing them at an earlier generation would
    // refuse a block the Dijkstra network accepts.
    DijkstraTx.typeWitnessSet(rawWitnessSet, LeiosPrototype.W42);
  }

  /**
   * {@link #requireEraDecodes(byte[], byte[], RuntimeException)} over an already-decoded
   * transaction: the body is not decoded again, only its Dijkstra-only fields (and each
   * sub-transaction's) are. The witness set is typed only when the transaction's own decode left it
   * empty: a successful Conway decode already judged it, while an empty one still needs the
   * novelty-or-malformed verdict (a genuinely malformed set throws here, exactly as above).
   */
  void requireEraDecodes(DijkstraTx.DecodedTransaction decoded) {
    requireEraDecodesAndSubs(decoded);
  }

  /**
   * As {@link #requireEraDecodes(DijkstraTx.DecodedTransaction)}, returning the decoded
   * sub-transactions: admission hands them to the validator directly instead of re-reading them off
   * the body.
   */
  List<SubTransaction> requireEraDecodesAndSubs(DijkstraTx.DecodedTransaction decoded) {
    DijkstraTransaction body = decoded.body();
    decodeRawFields(body);
    List<SubTransaction> subs = body.subTransactionsDecoded().orElse(List.of());
    subs.forEach(sub -> decodeRawFields(sub.body()));
    if (decoded.witnessSet().isEmpty()) {
      DijkstraTx.typeWitnessSet(decoded.rawWitnessSet(), generation());
    }
    return subs;
  }

  /**
   * One level of a transaction with its sub-transaction index: empty for the top-level transaction,
   * {@code i} for the sub-transaction at position {@code i} of {@code sub_transactions} (and that
   * sub-transaction, with its witness set).
   */
  public record IndexedLevel(
      DijkstraTransaction body, OptionalLong subTxIx, Optional<SubTransaction> subTransaction) {}

  /**
   * The levels of a top-level body with their index, sub levels first in wire order and then the
   * parent ({@link #levelsOf}'s order). The index is what the Plutus V4 {@code TxInfo} threads as
   * {@code txInfoSubTxIx}: cardano-ledger {@code 505fa722} numbers the sub-transactions {@code
   * zipWith … [TxIx 0 ..] (toList (txBody ^. subTransactionsTxBodyL))} ({@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:134-139}, the {@code OMap} in wire order) and
   * gives each its {@code LedgerSubTxInfo txIx}; the top level is {@code LedgerTopTxInfo}, {@code
   * Nothing} ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:615-618}). A body
   * without sub-transactions is one level, the top.
   */
  public static List<IndexedLevel> indexedLevels(DijkstraTransaction top) {
    List<IndexedLevel> levels = new ArrayList<>();
    List<SubTransaction> subs = top.subTransactionsDecoded().orElse(List.of());
    for (int i = 0; i < subs.size(); i++) {
      levels.add(
          new IndexedLevel(subs.get(i).body(), OptionalLong.of(i), Optional.of(subs.get(i))));
    }
    levels.add(new IndexedLevel(top, OptionalLong.empty(), Optional.empty()));
    return levels;
  }

  /** Decode the Dijkstra-only fields a {@link DijkstraTransaction} keeps as raw CBOR. */
  private static void decodeRawFields(DijkstraTransaction body) {
    body.guardsDecoded();
    body.requiredTopLevelGuardsDecoded();
    body.directDepositsDecoded();
    body.accountBalanceIntervalsDecoded();
    body.startingAccountBalanceIntervalsDecoded();
  }

  @Override
  public String toString() {
    return fixed == null ? "DijkstraTxLevels" : "DijkstraTxLevels(" + fixed + ")";
  }
}
