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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxAdmissionSeam;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The Dijkstra implementation of {@link TxAdmissionSeam}: judges a Dijkstra hierarchy (key 23),
 * guard (tag 6 / script-hash guard credential), or PlutusV4 script (key 8) transaction with phase 1
 * ({@link DijkstraLedgerValidator}) and phase 2 ({@link DijkstraPhase2}) against the mempool's
 * working UTxO under {@link LeiosPrototype#W41}.
 *
 * <p><b>Single generation switch.</b> {@link #EARLIEST_ADMISSION_GENERATION} and {@link
 * #admitsIn(LeiosPrototype)} concentrate the generation gate in one decision: generations before
 * {@link LeiosPrototype#W41} ({@link LeiosPrototype#W35} and {@link LeiosPrototype#W36}) return
 * {@code false}, leaving Conway, W35, and W36 mempool admission completely unchanged.
 */
public final class DijkstraTxAdmission implements TxAdmissionSeam {

  /**
   * The single generation switch for Dijkstra mempool admission. Lowering or raising this constant
   * switches another generation on or off in one place.
   */
  public static final LeiosPrototype EARLIEST_ADMISSION_GENERATION = LeiosPrototype.W41;

  /** Process-wide instance reading {@link LeiosPrototype#active()} at each call. */
  public static final DijkstraTxAdmission INSTANCE = new DijkstraTxAdmission(null);

  private static final Map<LeiosPrototype, DijkstraTxAdmission> FIXED = fixedInstances();
  private static final byte[] EMPTY_RECONSTRUCTION_DETAIL = new byte[0];

  private final LeiosPrototype fixed;

  private DijkstraTxAdmission(LeiosPrototype fixed) {
    this.fixed = fixed;
  }

  private static Map<LeiosPrototype, DijkstraTxAdmission> fixedInstances() {
    Map<LeiosPrototype, DijkstraTxAdmission> map = new EnumMap<>(LeiosPrototype.class);
    for (LeiosPrototype gen : LeiosPrototype.values()) {
      map.put(gen, new DijkstraTxAdmission(gen));
    }
    return map;
  }

  /** Return the admission seam pinned to {@code generation}. */
  public static DijkstraTxAdmission of(LeiosPrototype generation) {
    return FIXED.get(Objects.requireNonNull(generation, "generation"));
  }

  /**
   * Single decision point governing whether {@code generation} admits Dijkstra hierarchy, guard,
   * and PlutusV4 transactions into the mempool.
   */
  public static boolean admitsIn(LeiosPrototype generation) {
    return generation != null && generation.atLeast(EARLIEST_ADMISSION_GENERATION);
  }

  /** The generation this seam instance judges under. */
  public LeiosPrototype generation() {
    return fixed != null ? fixed : LeiosPrototype.active();
  }

  @Override
  public Optional<LeiosPrototype> generationOverride() {
    return Optional.of(generation());
  }

  @Override
  public boolean claims(byte[] rawBody, byte[] rawWitnessSet) {
    LeiosPrototype gen = generation();
    if (!admitsIn(gen) || rawBody == null) {
      return false;
    }
    if (DijkstraTxLevels.of(gen).judgesRawParts(rawBody, rawWitnessSet)) {
      return true;
    }
    return hasScriptGuard(rawBody, gen);
  }

  @Override
  public Optional<Mempool.Tx> decode(byte[] standaloneTxCbor, int protocolMajor) {
    LeiosPrototype gen = generation();
    if (!admitsIn(gen)
        || standaloneTxCbor == null
        || protocolMajor < TxEnvelope.DIJKSTRA_DECODER_VERSION) {
      return Optional.empty();
    }
    TxEnvelope.Parts parts = TxEnvelope.read(standaloneTxCbor, protocolMajor);
    if (!claims(parts.body(), parts.witnessSet())) {
      return Optional.empty();
    }
    byte[] dijkstraEnvelope =
        TxEnvelope.dijkstra(parts.body(), parts.witnessSet(), parts.auxiliaryData());
    DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(dijkstraEnvelope, gen);
    DijkstraTxLevels.of(gen)
        .requireEraDecodes(
            decoded.rawBody(),
            decoded.rawWitnessSet(),
            new IllegalStateException("unclaimed Dijkstra transaction"));
    WitnessSet witnessSet =
        decoded
            .witnessSet()
            .orElseGet(() -> DijkstraPhase2.Witnesses.of(decoded.rawWitnessSet(), gen).typed());
    Transaction topTx = DijkstraLedgerValidator.conwayProjection(decoded);
    List<TxLevelProjection.TxLevel> levels = DijkstraTxLevels.of(gen).levelsOf(decoded.rawBody());
    LedgerValidator.WithdrawalRule rule =
        hierarchyWithdrawalRule(decoded, topTx, witnessSet, levels, Map.of(), gen);
    return Optional.of(
        new Mempool.Tx(
            topTx,
            witnessSet,
            decoded.rawBody(),
            decoded.rawWitnessSet(),
            decoded.rawAuxiliaryData(),
            standaloneTxCbor,
            parts.valid(),
            standaloneTxCbor.length,
            rule,
            levels));
  }

  @Override
  public LedgerValidator.WithdrawalRule withdrawalRuleFor(
      Mempool.Tx tx, Map<Transaction.Input, UtxoEntry> working) {
    if (tx == null || !claims(tx.rawBody(), tx.rawWitnessSet())) {
      return tx != null ? tx.withdrawalRule() : LedgerValidator.WithdrawalRule.EXACT_DRAIN;
    }
    LeiosPrototype gen = generation();
    DijkstraTx.DecodedTransaction decoded = decodeFromTx(tx, gen);
    return hierarchyWithdrawalRule(
        decoded,
        tx.transaction(),
        tx.witnessSet(),
        tx.levels(),
        working != null ? working : Map.of(),
        gen);
  }

  @Override
  public boolean hasPlutus(Mempool.Tx tx, Map<Transaction.Input, UtxoEntry> working) {
    if (tx == null || !claims(tx.rawBody(), tx.rawWitnessSet())) {
      return false;
    }
    DijkstraTx.DecodedTransaction decoded = decodeFromTx(tx, generation());
    return DijkstraPhase2.hasPlutus(decoded, working);
  }

  @Override
  public Phase2Outcome evaluatePhase2(
      Mempool.Tx tx,
      ProtocolParams pparams,
      Map<Transaction.Input, UtxoEntry> working,
      SlotTime slotTime,
      int protocolMajor) {
    LeiosPrototype gen = generation();
    DijkstraTx.DecodedTransaction decoded = decodeFromTx(tx, gen);
    DijkstraPhase2.Result r =
        DijkstraPhase2.evaluate(
            decoded,
            working,
            pparams,
            slotTime != null ? slotTime : SlotTime.forNetwork("leios"),
            Math.max(protocolMajor, TxEnvelope.DIJKSTRA_DECODER_VERSION));
    if (r.valid()) {
      return Phase2Outcome.ok();
    }
    if (!r.collected()) {
      String details =
          r.collectErrors().stream()
              .map(e -> e.failure() + "(" + e.tag() + ":" + e.index() + "): " + e.detail())
              .reduce((a, b) -> a + "; " + b)
              .orElse("phase-2 script collection failed");
      return Phase2Outcome.rejected(
          "phase-2 script collection failed: " + details,
          structuredCollectError(r.collectErrors()));
    }
    List<String> failedMsgs =
        r.runs().stream()
            .filter(run -> !run.passed())
            .map(run -> run.error() == null ? "script failed" : run.error())
            .toList();
    List<ConwayApplyTxErr.PlutusFailure> descriptions =
        (failedMsgs.isEmpty() ? List.of("phase-2 script validation failed") : failedMsgs)
            .stream()
                .map(err -> new ConwayApplyTxErr.PlutusFailure(err, EMPTY_RECONSTRUCTION_DETAIL))
                .toList();
    return Phase2Outcome.rejected(
        "phase-2 script validation failed: " + String.join("; ", failedMsgs),
        new ConwayApplyTxErr.ValidationTagMismatch(tx.valid(), descriptions));
  }

  @Override
  public Phase1Outcome validatePhase1(
      Mempool.Tx tx,
      Map<Transaction.Input, UtxoEntry> working,
      ProtocolParams pparams,
      int networkId,
      long slot,
      RewardAccountView rewardAccounts,
      RewardAccountView.Overlay accountsPass,
      CertState certStatePass,
      boolean certStateRequired,
      GovState govStatePass,
      boolean govStateRequired,
      LedgerValidator.PoolVrfKeyHashSource poolVrfKeyHashSource,
      boolean phase2Valid) {
    LeiosPrototype gen = generation();
    DijkstraTx.DecodedTransaction decoded = decodeFromTx(tx, gen);
    DijkstraLedgerValidator validator =
        new DijkstraLedgerValidator(in -> Optional.ofNullable(working.get(in)), pparams, networkId);
    validator.setRewardAccounts(rewardAccounts);
    if (accountsPass != null) {
      validator.pinAccounts(accountsPass);
    }
    if (certStateRequired) {
      validator.requireCertState();
    }
    if (certStatePass != null) {
      validator.setCertState(certStatePass);
    }
    if (govStateRequired) {
      validator.requireGovState();
    }
    if (govStatePass != null) {
      validator.setGovState(govStatePass);
    }
    validator.setPoolVrfKeyHashSource(poolVrfKeyHashSource);
    try {
      validator.validate(decoded, slot, phase2Valid);
      return Phase1Outcome.ok();
    } catch (ValidationException rejected) {
      return Phase1Outcome.rejected(rejected);
    }
  }

  private static LedgerValidator.WithdrawalRule hierarchyWithdrawalRule(
      DijkstraTx.DecodedTransaction decoded,
      Transaction topTx,
      WitnessSet witnessSet,
      List<TxLevelProjection.TxLevel> levels,
      Map<Transaction.Input, UtxoEntry> working,
      LeiosPrototype gen) {
    if (!gen.atLeast(LeiosPrototype.W36)) {
      return LedgerValidator.WithdrawalRule.EXACT_DRAIN;
    }
    boolean anyWithdrawal = false;
    for (TxLevelProjection.TxLevel level : levels) {
      if (!level.conway().withdrawalEntries().isEmpty()) {
        anyWithdrawal = true;
        break;
      }
    }
    if (!anyWithdrawal) {
      return LedgerValidator.WithdrawalRule.EXACT_DRAIN;
    }
    if (topTx.withdrawalEntries().isEmpty()) {
      return LedgerValidator.WithdrawalRule.UP_TO_BALANCE;
    }
    List<SubTransaction> subs = decoded.body().subTransactionsDecoded().orElse(List.of());
    List<LedgerValidator.ProvidedScripts> subProvided = new ArrayList<>(subs.size());
    for (int i = 0; i < subs.size(); i++) {
      SubTransaction sub = subs.get(i);
      WitnessSet subWits =
          sub.witnessSet()
              .orElseGet(() -> DijkstraPhase2.Witnesses.of(sub.rawWitnessSet(), gen).typed());
      Transaction subConway = i < levels.size() ? levels.get(i).conway() : sub.body().conway();
      subProvided.add(
          new LedgerValidator.ProvidedScripts(
              subWits, subConway.readInputs(), resolveInputs(subConway, working)));
    }
    return LedgerValidator.withdrawalRule(
        gen, topTx, witnessSet, resolveInputs(topTx, working), subProvided);
  }

  private static Map<Transaction.Input, UtxoEntry> resolveInputs(
      Transaction tx, Map<Transaction.Input, UtxoEntry> working) {
    if (working == null) {
      return Map.of();
    }
    Map<Transaction.Input, UtxoEntry> resolved = new HashMap<>();
    for (Transaction.Input in : tx.readInputs()) {
      UtxoEntry entry = working.get(in);
      if (entry != null) {
        resolved.put(in, entry);
      }
    }
    return resolved;
  }

  private static DijkstraTx.DecodedTransaction decodeFromTx(
      Mempool.Tx tx, LeiosPrototype generation) {
    byte[] envelope = TxEnvelope.dijkstra(tx.rawBody(), tx.rawWitnessSet(), tx.rawAuxiliaryData());
    return DijkstraTx.decodeTransaction(envelope, generation);
  }

  private static boolean hasScriptGuard(byte[] rawBody, LeiosPrototype generation) {
    try {
      DijkstraTransaction body = DijkstraTx.decodeBody(rawBody, generation);
      return body.guardsDecoded().map(g -> !g.scriptHashes().isEmpty()).orElse(false);
    } catch (RuntimeException e) {
      return false;
    }
  }

  private static ConwayApplyTxErr structuredCollectError(List<DijkstraPhase2.CollectError> errors) {
    for (DijkstraPhase2.CollectError err : errors) {
      if (err.failure() == DijkstraPhase2.CollectFailure.BAD_TRANSLATION) {
        if (err.contextErrorCbor().isPresent()) {
          return new ConwayApplyTxErr.BadTranslation(err.contextErrorCbor().get());
        }
        if (err.contextErrorTag().isPresent()) {
          int tag = err.contextErrorTag().getAsInt();
          byte[] encoded = new CborWriter().writeArrayHeader(1).writeUInt(tag).toByteArray();
          return new ConwayApplyTxErr.BadTranslation(encoded);
        }
      }
    }
    return null;
  }

  @Override
  public String toString() {
    return fixed == null ? "DijkstraTxAdmission" : "DijkstraTxAdmission(" + fixed + ")";
  }
}
