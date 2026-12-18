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
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxAdmissionSeam;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.lang.foreign.MemorySegment;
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
 * working UTxO under {@link LeiosPrototype#W42}.
 *
 * <p><b>Single generation switch.</b> {@link #EARLIEST_ADMISSION_GENERATION} and {@link
 * #admitsIn(LeiosPrototype)} concentrate the generation gate in one decision: generations before
 * {@link LeiosPrototype#W42} ({@link LeiosPrototype#NONE}) return {@code false}, leaving Conway and
 * pre-W42 mempool admission completely unchanged.
 */
public final class DijkstraTxAdmission implements TxAdmissionSeam {

  /**
   * The single generation switch for Dijkstra mempool admission. Lowering or raising this constant
   * switches another generation on or off in one place.
   */
  public static final LeiosPrototype EARLIEST_ADMISSION_GENERATION = LeiosPrototype.W42;

  /** Process-wide instance reading {@link LeiosPrototype#active()} at each call. */
  public static final DijkstraTxAdmission INSTANCE = new DijkstraTxAdmission(null);

  private static final Map<LeiosPrototype, DijkstraTxAdmission> FIXED = fixedInstances();
  private static final byte[] EMPTY_RECONSTRUCTION_DETAIL = new byte[0];

  private record CachedDecode(
      byte[] rawBody,
      byte[] rawWitnessSet,
      byte[] rawAuxiliaryData,
      Transaction transaction,
      WitnessSet witnessSet,
      LeiosPrototype generation,
      boolean claimed,
      DijkstraTx.DecodedTransaction decoded,
      DijkstraPhase2.WitnessCache witnessCache) {}

  private static final ThreadLocal<CachedDecode> CACHED_DECODE = new ThreadLocal<>();
  private static final System.Logger LOG = System.getLogger(DijkstraTxAdmission.class.getName());
  private static final java.util.HexFormat HEX = java.util.HexFormat.of();
  private static final java.util.concurrent.atomic.LongAdder PHASE2_REFUSALS =
      new java.util.concurrent.atomic.LongAdder();

  /** Ordinal of each refusal, so the WARNING is the 1st, 2nd, 4th, 8th, ... */
  private static final java.util.concurrent.atomic.AtomicLong PHASE2_REFUSAL_LOGS =
      new java.util.concurrent.atomic.AtomicLong();

  public static long phase2RefusalCount() {
    return PHASE2_REFUSALS.sum();
  }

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
  public void clearDecodeCache() {
    CACHED_DECODE.remove();
  }

  @Override
  public void noteUnclaimed(Mempool.Tx tx) {
    LeiosPrototype gen = generation();
    if (tx == null || !admitsIn(gen)) {
      return;
    }
    CACHED_DECODE.set(
        new CachedDecode(
            null,
            null,
            null,
            tx.transaction(),
            tx.witnessSet(),
            gen,
            false,
            null,
            new DijkstraPhase2.WitnessCache()));
  }

  @Override
  public boolean claims(Mempool.Tx tx) {
    LeiosPrototype gen = generation();
    if (tx == null || !admitsIn(gen)) {
      return false;
    }
    CachedDecode cached = CACHED_DECODE.get();
    if (cached != null
        && cached.transaction() != null
        && cached.transaction() == tx.transaction()
        && cached.witnessSet() == tx.witnessSet()
        && cached.generation() == gen) {
      return cached.claimed();
    }
    byte[] rawBody = tx.rawBody();
    if (rawBody == null) {
      return false;
    }
    byte[] rawWitnessSet = tx.rawWitnessSet();
    boolean claimed =
        DijkstraTxLevels.of(gen).judgesRawParts(rawBody, rawWitnessSet)
            || hasScriptGuard(rawBody, gen);
    // The decoded transaction — and its lazily-decoded witness sets — survive exactly when
    // the raw parts are identical, so a level always resolves against its own transaction.
    boolean keepDecoded =
        cached != null
            && cached.generation() == gen
            && cached.rawBody() == rawBody
            && cached.rawWitnessSet() == rawWitnessSet;
    CACHED_DECODE.set(
        new CachedDecode(
            rawBody,
            rawWitnessSet,
            null,
            tx.transaction(),
            tx.witnessSet(),
            gen,
            claimed,
            keepDecoded ? cached.decoded() : null,
            keepDecoded && cached.witnessCache() != null
                ? cached.witnessCache()
                : new DijkstraPhase2.WitnessCache()));
    return claimed;
  }

  @Override
  public boolean claims(byte[] rawBody, byte[] rawWitnessSet) {
    LeiosPrototype gen = generation();
    if (!admitsIn(gen) || rawBody == null) {
      return false;
    }
    CachedDecode cached = CACHED_DECODE.get();
    if (cached != null
        && cached.rawBody() == rawBody
        && cached.rawWitnessSet() == rawWitnessSet
        && cached.generation() == gen) {
      return cached.claimed();
    }
    boolean claimed =
        DijkstraTxLevels.of(gen).judgesRawParts(rawBody, rawWitnessSet)
            || hasScriptGuard(rawBody, gen);
    CACHED_DECODE.set(
        new CachedDecode(
            rawBody,
            rawWitnessSet,
            null,
            null,
            null,
            gen,
            claimed,
            null,
            new DijkstraPhase2.WitnessCache()));
    return claimed;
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
    // Type the split parts directly: no re-wrap into a dijkstra envelope (which the old path
    // allocated only to split again) and no flag check — the re-wrap was flagless, so the decode
    // always read valid; the standalone's own flag travels separately into the Mempool.Tx below.
    DijkstraTx.DecodedTransaction decoded =
        DijkstraTx.decodeRawParts(parts.body(), parts.witnessSet(), parts.auxiliaryData(), gen);
    List<SubTransaction> subs = DijkstraTxLevels.of(gen).requireEraDecodesAndSubs(decoded);
    // Freshly decoded: a fresh witness cache, shared by the withdrawal rule below and every
    // later pass over this decoded transaction.
    DijkstraPhase2.WitnessCache witnessCache = new DijkstraPhase2.WitnessCache();
    witnessCache.seedSubs(decoded.body(), subs);
    WitnessSet witnessSet =
        decoded
            .witnessSet()
            .orElseGet(() -> witnessCache.top(decoded.rawWitnessSet(), gen).typed());
    Transaction topTx = DijkstraLedgerValidator.conwayProjection(decoded);
    CACHED_DECODE.set(
        new CachedDecode(
            decoded.rawBody(),
            decoded.rawWitnessSet(),
            decoded.rawAuxiliaryData(),
            topTx,
            witnessSet,
            gen,
            true,
            decoded,
            witnessCache));
    List<TxLevelProjection.TxLevel> levels = DijkstraLedgerValidator.conwayLevels(decoded, subs);
    LedgerValidator.WithdrawalRule rule =
        hierarchyWithdrawalRule(
            decoded, subs, topTx, witnessSet, levels, Map.of(), gen, witnessCache);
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
    if (tx == null || !claims(tx)) {
      return tx != null ? tx.withdrawalRule() : LedgerValidator.WithdrawalRule.EXACT_DRAIN;
    }
    LeiosPrototype gen = generation();
    DijkstraTx.DecodedTransaction decoded = decodeFromTx(tx, gen);
    DijkstraPhase2.WitnessCache witnessCache = CACHED_DECODE.get().witnessCache();
    return hierarchyWithdrawalRule(
        decoded,
        witnessCache.subs(decoded.body()),
        tx.transaction(),
        tx.witnessSet(),
        tx.levels(),
        working != null ? working : Map.of(),
        gen,
        witnessCache);
  }

  @Override
  public boolean hasPlutus(Mempool.Tx tx, Map<Transaction.Input, UtxoEntry> working) {
    if (tx == null || !claims(tx)) {
      return false;
    }
    DijkstraTx.DecodedTransaction decoded = decodeFromTx(tx, generation());
    return DijkstraPhase2.hasPlutus(decoded, working, CACHED_DECODE.get().witnessCache());
  }

  /**
   * Every claimed transaction, and from {@link #EARLIEST_ADMISSION_GENERATION} a Conway-shaped one
   * with redeemers that can run a PlutusV4 reference script ({@link
   * Phase2Validator#hasPlutusV4ReferenceScript}): its scripts run under the Dijkstra context, which
   * only {@link DijkstraPhase2} builds. Its phase 1 stays the mempool's Conway path.
   */
  @Override
  public boolean judgesPhase2(Mempool.Tx tx, Map<Transaction.Input, UtxoEntry> working) {
    if (claims(tx)) {
      return true;
    }
    return tx != null
        && admitsIn(generation())
        && tx.rawBody() != null
        && tx.transaction() != null
        && tx.witnessSet() != null
        && !tx.witnessSet().redeemers().isEmpty()
        && Phase2Validator.hasPlutusV4ReferenceScript(tx.transaction(), working);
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
            Math.max(protocolMajor, TxEnvelope.DIJKSTRA_DECODER_VERSION),
            CACHED_DECODE.get().witnessCache());
    if (r.valid()) {
      return Phase2Outcome.ok();
    }
    PHASE2_REFUSALS.increment();
    long logged = PHASE2_REFUSAL_LOGS.incrementAndGet();
    if (Long.bitCount(logged) == 1) {
      String txId = tx.transaction() == null ? "unknown" : HEX.formatHex(tx.transaction().txId());
      LOG.log(
          System.Logger.Level.WARNING,
          "mempool Dijkstra phase-2 refusal ({0} so far) tx {1}: {2}",
          logged,
          txId,
          r.collected() ? "script failed" : "script collection incomplete");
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
      LedgerValidator.PoolBlsKeyHashSource poolBlsKeyHashSource,
      boolean phase2Valid) {
    return validatePhase1(
        tx,
        working,
        pparams,
        networkId,
        slot,
        rewardAccounts,
        accountsPass,
        certStatePass,
        certStateRequired,
        govStatePass,
        govStateRequired,
        poolVrfKeyHashSource,
        poolBlsKeyHashSource,
        phase2Valid,
        Phase1Context.EMPTY);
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
      LedgerValidator.PoolBlsKeyHashSource poolBlsKeyHashSource,
      boolean phase2Valid,
      Phase1Context context) {
    LeiosPrototype gen = generation();
    Phase1Context ctx = context != null ? context : Phase1Context.EMPTY;
    try {
      DijkstraTx.DecodedTransaction decoded = decodeFromTx(tx, gen);
      DijkstraLedgerValidator validator =
          new DijkstraLedgerValidator(
              in -> Optional.ofNullable(working.get(in)), pparams, networkId);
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
      validator.setPoolBlsKeyHashSource(poolBlsKeyHashSource);
      validator.setEpochOfSlot(ctx.epochOfSlot());
      validator.setTreasury(ctx.treasury());
      validator.setDRepDelegations(ctx.drepDelegations());
      validator.setDRepDelegatorIndex(ctx.drepDelegatorIndex());
      validator.pinDRepRegistrations(ctx.drepRegistrations());
      validator.setHardForkBase(ctx.hardForkBase());
      validator.setEnactedGovView(ctx.enactedGovView());
      // NDC-B6: vote expiry is judged at epoch(tip slot + 1), not at the wall-clock-driven `slot`
      validator.setAdmissionSlot(ctx.expirySlotOr(slot));
      if (ctx.enforceRegistrationRules()) {
        validator.enforceRegistrationRules();
      }
      validator.setScriptIntegrityEnforce(ctx.scriptIntegrityEnforce());
      // The sub-transaction list was already decoded (and seeded into this cache) by decode():
      // hand it back so phase 1 does not re-decode the sub hierarchy.
      DijkstraPhase2.WitnessCache witnessCache = CACHED_DECODE.get().witnessCache();
      validator.validate(decoded, slot, phase2Valid, witnessCache.subs(decoded.body()));
      return Phase1Outcome.ok();
    } catch (ValidationException rejected) {
      return Phase1Outcome.rejected(rejected);
    }
  }

  private static LedgerValidator.WithdrawalRule hierarchyWithdrawalRule(
      DijkstraTx.DecodedTransaction decoded,
      List<SubTransaction> subs,
      Transaction topTx,
      WitnessSet witnessSet,
      List<TxLevelProjection.TxLevel> levels,
      Map<Transaction.Input, UtxoEntry> working,
      LeiosPrototype gen,
      DijkstraPhase2.WitnessCache witnessCache) {
    if (!gen.atLeast(LeiosPrototype.W42)) {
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
    List<LedgerValidator.ProvidedScripts> subProvided = new ArrayList<>(subs.size());
    for (int i = 0; i < subs.size(); i++) {
      SubTransaction sub = subs.get(i);
      int subIndex = i;
      WitnessSet subWits =
          sub.witnessSet()
              .orElseGet(() -> witnessCache.sub(subIndex, sub.rawWitnessSet(), gen).typed());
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
    CachedDecode cached = CACHED_DECODE.get();
    if (cached != null
        && cached.decoded() != null
        && cached.generation() == generation
        && ((cached.transaction() != null
                && cached.transaction() == tx.transaction()
                && cached.witnessSet() == tx.witnessSet())
            || (cached.rawBody() == tx.rawBody()
                && cached.rawWitnessSet() == tx.rawWitnessSet()
                && cached.rawAuxiliaryData() == tx.rawAuxiliaryData()))) {
      return cached.decoded();
    }
    byte[] rawBody = tx.rawBody();
    byte[] rawWitnessSet = tx.rawWitnessSet();
    byte[] rawAuxiliaryData = tx.rawAuxiliaryData();
    // Type the split parts directly — the re-wrap the old path allocated was flagless, so the
    // decode always read is_valid true, exactly what decodeRawParts normalizes to.
    DijkstraTx.DecodedTransaction decoded =
        DijkstraTx.decodeRawParts(rawBody, rawWitnessSet, rawAuxiliaryData, generation);
    // Freshly decoded levels: a fresh witness cache. (The early return above reuses the cached
    // record — decoded and cache together.)
    CACHED_DECODE.set(
        new CachedDecode(
            rawBody,
            rawWitnessSet,
            rawAuxiliaryData,
            tx.transaction(),
            tx.witnessSet(),
            generation,
            true,
            decoded,
            new DijkstraPhase2.WitnessCache()));
    return decoded;
  }

  private static boolean hasScriptGuard(byte[] rawBody, LeiosPrototype generation) {
    try {
      if (!mayContainScriptGuard(rawBody)) {
        return false;
      }
      DijkstraTransaction body = DijkstraTx.decodeBody(rawBody, generation);
      return body.guardsDecoded().map(g -> !g.scriptHashes().isEmpty()).orElse(false);
    } catch (RuntimeException e) {
      return false;
    }
  }

  /**
   * Fast pre-check before the full body decode in {@link #hasScriptGuard}: walks the top-level map
   * keys of {@code rawBody}, skipping every value whose key is not 14. Returns {@code false} only
   * when a full decode would find no script guard — key 14 absent, or every item of key 14
   * (unwrapping the optional set tag 258) a bare key-hash byte string. Any other shape (a {@code
   * [type, hash]} credential pair, or anything the scan cannot type) returns {@code true} so the
   * full decode decides, exactly as before.
   */
  private static boolean mayContainScriptGuard(byte[] rawBody) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(rawBody));
      long n = r.readMapHeader();
      boolean indef = n < 0;
      long i = 0;
      while (indef ? !r.tryReadBreak() : i < n) {
        i++;
        long key = r.readUInt();
        if (key != 14) {
          r.skipValue();
          continue;
        }
        if (r.peekMajorType() == 6) {
          r.readTag();
        }
        long m = r.readArrayHeader();
        boolean arrIndef = m < 0;
        long j = 0;
        while (arrIndef ? !r.tryReadBreak() : j < m) {
          j++;
          if (r.peekMajorType() != 2) {
            return true;
          }
          r.skipValue();
        }
        return false;
      }
      return false;
    } catch (RuntimeException e) {
      return true;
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
