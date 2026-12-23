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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
import com.zw3rk.bean.ledger.conway.ScriptDataBuilder;
import com.zw3rk.bean.ledger.conway.ScriptPurposePlan;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.plutus.PlutusV4Data;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TopTxInfoBuilder;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TxInfoBuilder;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Phase 2 of a Dijkstra transaction under rc-2026w41: Plutus V4 step L5 of the w41 work (J4),
 * joined with step E5 (a PlutusV4 script must end in unit).
 *
 * <p>The rule is cardano-ledger {@code 505fa72260632fca6df33e18e18719730bf9a460} (the owner's W41
 * reference, ruling of 2026-10-14), {@code eras/} below:
 *
 * <ol>
 *   <li><b>The whole batch runs, the top level and then each sub-transaction.</b> {@code
 *       plutusScriptsWithContextDijkstraStAnnTx} concatenates the top's scripts-with-context with
 *       every sub-transaction's ({@code 9df9f98c} {@code Dijkstra/UTxO.hs:266-276}). Every level is
 *       collected before anything runs, so a collect error in a sub-transaction refuses the batch
 *       and no script runs. A V4 script is translated in its own level: {@code txInfoSubTxIx} is
 *       empty at the top and {@code Just i} for the sub-transaction at index {@code i}, and a
 *       sub-transaction guard carries no {@code TopTxInfo} ({@code withBothTxLevels}, {@code
 *       Dijkstra/TxInfo.hs:802-806}). A V1–V3 script in a sub-transaction is context error 19. The
 *       pin {@code a8202cd7f3} collected the top only ({@code Dijkstra/UTxO.hs:238-250}); that rule
 *       stays below W42, which never reaches this class.
 *   <li><b>Scripts provided</b> are the whole batch's: the witness scripts and the reference
 *       scripts of the inputs and reference inputs of the top and of every sub-transaction ({@code
 *       getDijkstraScriptsProvided}, {@code Dijkstra/UTxO.hs:167-186}; {@code
 *       getBabbageScriptsProvided}, {@code babbage/impl/src/Cardano/Ledger/Babbage/UTxO.hs}).
 *   <li><b>Scripts needed</b> by the top: Conway's ({@link ScriptPurposePlan#scriptsNeeded}) and a
 *       guarding purpose for each script-hash credential of the body's {@code guards}, its index
 *       the credential's position, key-hash guards counted ({@code getDijkstraScriptsNeeded},
 *       {@code Dijkstra/UTxO.hs:188-199}). Those whose provided script is a Plutus script are the
 *       scripts used ({@code resolveNeededPlutusScriptsWithPurpose}, {@code
 *       alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:431-466}).
 *   <li><b>Collection</b>, per script used ({@code scriptsWithContextFromLedgerTxInfoWithResult},
 *       {@code alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:131-182}): its redeemer,
 *       else {@code NoRedeemer}; a cost model for its language, else {@code NoCostModel}; then its
 *       arguments, else {@code BadTranslation} of a context error ({@code mkPlutusWithContext},
 *       {@code alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:102-131}). Any failure is the
 *       phase-1 {@code CollectErrors}: nothing runs and the transaction is refused, whatever its
 *       {@code is_valid}.
 *   <li><b>Arguments by language.</b> PlutusV4: the one V4 {@code ScriptContext} of the top level
 *       ({@code toPlutusV4Args}, {@code
 *       dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:927-956}): its {@code TxInfo} ({@link
 *       V4TxInfoBuilder}, step L3), the redeemer, the {@code ScriptInfo} of its purpose ({@code
 *       :773-807}) with, for a guarding purpose, the {@code TopTxInfo} ({@link V4TopTxInfoBuilder},
 *       step L4), and the script hash. PlutusV1 to V3: first the Dijkstra features they cannot see
 *       ({@code guardDijkstraFeaturesForPlutusV1toV3}, {@code :486-519}, in this order: direct
 *       deposits 20, account balance intervals 21, required top-level guards 23, script-hash guards
 *       22; the pin {@code a8202cd7f3} {@code :494-527} is the same), then bean's existing V1/V2 or
 *       V3 context of the top body's Conway projection ({@link
 *       DijkstraLedgerValidator#conwayProjection}: the key-hash guards as signatories, the Dijkstra
 *       id). A V1–V3 script of a sub-transaction is context error 19 ({@code
 *       UnsupportedScriptInSubTx}, {@code :521-532}): a {@code BadTranslation} of that
 *       sub-transaction's redeemer, and the batch does not run. Upstream runs Conway's {@code
 *       guardConwayFeaturesForPlutusV1V2} before these for V1 and V2 ({@code :341}, {@code :400});
 *       bean's V1/V2 context does not model that guard on any network, here as in Conway.
 *   <li><b>Evaluation</b> ({@link Phase2Validator#evaluateWithArguments}): each script within its
 *       redeemer's execution units, under the plutus release of the generation (plutus 1.71 for
 *       W41: PlutusV3's profile at protocol version 12 for V3 and V4, which must end in unit; V1/V2
 *       variant F). The verdict is valid iff every script passes; the caller compares it with the
 *       transaction's {@code is_valid}.
 * </ol>
 *
 * <p>{@code maxTxExUnits} is a phase-1 rule ({@code Alonzo.validateExUnitsTooBigUTxO}, {@code
 * dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:414-415}) over {@code getTotalExUnits}:
 * the top's redeemers below W42, and at W42 the top plus every sub-transaction ({@code 9df9f98c}
 * {@code Dijkstra/Tx.hs:417-422}). {@link DijkstraExUnits} is that sum; bean checks it in {@code
 * LedgerValidator.requireExUnits}, not here. {@code TimeTranslationPastHorizon} (a validity bound
 * past the hard-fork horizon) is checked during context translation when the supplied {@link
 * SlotTime} carries a {@code ForecastHorizon} (X67).
 *
 * <p><b>Generation.</b> A rule of {@link LeiosPrototype#W42}. The live testnet's {@code d93c6546}
 * runs no V4 script ({@code eraMaxLanguage = PlutusV3}, {@code Dijkstra/Scripts.hs:469}) and keeps
 * the J4 deferral; a transaction decoded under an earlier generation is refused here. The pin
 * {@code a8202cd7f3} builds an older V4 context (no {@code TopTxInfo}) and the relays' {@code
 * cardano-ledger-conway-1.22.1.0} stubs V4 and lacks the V1-V3 refusals; neither runs on a network
 * bean follows with V4 scripts.
 *
 * <p>Plutus V4 step L6 wires it into the block path's phase-2 pass ({@code BlockValidator} in
 * {@code node-app}) and the mempool's {@link DijkstraTxAdmission} seam, for every rc-2026w41
 * transaction the Conway decoder keeps as raw parts; {@link DijkstraLedgerValidator} judges the
 * same transactions' phase 1.
 */
public final class DijkstraPhase2 {

  private DijkstraPhase2() {}

  private static final HexFormat HEX = HexFormat.of();

  // ---- results --------------------------------------------------------------------------------

  /** Why collection could not establish a script verdict, including a missing provider. */
  public enum CollectFailure {
    /** A required script has no usable witness or reference provider. */
    MISSING_SCRIPT,
    /** {@code NoRedeemer}: the script's purpose has no redeemer. */
    NO_REDEEMER,
    /** {@code NoCostModel}: the protocol parameters deploy no cost model for its language. */
    NO_COST_MODEL,
    /** {@code BadTranslation}: its arguments do not translate (a context error). */
    BAD_TRANSLATION
  }

  /**
   * One collect failure, of the script used at the redeemer pointer {@code tag}/{@code index}.
   *
   * @param contextErrorTag for {@link CollectFailure#BAD_TRANSLATION}, the {@code
   *     DijkstraContextError} CBOR tag ({@code TxInfo.hs:253-288}: 16 a Conway error, 17-24 the
   *     Dijkstra ones), when bean types the error; empty otherwise
   * @param contextErrorCbor for {@link CollectFailure#BAD_TRANSLATION}, the full {@code
   *     DijkstraContextError} CBOR wire bytes ({@code TxInfo.hs:253-288} at {@code 505fa722}), when
   *     bean types the error; empty otherwise
   */
  public record CollectError(
      CollectFailure failure,
      WitnessSet.Redeemer.Tag tag,
      int index,
      OptionalInt contextErrorTag,
      String detail,
      Optional<byte[]> contextErrorCbor) {

    public CollectError {
      Objects.requireNonNull(failure, "failure");
      Objects.requireNonNull(tag, "tag");
      Objects.requireNonNull(contextErrorTag, "contextErrorTag");
      Objects.requireNonNull(detail, "detail");
      Objects.requireNonNull(contextErrorCbor, "contextErrorCbor");
      contextErrorCbor = contextErrorCbor.map(byte[]::clone);
    }

    public CollectError(
        CollectFailure failure,
        WitnessSet.Redeemer.Tag tag,
        int index,
        OptionalInt contextErrorTag,
        String detail) {
      this(failure, tag, index, contextErrorTag, detail, Optional.empty());
    }

    @Override
    public Optional<byte[]> contextErrorCbor() {
      return contextErrorCbor.map(byte[]::clone);
    }
  }

  /** One script used by a level of the batch, and its run. */
  public record ScriptRun(
      WitnessSet.Redeemer.Tag tag,
      int index,
      byte[] scriptHash,
      WitnessSet.PlutusScript.Language language,
      boolean passed,
      ExBudget budget,
      String error) {

    public ScriptRun {
      scriptHash = scriptHash.clone();
    }

    @Override
    public byte[] scriptHash() {
      return scriptHash.clone();
    }
  }

  /**
   * The phase-2 outcome of a top-level transaction: either collect failures (then nothing ran) or
   * the run of every script used, in the order of the needs.
   */
  public record Result(List<CollectError> collectErrors, List<ScriptRun> runs) {

    public Result {
      collectErrors = List.copyOf(collectErrors);
      runs = List.copyOf(runs);
    }

    /** No {@code CollectErrors}: every script used was collected (and ran). */
    public boolean collected() {
      return collectErrors.isEmpty();
    }

    /** The phase-2 verdict: collected, and every script passed. */
    public boolean valid() {
      return collected() && runs.stream().allMatch(ScriptRun::passed);
    }
  }

  // ---- PlutusV1-V3 refusals -------------------------------------------------------------------

  /**
   * A Dijkstra feature a PlutusV1, V2 or V3 script cannot see, refused by {@code
   * guardDijkstraFeaturesForPlutusV1toV3} ({@code Dijkstra/TxInfo.hs:486-519}) with the {@code
   * DijkstraContextError} it is encoded under ({@code :253-288}).
   */
  public enum LegacyRefusal {
    DIRECT_DEPOSITS_NOT_SUPPORTED("DirectDepositsNotSupported", 20),
    ACCOUNT_BALANCE_INTERVALS_NOT_SUPPORTED("AccountBalanceIntervalsNotSupported", 21),
    // #6382 (cardano-node 11.3.0 / W51A pin): inserted at tag 22, shifting the two below by one;
    // unreachable below W51A, where the guard has no starting-intervals check at all.
    STARTING_ACCOUNT_BALANCE_INTERVALS_NOT_SUPPORTED(
        "StartingAccountBalanceIntervalsNotSupported", 22),
    GUARD_SCRIPT_HASHES_NOT_SUPPORTED("GuardScriptHashesNotSupported", 22),
    REQUIRED_TOP_LEVEL_GUARDS_NOT_SUPPORTED("RequiredTopLevelGuardsNotSupported", 23);

    private final String upstreamName;
    private final int dijkstraTag;

    LegacyRefusal(String upstreamName, int dijkstraTag) {
      this.upstreamName = upstreamName;
      this.dijkstraTag = dijkstraTag;
    }

    /** The cardano-ledger constructor name. */
    public String upstreamName() {
      return upstreamName;
    }

    /** The {@code DijkstraContextError} CBOR tag in the rc-2026w51 pin (below {@code W51A}). */
    public int dijkstraTag() {
      return dijkstraTag;
    }

    /**
     * The {@code DijkstraContextError} CBOR tag under {@code generation}: from {@link
     * LeiosPrototype#W51A} (cardano-ledger #6382) {@code
     * StartingAccountBalanceIntervalsNotSupported} takes tag 22 and {@code
     * GuardScriptHashesNotSupported} / {@code RequiredTopLevelGuardsNotSupported} shift to 23 / 24
     * (and {@code ScriptHashNotFoundForPurpose} to 25, see {@link #encodeLegacyRefusal}); below it
     * the tags are the constructor tags above.
     */
    public int dijkstraTagFor(LeiosPrototype generation) {
      if (generation != null && generation.atLeast(LeiosPrototype.W51A)) {
        return switch (this) {
          case DIRECT_DEPOSITS_NOT_SUPPORTED -> 20;
          case ACCOUNT_BALANCE_INTERVALS_NOT_SUPPORTED -> 21;
          case STARTING_ACCOUNT_BALANCE_INTERVALS_NOT_SUPPORTED -> 22;
          case GUARD_SCRIPT_HASHES_NOT_SUPPORTED -> 23;
          case REQUIRED_TOP_LEVEL_GUARDS_NOT_SUPPORTED -> 24;
        };
      }
      return dijkstraTag;
    }
  }

  /**
   * The first refusal {@code guardDijkstraFeaturesForPlutusV1toV3} raises for the top body, in its
   * order: direct deposits, account balance intervals, starting account balance intervals (from
   * {@link LeiosPrototype#W51A}, cardano-ledger #6382), required top-level guards, script-hash
   * guards. A field present but empty refuses nothing ({@code unless (null ...)}). Only the top
   * body is judged: a sub-transaction's intervals are invisible to a PlutusV1–V3 script (upstream
   * refuses scripts in sub-transactions outright), and PlutusV4 contexts never reach this guard.
   */
  public static Optional<LegacyRefusal> legacyRefusal(DijkstraTransaction top) {
    if (!top.directDepositsDecoded().map(d -> d.entries().isEmpty()).orElse(true)) {
      return Optional.of(LegacyRefusal.DIRECT_DEPOSITS_NOT_SUPPORTED);
    }
    if (!top.accountBalanceIntervalsDecoded().map(a -> a.entries().isEmpty()).orElse(true)) {
      return Optional.of(LegacyRefusal.ACCOUNT_BALANCE_INTERVALS_NOT_SUPPORTED);
    }
    // #6382: the 11.3.0 guard also refuses a non-empty starting_account_balance_intervals (its
    // tag-22 constructor). Gated on the body's generation; below W51A the rc-2026w51 guard has
    // no such check and the field translates invisibly.
    if (top.prototype().refusesStartingAccountBalanceIntervalsForLegacyPlutus()
        && !top.startingAccountBalanceIntervalsDecoded()
            .map(a -> a.entries().isEmpty())
            .orElse(true)) {
      return Optional.of(LegacyRefusal.STARTING_ACCOUNT_BALANCE_INTERVALS_NOT_SUPPORTED);
    }
    if (!top.requiredTopLevelGuardsDecoded().map(g -> g.entries().isEmpty()).orElse(true)) {
      return Optional.of(LegacyRefusal.REQUIRED_TOP_LEVEL_GUARDS_NOT_SUPPORTED);
    }
    if (!top.guardsDecoded().map(g -> g.scriptHashes().isEmpty()).orElse(true)) {
      return Optional.of(LegacyRefusal.GUARD_SCRIPT_HASHES_NOT_SUPPORTED);
    }
    return Optional.empty();
  }

  // ---- witness sets ---------------------------------------------------------------------------

  /**
   * One level's witness set as phase 2 reads it: typed by the Conway decoder of the Dijkstra era,
   * whose W41 decode reads redeemer tag 6 as {@link WitnessSet.Redeemer.Tag#GUARD} ({@link
   * ConwayTx#decodeWitnessSet(byte[], int, LeiosPrototype)}), and the PlutusV4 scripts of
   * witness-set key 8 ({@link DijkstraWitnessSet#plutusV4Scripts}), which that decoder does not
   * read.
   */
  public record Witnesses(WitnessSet typed, List<WitnessSet.PlutusScript> plutusV4Scripts) {

    public Witnesses {
      Objects.requireNonNull(typed, "typed");
      plutusV4Scripts = List.copyOf(plutusV4Scripts);
    }

    /**
     * Type {@code rawWitnessSet} of a transaction of {@code generation} ({@link LeiosPrototype#W42}
     * or later): key 8 is read by {@link DijkstraWitnessSet#plutusV4Scripts}, every other key by
     * the Conway decoder at decoder version 12.
     *
     * @throws IllegalStateException or {@link CborException} for a malformed witness set
     */
    public static Witnesses of(byte[] rawWitnessSet, LeiosPrototype generation) {
      requireW41(generation);
      // One scan captures the key-8 value slice; the Conway decoder reads the rest and the V4
      // scripts decode from the slice — no second scan of the witness map.
      WitnessSplit split = splitPlutusV4Key(rawWitnessSet);
      return new Witnesses(
          ConwayTx.decodeWitnessSet(
              split.withoutKey8(), TxEnvelope.DIJKSTRA_DECODER_VERSION, generation),
          DijkstraWitnessSet.plutusV4ScriptsOfValue(split.key8Value(), generation));
    }

    /**
     * {@link #of(byte[], LeiosPrototype)} over an already-typed witness set: a present decode's
     * Conway-typed part is reused as-is, while the V4 scripts are still read from the raw bytes
     * (the typed {@link WitnessSet} carries no key-8 field), so phase 2 never loses them; an absent
     * one falls back to decoding the raw bytes.
     */
    static Witnesses of(
        Optional<WitnessSet> decoded, byte[] rawWitnessSet, LeiosPrototype generation) {
      if (decoded.isPresent()) {
        requireW41(generation);
        return new Witnesses(
            decoded.get(), DijkstraWitnessSet.plutusV4Scripts(rawWitnessSet, generation));
      }
      return of(rawWitnessSet, generation);
    }

    /** Every Plutus script of the witness set, V1 to V4. */
    public List<WitnessSet.PlutusScript> plutusScripts() {
      List<WitnessSet.PlutusScript> all = new ArrayList<>();
      all.addAll(typed.plutusV1Scripts());
      all.addAll(typed.plutusV2Scripts());
      all.addAll(typed.plutusV3Scripts());
      all.addAll(plutusV4Scripts);
      return all;
    }
  }

  /** The witness-set map without key 8, plus key 8's raw value slice when present. */
  private record WitnessSplit(byte[] withoutKey8, MemorySegment key8Value) {}

  /**
   * Split the witness-set map: every entry but key 8 verbatim for the Conway decoder, and key 8's
   * raw value slice for the V4-script read. A repeated key 8 is refused (the witness set is a
   * {@code SparseKeyed} map). The first pass captures the slice ({@link CborReader#readRawItem}
   * validates exactly as the skip it replaces); the V4 decode then needs no second scan of the map.
   * Trailing-byte and duplicate checks are unchanged.
   */
  private static WitnessSplit splitPlutusV4Key(byte[] rawWitnessSet) {
    // First pass over keys and values: count the retained entries and capture key 8's value
    // slice. A set without key 8 and without trailing bytes is already what the Conway decoder
    // reads, so it is returned as-is with no allocation.
    CborReader scan = new CborReader(MemorySegment.ofArray(rawWitnessSet));
    long n = scan.readMapHeader();
    boolean indef = n < 0;
    int keptCount = 0;
    boolean seenKey8 = false;
    MemorySegment key8Value = null;
    for (long i = 0; indef ? !scan.tryReadBreak() : i < n; i++) {
      long key = scan.readUInt();
      if (key == 8) {
        if (seenKey8) {
          throw new IllegalStateException("duplicate witness_set key 8");
        }
        seenKey8 = true;
        key8Value = scan.readRawItem();
        continue;
      }
      scan.skipValue();
      keptCount++;
    }
    if (!seenKey8 && !scan.hasRemaining()) {
      return new WitnessSplit(rawWitnessSet, null);
    }
    // Key 8 (or trailing bytes) present: write the retained entries into a single pre-sized
    // writer, exactly as the single-pass version did.
    CborReader r = new CborReader(MemorySegment.ofArray(rawWitnessSet));
    long m = r.readMapHeader();
    boolean indefMap = m < 0;
    CborWriter w = new CborWriter(rawWitnessSet.length + 9);
    w.writeMapHeader(keptCount);
    for (long i = 0; indefMap ? !r.tryReadBreak() : i < m; i++) {
      long key = r.readUInt();
      if (key == 8) {
        r.skipValue();
        continue;
      }
      w.writeUInt(key).writeEncoded(CborSegments.bytes(r.readRawItem()));
    }
    if (r.hasRemaining()) {
      throw new CborException("trailing bytes after transaction_witness_set");
    }
    return new WitnessSplit(w.toByteArray(), key8Value);
  }

  // ---- phase 2 ----------------------------------------------------------------------------------

  /**
   * Lazily-decoded witness sets of one transaction: the top's and each sub-transaction's, decoded
   * at most once across the admission flow (decode, withdrawal rule, {@link #hasPlutus}, {@link
   * #evaluate}). Keyed by level (top, then sub index) so repeated passes over the same decoded
   * transaction share the parse; the entries travel with the admission decode cache they were built
   * from, so a level always resolves against its own transaction. Single-threaded use within one
   * admission call chain.
   */
  static final class WitnessCache {
    private Witnesses top;
    private final List<Witnesses> subs = new ArrayList<>();
    private DijkstraTransaction subBodiesOwner;
    private List<SubTransaction> subBodies;
    private final Map<DijkstraTransaction, Optional<DijkstraGuards>> guards =
        new IdentityHashMap<>();

    void seedSubs(DijkstraTransaction top, List<SubTransaction> decodedSubs) {
      this.subBodiesOwner = top;
      this.subBodies = List.copyOf(decodedSubs);
    }

    List<SubTransaction> subs(DijkstraTransaction top) {
      if (subBodiesOwner != top || subBodies == null) {
        subBodiesOwner = top;
        subBodies = top.subTransactionsDecoded().orElse(List.of());
      }
      return subBodies;
    }

    /**
     * The decoded guards of {@code body}, decoded at most once. Each {@code Batch.of} build reads
     * every level's guards, and {@code hasPlutus} plus {@code evaluate} each build one batch, so
     * without this each level's guards decode twice on the admission path. Keyed by identity — the
     * entries travel with the decoded transaction they were built from, like the witness sets
     * above.
     */
    Optional<DijkstraGuards> guards(DijkstraTransaction body) {
      return guards.computeIfAbsent(
          Objects.requireNonNull(body, "body"), DijkstraTransaction::guardsDecoded);
    }

    Witnesses top(byte[] rawWitnessSet, LeiosPrototype generation) {
      if (top == null) {
        top = Witnesses.of(rawWitnessSet, generation);
      }
      return top;
    }

    Witnesses top(Optional<WitnessSet> decoded, byte[] rawWitnessSet, LeiosPrototype generation) {
      if (top == null) {
        top = Witnesses.of(decoded, rawWitnessSet, generation);
      }
      return top;
    }

    Witnesses sub(int index, byte[] rawWitnessSet, LeiosPrototype generation) {
      while (subs.size() <= index) {
        subs.add(null);
      }
      Witnesses witnesses = subs.get(index);
      if (witnesses == null) {
        witnesses = Witnesses.of(rawWitnessSet, generation);
        subs.set(index, witnesses);
      }
      return witnesses;
    }

    Witnesses sub(
        int index, Optional<WitnessSet> decoded, byte[] rawWitnessSet, LeiosPrototype generation) {
      while (subs.size() <= index) {
        subs.add(null);
      }
      Witnesses witnesses = subs.get(index);
      if (witnesses == null) {
        witnesses = Witnesses.of(decoded, rawWitnessSet, generation);
        subs.set(index, witnesses);
      }
      return witnesses;
    }
  }

  /**
   * Whether {@code transaction} carries any Plutus witness script (V1 to V4) or, when {@code utxo}
   * is supplied, uses any provided Plutus script (including reference scripts) at the top or, under
   * the generation this class judges, at a sub-transaction.
   */
  public static boolean hasPlutus(
      DijkstraTx.DecodedTransaction transaction, Map<Transaction.Input, UtxoEntry> utxo) {
    return hasPlutus(transaction, utxo, new WitnessCache());
  }

  /**
   * Returns true for a missing required script too: callers must not skip its refusal as an empty
   * script set.
   *
   * <p>As {@link #hasPlutus(DijkstraTx.DecodedTransaction, Map)}, sharing decoded witness sets
   * through {@code cache} with the other passes over the same transaction.
   */
  public static boolean hasPlutus(
      DijkstraTx.DecodedTransaction transaction,
      Map<Transaction.Input, UtxoEntry> utxo,
      WitnessCache cache) {
    DijkstraTransaction top = transaction.body();
    requireW41(top.prototype());
    Witnesses topWitnesses =
        cache.top(transaction.witnessSet(), transaction.rawWitnessSet(), top.prototype());
    if (!topWitnesses.plutusScripts().isEmpty()) {
      return true;
    }
    List<SubTransaction> subs = cache.subs(top);
    List<Witnesses> subWitnesses = new ArrayList<>(subs.size());
    for (int i = 0; i < subs.size(); i++) {
      Witnesses witnesses =
          cache.sub(i, subs.get(i).witnessSet(), subs.get(i).rawWitnessSet(), top.prototype());
      if (!witnesses.plutusScripts().isEmpty()) {
        return true;
      }
      subWitnesses.add(witnesses);
    }
    if (utxo == null) {
      return false;
    }
    Batch batch = Batch.of(transaction, topWitnesses, subs, subWitnesses, utxo, cache);
    // Missing providers must be judged, not mistaken for a scriptless transaction.
    if (!batch.missingScripts().isEmpty() || !batch.topUsed().isEmpty()) {
      return true;
    }
    for (SubLevel sub : batch.subs()) {
      if (!sub.used().isEmpty()) {
        return true;
      }
    }
    return false;
  }

  /**
   * Phase 2 of {@code transaction}: collect every Plutus script the top uses and every script each
   * sub-transaction uses and, when nothing fails collection, run them in that order. A failing
   * sub-transaction script makes the batch phase-2 invalid. A collect error at any level returns
   * before any script runs.
   *
   * @param transaction the transaction, decoded under {@link LeiosPrototype#W42}
   * @param utxo the UTxO the transaction is applied to (every level's inputs are resolved in it,
   *     the original UTxO, not a level's outputs)
   * @param pparams the protocol parameters (cost models)
   * @param slotTime the slot schedule of the validity intervals
   * @param protocolMajor the ledger's protocol version (12 in the Dijkstra era)
   * @throws IllegalStateException for a transaction of an earlier generation
   */
  public static Result evaluate(
      DijkstraTx.DecodedTransaction transaction,
      Map<Transaction.Input, UtxoEntry> utxo,
      ProtocolParams pparams,
      SlotTime slotTime,
      int protocolMajor) {
    return evaluate(transaction, utxo, pparams, slotTime, protocolMajor, new WitnessCache());
  }

  /**
   * As {@link #evaluate(DijkstraTx.DecodedTransaction, Map, ProtocolParams, SlotTime, int)},
   * sharing decoded witness sets through {@code cache} with the other passes over the same
   * transaction.
   */
  public static Result evaluate(
      DijkstraTx.DecodedTransaction transaction,
      Map<Transaction.Input, UtxoEntry> utxo,
      ProtocolParams pparams,
      SlotTime slotTime,
      int protocolMajor,
      WitnessCache cache) {
    DijkstraTransaction top = transaction.body();
    requireW41(top.prototype());
    Objects.requireNonNull(utxo, "utxo");
    Objects.requireNonNull(slotTime, "slotTime");
    Batch batch = Batch.of(transaction, utxo, cache);
    TopContext topContext = new TopContext(transaction, batch, utxo, slotTime, protocolMajor);
    List<CollectError> errors = new ArrayList<>();
    List<Collected> collected = new ArrayList<>();
    collectLevel(
        batch.topUsed(), batch.topWitnesses().typed(), topContext, pparams, errors, collected);
    for (int i = 0; i < batch.subs().size(); i++) {
      SubLevel sub = batch.subs().get(i);
      if (sub.used().isEmpty()) {
        continue;
      }
      collectLevel(
          sub.used(),
          sub.witnesses().typed(),
          new SubContext(
              sub,
              i,
              utxo,
              slotTime,
              topContext.cachedSubTxInfo(i),
              topContext.subLevelInfo(i),
              topContext.subLevelCache(i)),
          pparams,
          errors,
          collected);
    }
    errors.addAll(batch.missingScripts());
    if (!errors.isEmpty()) {
      return new Result(errors, List.of());
    }
    List<ScriptRun> runs = new ArrayList<>(collected.size());
    // One evaluation's scripts: redeemers invoking the same script instance share its
    // flat-decoded program instead of decoding it per redeemer.
    Map<WitnessSet.PlutusScript, UplcAst.Program> decodedPrograms = new IdentityHashMap<>();
    for (Collected c : collected) {
      Phase2Validator.ScriptRun run =
          Phase2Validator.evaluateWithArguments(
              c.used().script(),
              c.arguments(),
              c.redeemer().exUnitsMem(),
              c.redeemer().exUnitsSteps(),
              pparams,
              protocolMajor,
              top.prototype(),
              decodedPrograms);
      runs.add(
          new ScriptRun(
              c.used().tag(),
              c.used().index(),
              c.used().hash(),
              c.used().script().language(),
              run.passed(),
              run.budget(),
              run.error()));
    }
    return new Result(List.of(), runs);
  }

  /** One level's translation of the scripts it uses. */
  private interface LevelArgs {
    /** The level's own generation ({@code top.prototype()} / {@code level.body().prototype()}). */
    LeiosPrototype prototype();

    List<byte[]> arguments(Used used, WitnessSet.Redeemer redeemer);

    Optional<byte[]> encodeV4(V4TxInfoBuilder.ContextError error);

    Optional<byte[]> encodeConway(
        ScriptContextBuilder.ContextError error, WitnessSet.PlutusScript.Language language);

    byte[] encodeLegacy(LegacyRefusal refusal);
  }

  /**
   * Collect {@code used} against {@code witnesses}. A failure is recorded; a later script in the
   * same level that still needs its arguments applied is then skipped, while a later script with no
   * redeemer still records its {@code NoRedeemer} — upstream's {@code
   * Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:175-182} ({@code gg (Right _) (Left cs) = Left cs},
   * {@code gg (Left a) (Left cs) = Left $ NonEmpty.cons a cs}) skips {@code apply} ({@code
   * NoCostModel} and {@code BadTranslation}) for subsequent scripts with redeemers once the level
   * accumulator has failed. Each level (the top, each sub-transaction) is collected on its own, so
   * a failure in one never skips another; the caller runs nothing when any errors were recorded.
   */
  private static void collectLevel(
      List<Used> used,
      WitnessSet witnesses,
      LevelArgs context,
      ProtocolParams pparams,
      List<CollectError> errors,
      List<Collected> collected) {
    PointerTable redeemers = new PointerTable(witnesses.redeemers().size());
    for (WitnessSet.Redeemer redeemer : witnesses.redeemers()) {
      redeemers.put(pointerKey(redeemer.tag(), redeemer.index()), redeemer);
    }
    boolean levelFailed = false;
    for (Used script : used) {
      WitnessSet.Redeemer redeemer = redeemers.get(pointerKey(script.tag(), script.index()));
      if (redeemer == null) {
        errors.add(error(CollectFailure.NO_REDEEMER, script, OptionalInt.empty(), "no redeemer"));
        levelFailed = true;
        continue;
      }
      if (levelFailed) {
        continue;
      }
      WitnessSet.PlutusScript.Language language = script.script().language();
      if (!Phase2Validator.hasCostModel(language, pparams)) {
        errors.add(
            error(CollectFailure.NO_COST_MODEL, script, OptionalInt.empty(), "Plutus" + language));
        levelFailed = true;
        continue;
      }
      try {
        collected.add(new Collected(script, redeemer, context.arguments(script, redeemer)));
      } catch (UnsupportedInSub refused) {
        errors.add(
            error(
                CollectFailure.BAD_TRANSLATION,
                script,
                OptionalInt.of(19),
                "UnsupportedScriptInSubTx",
                Optional.of(encodeUnsupportedScriptInSubTx(refused.language, refused.subTxId))));
        levelFailed = true;
      } catch (V4TxInfoBuilder.ContextError e) {
        errors.add(
            error(
                CollectFailure.BAD_TRANSLATION,
                script,
                OptionalInt.of(
                    e.reason()
                                == V4TxInfoBuilder.ContextError.Reason
                                    .SCRIPT_HASH_NOT_FOUND_FOR_PURPOSE
                            && context.prototype().atLeast(LeiosPrototype.W51A)
                        ? 25
                        : e.reason().dijkstraTag()),
                e.getMessage(),
                context.encodeV4(e)));
        levelFailed = true;
      } catch (LegacyRefused e) {
        errors.add(
            error(
                CollectFailure.BAD_TRANSLATION,
                script,
                OptionalInt.of(e.refusal.dijkstraTagFor(context.prototype())),
                e.refusal.upstreamName(),
                Optional.of(context.encodeLegacy(e.refusal))));
        levelFailed = true;
      } catch (ScriptContextBuilder.ContextError e) {
        errors.add(
            error(
                CollectFailure.BAD_TRANSLATION,
                script,
                OptionalInt.of(16),
                e.getMessage(),
                context.encodeConway(e, language)));
        levelFailed = true;
      } catch (IllegalStateException e) {
        errors.add(
            error(CollectFailure.BAD_TRANSLATION, script, OptionalInt.empty(), e.toString()));
        levelFailed = true;
      }
    }
  }

  /** Context error 19: a V1–V3 script collected inside a sub-transaction. */
  private static final class UnsupportedInSub extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final transient WitnessSet.PlutusScript.Language language;
    private final byte[] subTxId;

    UnsupportedInSub(WitnessSet.PlutusScript.Language language, byte[] subTxId) {
      super("UnsupportedScriptInSubTx", null, false, false);
      this.language = language;
      this.subTxId = subTxId.clone();
    }
  }

  private static CollectError error(
      CollectFailure failure, Used used, OptionalInt tag, String detail) {
    return new CollectError(failure, used.tag(), used.index(), tag, detail, Optional.empty());
  }

  private static CollectError error(
      CollectFailure failure,
      Used used,
      OptionalInt tag,
      String detail,
      Optional<byte[]> contextErrorCbor) {
    return new CollectError(failure, used.tag(), used.index(), tag, detail, contextErrorCbor);
  }

  private static void requireW41(LeiosPrototype generation) {
    if (!generation.atLeast(LeiosPrototype.W42)) {
      throw new IllegalStateException(
          "Dijkstra phase 2 with Plutus V4 is a prototype-2026w41 rule; a transaction of "
              + generation
              + " keeps the J4 deferral");
    }
  }

  /** A redeemer pointer as one key: the tag's wire value, then the index. */
  private static long pointerKey(WitnessSet.Redeemer.Tag tag, int index) {
    return ((long) tag.ordinal() << 32) | (index & 0xffffffffL);
  }

  /**
   * The per-level redeemer index without the {@code HashMap<Long, …>}: open addressing over the
   * packed {@link #pointerKey} with linear probing — no per-key boxing, no entry nodes. Small (one
   * level's redeemers), method-scoped, single-threaded; duplicates overwrite, exactly like the map
   * it replaces.
   */
  private static final class PointerTable {
    private final long[] keys;
    private final WitnessSet.Redeemer[] vals;
    private final boolean[] filled;
    private final int mask;

    PointerTable(int expected) {
      int n = 2;
      while (n < Math.max(2, expected * 2)) {
        n <<= 1;
      }
      keys = new long[n];
      vals = new WitnessSet.Redeemer[n];
      filled = new boolean[n];
      mask = n - 1;
    }

    private int slot(long k) {
      long h = k ^ (k >>> 33);
      h *= 0xff51afd7ed558ccdL;
      return (int) (h ^ (h >>> 33)) & mask;
    }

    void put(long k, WitnessSet.Redeemer v) {
      int i = slot(k);
      while (filled[i]) {
        if (keys[i] == k) {
          vals[i] = v;
          return;
        }
        i = (i + 1) & mask;
      }
      filled[i] = true;
      keys[i] = k;
      vals[i] = v;
    }

    WitnessSet.Redeemer get(long k) {
      int i = slot(k);
      while (filled[i]) {
        if (keys[i] == k) {
          return vals[i];
        }
        i = (i + 1) & mask;
      }
      return null;
    }
  }

  // ---- the batch: scripts provided, scripts used ----------------------------------------------

  /** A purpose of a level whose needed script is a provided Plutus script. */
  private record Used(
      WitnessSet.Redeemer.Tag tag, int index, byte[] hash, WitnessSet.PlutusScript script) {}

  /** A collected script: its purpose, its redeemer and the arguments it is applied to. */
  private record Collected(Used used, WitnessSet.Redeemer redeemer, List<byte[]> arguments) {}

  /** One sub-transaction: its body, its witnesses and the purposes it uses. */
  private record SubLevel(SubTransaction sub, Witnesses witnesses, List<Used> used) {}

  /** The top level and the sub-transactions as one batch, scripts resolved once. */
  private record Batch(
      Witnesses topWitnesses,
      List<Used> topUsed,
      List<SubLevel> subs,
      List<CollectError> missingScripts) {

    static Batch of(
        DijkstraTx.DecodedTransaction transaction, Map<Transaction.Input, UtxoEntry> utxo) {
      return of(transaction, utxo, new WitnessCache());
    }

    /**
     * {@link #of(DijkstraTx.DecodedTransaction, Map)} sharing decoded witness sets through {@code
     * cache} with the other passes over the same transaction.
     */
    static Batch of(
        DijkstraTx.DecodedTransaction transaction,
        Map<Transaction.Input, UtxoEntry> utxo,
        WitnessCache cache) {
      DijkstraTransaction top = transaction.body();
      LeiosPrototype generation = top.prototype();
      Witnesses topWitnesses =
          cache.top(transaction.witnessSet(), transaction.rawWitnessSet(), generation);
      List<SubTransaction> subs = cache.subs(top);
      List<Witnesses> subWitnesses = new ArrayList<>(subs.size());
      for (int i = 0; i < subs.size(); i++) {
        subWitnesses.add(
            cache.sub(i, subs.get(i).witnessSet(), subs.get(i).rawWitnessSet(), generation));
      }
      return of(transaction, topWitnesses, subs, subWitnesses, utxo, cache);
    }

    /**
     * {@link #of(DijkstraTx.DecodedTransaction, Map)} over already-decoded witness sets, so a
     * caller that decoded them (like {@link DijkstraPhase2#hasPlutus}) does not decode them again.
     */
    static Batch of(
        DijkstraTx.DecodedTransaction transaction,
        Witnesses topWitnesses,
        List<SubTransaction> subs,
        List<Witnesses> subWitnesses,
        Map<Transaction.Input, UtxoEntry> utxo) {
      return of(transaction, topWitnesses, subs, subWitnesses, utxo, new WitnessCache());
    }

    /**
     * As {@link #of(DijkstraTx.DecodedTransaction, Witnesses, List, List, Map)}, sharing decoded
     * guards through {@code cache} with the other passes over the same transaction.
     */
    static Batch of(
        DijkstraTx.DecodedTransaction transaction,
        Witnesses topWitnesses,
        List<SubTransaction> subs,
        List<Witnesses> subWitnesses,
        Map<Transaction.Input, UtxoEntry> utxo,
        WitnessCache cache) {
      DijkstraTransaction top = transaction.body();
      // getDijkstraScriptsProvided: the top's, then each sub-transaction's (Map.unions keeps the
      // first; one hash names one script, so the order changes nothing). Keyed by the binary
      // script hash: equal exactly when the old hex keys were equal.
      Map<ByteBuffer, WitnessSet.PlutusScript> provided = new LinkedHashMap<>();
      addProvided(provided, top.conway(), topWitnesses, utxo);
      for (int i = 0; i < subs.size(); i++) {
        addProvided(provided, subs.get(i).body().conway(), subWitnesses.get(i), utxo);
      }
      Set<ByteBuffer> available = new HashSet<>(provided.keySet());
      addNativeProviders(available, top.conway(), topWitnesses, utxo);
      for (int i = 0; i < subs.size(); i++) {
        addNativeProviders(available, subs.get(i).body().conway(), subWitnesses.get(i), utxo);
      }
      List<CollectError> missing = new ArrayList<>();
      addMissingScripts(missing, top, utxo, available, cache);
      for (SubTransaction sub : subs) {
        addMissingScripts(missing, sub.body(), utxo, available, cache);
      }
      List<SubLevel> subLevels = new ArrayList<>(subs.size());
      for (int i = 0; i < subs.size(); i++) {
        subLevels.add(
            new SubLevel(
                subs.get(i), subWitnesses.get(i), used(subs.get(i).body(), utxo, provided, cache)));
      }
      return new Batch(
          topWitnesses, used(top, utxo, provided, cache), subLevels, List.copyOf(missing));
    }
  }

  private static void addNativeProviders(
      Set<ByteBuffer> provided,
      Transaction level,
      Witnesses witnesses,
      Map<Transaction.Input, UtxoEntry> utxo) {
    for (WitnessSet.NativeScriptWitness witness : witnesses.typed().nativeScripts()) {
      if (witness.script() != null) provided.add(ByteBuffer.wrap(witness.scriptHash()));
    }
    for (Transaction.Input input : level.readInputs()) {
      UtxoEntry entry = utxo.get(input);
      if (entry == null) continue;
      if (entry.referenceNativeScript() != null && entry.referenceNativeScript().script() != null) {
        provided.add(ByteBuffer.wrap(entry.referenceNativeScript().scriptHash()));
      } else if (entry.referenceScript() == null && entry.referenceScriptHash() != null) {
        // A stored Dijkstra guard (native tag 6) keeps its hash and has no tree. Phase 1
        // counts referenceScriptHash(); phase 2 must too, or the spend is MISSING_SCRIPT.
        // A Plutus reference script is not a native provider. Script bytes with no hash
        // stay unreadable and are not counted.
        provided.add(ByteBuffer.wrap(entry.referenceScriptHash()));
      }
    }
  }

  private static void addMissingScripts(
      List<CollectError> missing,
      DijkstraTransaction body,
      Map<Transaction.Input, UtxoEntry> utxo,
      Set<ByteBuffer> provided,
      WitnessCache cache) {
    for (ScriptPurposePlan.ScriptNeed need : ScriptPurposePlan.scriptsNeeded(body.conway(), utxo)) {
      if (!provided.contains(ByteBuffer.wrap(need.hash()))) {
        missing.add(
            new CollectError(
                CollectFailure.MISSING_SCRIPT,
                need.tag(),
                need.index(),
                OptionalInt.empty(),
                "required script has no usable provider"));
      }
    }
    List<Credential> guards = cache.guards(body).map(DijkstraGuards::credentials).orElse(List.of());
    for (int i = 0; i < guards.size(); i++) {
      Credential guard = guards.get(i);
      if (guard.isScript() && !provided.contains(ByteBuffer.wrap(guard.hash()))) {
        missing.add(
            new CollectError(
                CollectFailure.MISSING_SCRIPT,
                WitnessSet.Redeemer.Tag.GUARD,
                i,
                OptionalInt.empty(),
                "required script has no usable provider"));
      }
    }
  }

  /**
   * {@code getBabbageScriptsProvided} of one level, its Plutus scripts only (a native script runs
   * no phase 2): the reference scripts of its inputs and reference inputs, and its witness scripts.
   */
  private static void addProvided(
      Map<ByteBuffer, WitnessSet.PlutusScript> provided,
      Transaction level,
      Witnesses witnesses,
      Map<Transaction.Input, UtxoEntry> utxo) {
    for (Transaction.Input in : level.readInputs()) {
      UtxoEntry entry = utxo.get(in);
      if (entry != null && entry.referenceScript() != null) {
        // Prefer the entry's precomputed hash over re-running Blake2b-224 (identical bytes).
        byte[] scriptHash =
            entry.referenceScriptHash() != null
                ? entry.referenceScriptHash()
                : entry.referenceScript().scriptHash();
        provided.putIfAbsent(ByteBuffer.wrap(scriptHash), entry.referenceScript());
      }
    }
    for (WitnessSet.PlutusScript script : witnesses.plutusScripts()) {
      provided.putIfAbsent(ByteBuffer.wrap(script.scriptHash()), script);
    }
  }

  /**
   * The purposes of {@code body} whose needed script is a provided Plutus script, in the order of
   * {@code getDijkstraScriptsNeeded}: Conway's needs, then the guarding needs.
   */
  private static List<Used> used(
      DijkstraTransaction body,
      Map<Transaction.Input, UtxoEntry> utxo,
      Map<ByteBuffer, WitnessSet.PlutusScript> provided,
      WitnessCache cache) {
    List<Used> out = new ArrayList<>();
    for (ScriptPurposePlan.ScriptNeed need : ScriptPurposePlan.scriptsNeeded(body.conway(), utxo)) {
      byte[] hash = need.hash();
      WitnessSet.PlutusScript script = provided.get(ByteBuffer.wrap(hash));
      if (script != null) {
        out.add(new Used(need.tag(), need.index(), hash, script));
      }
    }
    List<Credential> guards = cache.guards(body).map(DijkstraGuards::credentials).orElse(List.of());
    for (int ix = 0; ix < guards.size(); ix++) {
      Credential guard = guards.get(ix);
      if (!guard.isScript()) {
        continue; // a key-hash guard is a required signer, not a script need
      }
      byte[] hash = guard.hash();
      WitnessSet.PlutusScript script = provided.get(ByteBuffer.wrap(hash));
      if (script != null) {
        out.add(new Used(WitnessSet.Redeemer.Tag.GUARD, ix, hash, script));
      }
    }
    return out;
  }

  /** {@code ltiScriptHashesUsed} ({@code toScriptHashByPurpose}) of a level's purposes used. */
  private static Map<V4TxInfoBuilder.Pointer, byte[]> hashesUsed(List<Used> used) {
    Map<V4TxInfoBuilder.Pointer, byte[]> out = new HashMap<>();
    for (Used u : used) {
      out.put(pointer(u.tag(), u.index()), u.hash());
    }
    return out;
  }

  private static V4TxInfoBuilder.Pointer pointer(WitnessSet.Redeemer.Tag tag, int index) {
    return new V4TxInfoBuilder.Pointer(V4TxInfoBuilder.Tag.of(tag), index);
  }

  private static List<V4TxInfoBuilder.Redeemer> v4Redeemers(WitnessSet witnesses) {
    List<V4TxInfoBuilder.Redeemer> out = new ArrayList<>();
    for (WitnessSet.Redeemer r : witnesses.redeemers()) {
      out.add(V4TxInfoBuilder.Redeemer.of(r));
    }
    return out;
  }

  // ---- arguments
  // ----------------------------------------------------------------------------------

  /** A PlutusV1-V3 refusal raised while collecting (a context error, so collection fails). */
  private static final class LegacyRefused extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final transient LegacyRefusal refusal;

    LegacyRefused(LegacyRefusal refusal) {
      super(refusal.upstreamName(), null, false, false);
      this.refusal = refusal;
    }
  }

  /**
   * The top level's translations, each built once and shared by every script that needs it, as
   * upstream's {@code TxInfoResult} holds one {@code TxInfo} per language for the transaction.
   */
  private static final class TopContext implements LevelArgs {
    private final DijkstraTx.DecodedTransaction transaction;
    private final Batch batch;
    private final Map<Transaction.Input, UtxoEntry> utxo;
    private final SlotTime slotTime;
    private final int protocolMajor;
    private final Map<V4TxInfoBuilder.Pointer, byte[]> topHashesUsed;

    private PlutusV4Data.TxInfo v4TxInfo;
    private byte[] v4TxInfoData;
    private V4TxInfoBuilder.ContextError v4TxInfoError;
    private Transaction legacyTransaction;
    private Phase2Validator.LegacyContextCache legacyContexts;
    private Optional<LegacyRefusal> cachedLegacyRefusal;
    private V4TxInfoBuilder.Level cachedTopLevel;
    private V4TxInfoBuilder.LevelCache topCache;
    private V4TopTxInfoBuilder.LevelInfo cachedTopLevelInfo;
    private List<V4TopTxInfoBuilder.LevelInfo> cachedSubLevelInfos;
    private List<V4TxInfoBuilder.LevelCache> cachedSubCaches;
    private List<PlutusV4Data.TxInfo> cachedSubInfos;
    private V4TxInfoBuilder.ContextError cachedSubInfosError;
    private V4TopTxInfoBuilder.CachedBatch cachedBatch;

    TopContext(
        DijkstraTx.DecodedTransaction transaction,
        Batch batch,
        Map<Transaction.Input, UtxoEntry> utxo,
        SlotTime slotTime,
        int protocolMajor) {
      this.transaction = transaction;
      this.batch = batch;
      this.utxo = utxo;
      this.slotTime = slotTime;
      this.protocolMajor = protocolMajor;
      this.topHashesUsed = hashesUsed(batch.topUsed());
    }

    @Override
    public LeiosPrototype prototype() {
      return transaction.body().prototype();
    }

    /** The arguments {@code used}'s script is applied to, or a context error. */
    @Override
    public List<byte[]> arguments(Used used, WitnessSet.Redeemer redeemer) {
      WitnessSet.PlutusScript.Language language = used.script().language();
      if (language == WitnessSet.PlutusScript.Language.V4) {
        return List.of(v4Context(used, redeemer));
      }
      if (legacyTransaction == null) {
        legacyTransaction = DijkstraLedgerValidator.conwayProjection(transaction);
      }
      // A V1/V2 context checks the Conway-only fields before the Dijkstra ones: upstream's V1 and
      // V2 toPlutusTxInfo call Conway.guardConwayFeaturesForPlutusV1V2 first, then
      // guardDijkstraFeaturesForPlutusV1toV3 (505fa722 eras/dijkstra/impl/src/Cardano/Ledger/
      // Dijkstra/TxInfo.hs:341-342, :400-401; the pin a8202cd7f3 :328-329, :394-395). The context
      // error travels as DijkstraContextError 16 (the ScriptContextBuilder.ContextError catch).
      if (language == WitnessSet.PlutusScript.Language.V1
          || language == WitnessSet.PlutusScript.Language.V2) {
        ScriptContextBuilder.guardConwayFeaturesForPlutusV1V2(legacyTransaction);
      }
      if (cachedLegacyRefusal == null) {
        cachedLegacyRefusal = legacyRefusal(transaction.body());
      }
      if (cachedLegacyRefusal.isPresent()) {
        throw new LegacyRefused(cachedLegacyRefusal.get());
      }
      // One context cache per top level: the sorted inputs, datums and TxInfos are shared by all
      // its V1/V2/V3 redeemers instead of being rebuilt per redeemer.
      if (legacyContexts == null) {
        legacyContexts =
            new Phase2Validator.LegacyContextCache(
                legacyTransaction,
                batch.topWitnesses().typed(),
                utxo,
                slotTime,
                Math.max(protocolMajor, 12));
      }
      // A top-level PlutusV3 script always translates at PV 12 or later, so
      // checkReferenceInputsNotDisjointFromInputs fires unconditionally in Dijkstra
      // (Dijkstra/TxInfo.hs:447-449), even when the surrounding block reports an older major.
      return Phase2Validator.legacyArguments(
          language,
          redeemer,
          legacyTransaction,
          batch.topWitnesses().typed(),
          utxo,
          slotTime,
          Math.max(protocolMajor, 12),
          legacyContexts);
    }

    /**
     * The top level's V4 {@code Level}: its body, redeemers and witness datums, no index — built
     * once and shared by every script of the transaction, with its pre-sorted views.
     */
    private V4TxInfoBuilder.Level topLevel() {
      if (cachedTopLevel == null) {
        WitnessSet typed = batch.topWitnesses().typed();
        cachedTopLevel =
            new V4TxInfoBuilder.Level(
                transaction.body(), v4Redeemers(typed), typed.plutusDatums(), OptionalLong.empty());
        topCache = V4TxInfoBuilder.LevelCache.of(transaction.body());
      }
      return cachedTopLevel;
    }

    /** The top level's pre-sorted views, built once with {@link #topLevel()}. */
    private V4TxInfoBuilder.LevelCache topCache() {
      topLevel();
      return topCache;
    }

    /** The top level's {@code LevelInfo}, built once and shared by every guarding script. */
    private V4TopTxInfoBuilder.LevelInfo topLevelInfo() {
      if (cachedTopLevelInfo == null) {
        cachedTopLevelInfo = new V4TopTxInfoBuilder.LevelInfo(topLevel(), topHashesUsed);
      }
      return cachedTopLevelInfo;
    }

    /** The top level's V4 {@code TxInfo}, built once; its context error, if any, every time. */
    private PlutusV4Data.TxInfo v4TxInfo() {
      if (v4TxInfoError != null) {
        throw v4TxInfoError;
      }
      if (v4TxInfo == null) {
        try {
          v4TxInfo = V4TxInfoBuilder.txInfo(topLevel(), topCache(), utxo, slotTime, topHashesUsed);
          v4TxInfoData = v4TxInfo.toData();
        } catch (V4TxInfoBuilder.ContextError e) {
          v4TxInfoError = e;
          throw e;
        }
      }
      return v4TxInfo;
    }

    /**
     * {@code mkPlutusWithContext} then {@code toPlutusV4Args}: the level's {@code TxInfo} first —
     * {@code mkPlutusWithContext} forces it before it calls {@code toPlutusArgs} (cardano-ledger
     * {@code 505fa722} / {@code 9df9f98c} {@code Alonzo/Plutus/TxInfo.hs:115-117}, HC86) — then the
     * purpose (which checks the pointer and its script hash), the spending datum, and the {@code
     * ScriptInfo} ({@code Dijkstra/TxInfo.hs:942-948}), whose {@code TopTxInfo} for a guarding
     * purpose judges each sub-transaction's {@code TxInfo} ({@code transGuardingTopTxInfo}, {@code
     * :834-856}) against the already-built top-level one.
     */
    private byte[] v4Context(Used used, WitnessSet.Redeemer redeemer) {
      DijkstraTransaction top = transaction.body();
      V4TxInfoBuilder.Pointer pointer = pointer(used.tag(), used.index());
      v4TxInfo();
      V4TxInfoBuilder.requireScriptPurpose(pointer, topCache(), topHashesUsed);
      Optional<byte[]> datum =
          Optional.ofNullable(
              Phase2Validator.spendingDatum(
                  redeemer, top.conway(), utxo, batch.topWitnesses().typed()));
      byte[] scriptInfo;
      if (used.tag() == WitnessSet.Redeemer.Tag.GUARD) {
        // The top level's TxInfo is already built (above); the sub-level TxInfos are judged in
        // the ScriptInfo's TopTxInfo (transGuardingTopTxInfo). Both are built at most once per
        // transaction; each guard then adds only its own datums.
        PlutusV4Data.TxInfo txInfo = v4TxInfo();
        List<PlutusV4Data.TxInfo> subInfos = subTxInfos();
        if (cachedBatch == null) {
          cachedBatch =
              V4TopTxInfoBuilder.cachedBatch(
                  topLevelInfo(),
                  topCache(),
                  txInfo,
                  subLevelInfos(),
                  subCaches(),
                  subInfos,
                  utxo,
                  slotTime);
        }
        scriptInfo =
            V4TxInfoBuilder.scriptInfo(
                pointer, topCache(), datum, Optional.of(cachedBatch.assembleData(used.hash())));
      } else {
        scriptInfo = V4TxInfoBuilder.scriptInfo(pointer, topCache(), datum, Optional.empty());
      }
      byte[] redeemerData =
          redeemer.redeemerCbor() != null
              ? redeemer.redeemerCbor()
              : ScriptDataBuilder.constr(0, List.of());
      return PlutusV4Data.scriptContext(v4TxInfoData, redeemerData, scriptInfo, used.hash());
    }

    /**
     * Each sub-transaction's level, {@code Just i}, with its own script hashes used — built once
     * and shared by every guarding script.
     */
    private List<V4TopTxInfoBuilder.LevelInfo> subLevelInfos() {
      if (cachedSubLevelInfos == null) {
        List<V4TopTxInfoBuilder.LevelInfo> out = new ArrayList<>(batch.subs().size());
        List<V4TxInfoBuilder.LevelCache> caches = new ArrayList<>(batch.subs().size());
        for (int i = 0; i < batch.subs().size(); i++) {
          SubLevel sub = batch.subs().get(i);
          WitnessSet typed = sub.witnesses().typed();
          out.add(
              new V4TopTxInfoBuilder.LevelInfo(
                  new V4TxInfoBuilder.Level(
                      sub.sub().body(),
                      v4Redeemers(typed),
                      typed.plutusDatums(),
                      OptionalLong.of(i)),
                  hashesUsed(sub.used())));
          caches.add(V4TxInfoBuilder.LevelCache.of(sub.sub().body()));
        }
        cachedSubLevelInfos = out;
        cachedSubCaches = caches;
      }
      return cachedSubLevelInfos;
    }

    /** One sub-transaction's level and hashes, shared with its {@link SubContext}. */
    V4TopTxInfoBuilder.LevelInfo subLevelInfo(int index) {
      return subLevelInfos().get(index);
    }

    /** One sub-transaction's pre-sorted views, shared with its {@link SubContext}. */
    V4TxInfoBuilder.LevelCache subLevelCache(int index) {
      subLevelInfos();
      return cachedSubCaches.get(index);
    }

    /** Every sub-transaction's pre-sorted views, in order, shared with the TopTxInfo batch. */
    private List<V4TxInfoBuilder.LevelCache> subCaches() {
      subLevelInfos();
      return cachedSubCaches;
    }

    /**
     * Each sub-transaction's V4 {@code TxInfo}, translated at most once per transaction and shared
     * by every top-level guarding script (and by the {@link SubContext}s below). A translation
     * failure is cached and rethrown on every later use, so every guard records the same {@code
     * SubTxContextError}.
     */
    private List<PlutusV4Data.TxInfo> subTxInfos() {
      if (cachedSubInfosError != null) {
        throw cachedSubInfosError;
      }
      if (cachedSubInfos == null) {
        try {
          cachedSubInfos =
              V4TopTxInfoBuilder.subTxInfos(subLevelInfos(), cachedSubCaches, utxo, slotTime);
        } catch (V4TxInfoBuilder.ContextError e) {
          cachedSubInfosError = e;
          throw e;
        }
      }
      return cachedSubInfos;
    }

    /**
     * The already-translated {@code TxInfo} of sub-transaction {@code index} for its {@link
     * SubContext}, or {@code null} when the sub-transactions do not translate (the sub level then
     * falls back to translating itself, recording its own error as before).
     */
    PlutusV4Data.TxInfo cachedSubTxInfo(int index) {
      try {
        return subTxInfos().get(index);
      } catch (V4TxInfoBuilder.ContextError e) {
        return null;
      }
    }

    @Override
    public Optional<byte[]> encodeV4(V4TxInfoBuilder.ContextError e) {
      return Optional.ofNullable(encodeV4ContextErrorForLevel(e, topLevel(), subLevelInfos()));
    }

    @Override
    public Optional<byte[]> encodeConway(
        ScriptContextBuilder.ContextError e, WitnessSet.PlutusScript.Language language) {
      if (legacyTransaction == null) {
        legacyTransaction = DijkstraLedgerValidator.conwayProjection(transaction);
      }
      return Optional.ofNullable(
          DijkstraPhase2.encodeConwayContextError(
              e, language, legacyTransaction, transaction.rawBody()));
    }

    @Override
    public byte[] encodeLegacy(LegacyRefusal refusal) {
      return encodeLegacyRefusal(refusal, transaction.body());
    }
  }

  /**
   * One sub-transaction's translations. A V4 script is judged in this level alone: {@code
   * txInfoSubTxIx} is {@code Just i} and a guard carries no {@code TopTxInfo}. A V1–V3 script is
   * context error 19 ({@code UnsupportedScriptInSubTx}) and is not translated as Conway.
   */
  private static final class SubContext implements LevelArgs {
    private final SubLevel sub;
    private final int index;
    private final Map<Transaction.Input, UtxoEntry> utxo;
    private final SlotTime slotTime;
    private final PlutusV4Data.TxInfo precomputedTxInfo;
    private final V4TopTxInfoBuilder.LevelInfo levelInfo;
    private final V4TxInfoBuilder.LevelCache subCache;
    private V4TxInfoBuilder.Level level;
    private V4TxInfoBuilder.LevelCache cache;
    private Map<V4TxInfoBuilder.Pointer, byte[]> hashes;

    private PlutusV4Data.TxInfo v4TxInfo;
    private byte[] v4TxInfoData;
    private V4TxInfoBuilder.ContextError v4TxInfoError;

    SubContext(
        SubLevel sub,
        int index,
        Map<Transaction.Input, UtxoEntry> utxo,
        SlotTime slotTime,
        PlutusV4Data.TxInfo precomputedTxInfo,
        V4TopTxInfoBuilder.LevelInfo levelInfo,
        V4TxInfoBuilder.LevelCache subCache) {
      this.sub = sub;
      this.index = index;
      this.utxo = utxo;
      this.slotTime = slotTime;
      this.precomputedTxInfo = precomputedTxInfo;
      this.levelInfo = levelInfo;
      this.subCache = subCache;
    }

    /**
     * The level, cache, and hashes — reused from the top context's per-sub {@link
     * V4TopTxInfoBuilder.LevelInfo} and pre-sorted views, built there once for the sub-transaction
     * translations, instead of rebuilding them per script level.
     */
    private void ensureLevel() {
      if (level == null) {
        level = levelInfo.level();
        cache = subCache;
        hashes = levelInfo.scriptHashesUsed();
      }
    }

    @Override
    public LeiosPrototype prototype() {
      return sub.sub().body().prototype();
    }

    @Override
    public List<byte[]> arguments(Used used, WitnessSet.Redeemer redeemer) {
      WitnessSet.PlutusScript.Language language = used.script().language();
      if (language != WitnessSet.PlutusScript.Language.V4) {
        throw new UnsupportedInSub(language, sub.sub().body().txId());
      }
      return List.of(v4Context(used, redeemer));
    }

    /**
     * {@code mkPlutusWithContext} then {@code toPlutusV4Args} of this sub-transaction, with an
     * empty {@code TopTxInfo}: the level's {@code TxInfo} first (HC86, see the top-level
     * counterpart), then the purpose, the spending datum and the {@code ScriptInfo}.
     */
    private byte[] v4Context(Used used, WitnessSet.Redeemer redeemer) {
      ensureLevel();
      DijkstraTransaction body = sub.sub().body();
      V4TxInfoBuilder.Pointer pointer = pointer(used.tag(), used.index());
      v4TxInfo();
      V4TxInfoBuilder.requireScriptPurpose(pointer, cache, hashes);
      Optional<byte[]> datum =
          Optional.ofNullable(
              Phase2Validator.spendingDatum(
                  redeemer, body.conway(), utxo, sub.witnesses().typed()));
      byte[] scriptInfo = V4TxInfoBuilder.scriptInfo(pointer, cache, datum, Optional.empty());
      byte[] redeemerData =
          redeemer.redeemerCbor() != null
              ? redeemer.redeemerCbor()
              : ScriptDataBuilder.constr(0, List.of());
      return PlutusV4Data.scriptContext(v4TxInfoData, redeemerData, scriptInfo, used.hash());
    }

    private PlutusV4Data.TxInfo v4TxInfo() {
      if (v4TxInfoError != null) {
        throw v4TxInfoError;
      }
      if (v4TxInfo == null) {
        if (precomputedTxInfo != null) {
          v4TxInfo = precomputedTxInfo;
          v4TxInfoData = v4TxInfo.toData();
          return v4TxInfo;
        }
        try {
          v4TxInfo = V4TxInfoBuilder.txInfo(level, cache, utxo, slotTime, hashes);
          v4TxInfoData = v4TxInfo.toData();
        } catch (V4TxInfoBuilder.ContextError e) {
          v4TxInfoError = e;
          throw e;
        }
      }
      return v4TxInfo;
    }

    @Override
    public Optional<byte[]> encodeV4(V4TxInfoBuilder.ContextError error) {
      ensureLevel();
      return Optional.ofNullable(encodeV4ContextErrorForLevel(error, level, List.of()));
    }

    @Override
    public Optional<byte[]> encodeConway(
        ScriptContextBuilder.ContextError error, WitnessSet.PlutusScript.Language language) {
      return Optional.ofNullable(
          DijkstraPhase2.encodeConwayContextError(
              error, language, sub.sub().body().conway(), sub.sub().rawBody()));
    }

    @Override
    public byte[] encodeLegacy(LegacyRefusal refusal) {
      return encodeLegacyRefusal(refusal, sub.sub().body());
    }
  }

  // ---- DijkstraContextError CBOR encoding (505fa722, Dijkstra/TxInfo.hs:253-288) ---------------

  private static final int LENGTH_THRESHOLD = 23;
  private static final long SET_TAG = 258;

  private static final Comparator<byte[]> ACCOUNT_ADDRESS_ORDER =
      (a, b) -> {
        int netCmp = Integer.compare(a[0] & 0x0f, b[0] & 0x0f);
        if (netCmp != 0) {
          return netCmp;
        }
        int kindA = (a[0] & 0x10) != 0 ? 0 : 1; // ScriptHashObj < KeyHashObj
        int kindB = (b[0] & 0x10) != 0 ? 0 : 1;
        int kindCmp = Integer.compare(kindA, kindB);
        return kindCmp != 0 ? kindCmp : Arrays.compareUnsigned(a, 1, 29, b, 1, 29);
      };

  /**
   * Encode {@code UnsupportedScriptInSubTx lang txId} ({@code DijkstraContextError} tag 19, {@code
   * Dijkstra/TxInfo.hs:280} at {@code 505fa722}): {@code [19, uint_lang, bstr32_txId]}.
   */
  public static byte[] encodeUnsupportedScriptInSubTx(
      WitnessSet.PlutusScript.Language language, byte[] subTxId) {
    Objects.requireNonNull(language, "language");
    Objects.requireNonNull(subTxId, "subTxId");
    if (subTxId.length != 32) {
      throw new IllegalArgumentException("subTxId must be 32 bytes, was " + subTxId.length);
    }
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(19)
        .writeUInt(language.ordinal())
        .writeBytes(subTxId)
        .toByteArray();
  }

  private static byte[] encodeLegacyRefusal(LegacyRefusal refusal, DijkstraTransaction top) {
    CborWriter w = new CborWriter();
    // #6382 renumbered the DijkstraContextError summands from 22 on under the 11.3.0 pin; the
    // TRANSACTION's own generation decides the tag (not the armed global) — the refusal was judged
    // on top.prototype(). (The required-guards payload SHAPE below stays on the armed pin.)
    int tag = refusal.dijkstraTagFor(top.prototype());
    switch (refusal) {
      case DIRECT_DEPOSITS_NOT_SUPPORTED -> {
        List<DirectDeposits.Entry> entries =
            new ArrayList<>(
                top.directDepositsDecoded().map(DirectDeposits::entries).orElse(List.of()));
        entries.sort(
            Comparator.comparing(DirectDeposits.Entry::rewardAccount, ACCOUNT_ADDRESS_ORDER));
        w.writeArrayHeader(2).writeUInt(tag).writeMapHeader(entries.size());
        for (DirectDeposits.Entry e : entries) {
          w.writeBytes(e.rewardAccount()).writeUInt(e.coin());
        }
      }
      case ACCOUNT_BALANCE_INTERVALS_NOT_SUPPORTED -> {
        writeBalanceIntervalRefusal(
            w,
            tag,
            top.accountBalanceIntervalsDecoded()
                .map(AccountBalanceIntervals::entries)
                .orElse(List.of()));
      }
      case STARTING_ACCOUNT_BALANCE_INTERVALS_NOT_SUPPORTED -> {
        // #6382: the same map form under summand 22, over the starting intervals (key 27).
        writeBalanceIntervalRefusal(
            w,
            tag,
            top.startingAccountBalanceIntervalsDecoded()
                .map(AccountBalanceIntervals::entries)
                .orElse(List.of()));
      }
      case GUARD_SCRIPT_HASHES_NOT_SUPPORTED -> {
        List<byte[]> hashes =
            top.guardsDecoded().map(DijkstraGuards::scriptHashes).orElse(List.of());
        w.writeArrayHeader(2).writeUInt(tag);
        boolean indef = beginColl(w, hashes.size());
        for (byte[] sh : hashes) {
          w.writeBytes(sh);
        }
        endColl(w, indef);
      }
      case REQUIRED_TOP_LEVEL_GUARDS_NOT_SUPPORTED -> {
        List<RequiredTopLevelGuards.Entry> entries =
            new ArrayList<>(
                top.requiredTopLevelGuardsDecoded()
                    .map(RequiredTopLevelGuards::entries)
                    .orElse(List.of()));
        entries.sort(
            Comparator.comparing(
                RequiredTopLevelGuards.Entry::credential, Credential.LEDGER_ORDER));
        w.writeArrayHeader(2).writeUInt(tag);
        // Phase 2 already requires a W42 transaction prototype (requireW41). The W41 map is the
        // bytes while this process has not armed W42 (the mempool W41 pin decodes at W42, so the
        // payload SHAPE follows the armed pin, unlike the tag above). cardano-ledger 9df9f98c
        // Dijkstra/TxInfo.hs encodes this summand (23 below W51A, 24 from it, #6382) as
        // NonEmptySet (Credential Guard): the V1–V3 refusal drops the datum
        // (NES.fromSet $ Map.keysSet). The set is tag 258 plus the array, script credential first.
        if (LeiosPrototype.active().atLeast(LeiosPrototype.W42)) {
          w.writeTag(SET_TAG);
          boolean indef = beginColl(w, entries.size());
          for (RequiredTopLevelGuards.Entry e : entries) {
            Credential c = e.credential();
            w.writeArrayHeader(2).writeUInt(c.isScript() ? 1 : 0).writeBytes(c.hash());
          }
          endColl(w, indef);
        } else {
          w.writeMapHeader(entries.size());
          for (RequiredTopLevelGuards.Entry e : entries) {
            Credential c = e.credential();
            w.writeArrayHeader(2).writeUInt(c.isScript() ? 1 : 0).writeBytes(c.hash());
            if (e.datum().isPresent()) {
              w.writeArrayHeader(1).writeEncoded(e.datum().get());
            } else {
              w.writeArrayHeader(0);
            }
          }
        }
      }
    }
    return w.toByteArray();
  }

  /**
   * The {@code [tag, {account => interval}]} form shared by {@code
   * AccountBalanceIntervalsNotSupported} (tag 21) and {@code
   * StartingAccountBalanceIntervalsNotSupported} (tag 22, #6382): entries in account-address order,
   * an exact interval as its coin, a range as {@code [lower, upper)} with {@code null} for an
   * absent bound.
   */
  private static void writeBalanceIntervalRefusal(
      CborWriter w, int tag, List<AccountBalanceIntervals.Entry> entries) {
    List<AccountBalanceIntervals.Entry> sorted = new ArrayList<>(entries);
    sorted.sort(
        (a, b) ->
            ACCOUNT_ADDRESS_ORDER.compare(
                ((AccountBalanceIntervals.RewardAccountKey) a.account()).address(),
                ((AccountBalanceIntervals.RewardAccountKey) b.account()).address()));
    w.writeArrayHeader(2).writeUInt(tag).writeMapHeader(sorted.size());
    for (AccountBalanceIntervals.Entry e : sorted) {
      byte[] addr = ((AccountBalanceIntervals.RewardAccountKey) e.account()).address();
      w.writeBytes(addr);
      AccountBalanceIntervals.Interval iv = e.interval();
      if (iv.exactBalance().isPresent()) {
        w.writeUInt(iv.exactBalance().getAsLong());
      } else {
        w.writeArrayHeader(2);
        if (iv.inclusiveLowerBound().isPresent()) {
          w.writeUInt(iv.inclusiveLowerBound().getAsLong());
        } else {
          w.writeNull();
        }
        if (iv.exclusiveUpperBound().isPresent()) {
          w.writeUInt(iv.exclusiveUpperBound().getAsLong());
        } else {
          w.writeNull();
        }
      }
    }
  }

  private static byte[] encodeV4ContextErrorForLevel(
      V4TxInfoBuilder.ContextError e,
      V4TxInfoBuilder.Level level,
      List<V4TopTxInfoBuilder.LevelInfo> subLevels) {
    return switch (e.reason()) {
      case SUB_TX_CONTEXT_ERROR -> {
        byte[] subTxId = e.subTxId().orElseThrow();
        V4TxInfoBuilder.ContextError innerErr = e.subTxError().orElseThrow();
        V4TxInfoBuilder.Level subLevel = level;
        for (V4TopTxInfoBuilder.LevelInfo info : subLevels) {
          if (Arrays.equals(info.level().body().txId(), subTxId)) {
            subLevel = info.level();
            break;
          }
        }
        byte[] innerCbor = encodeV4ContextErrorForLevel(innerErr, subLevel, List.of());
        if (innerCbor == null) {
          yield null;
        }
        yield new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(17)
            .writeBytes(subTxId)
            .writeEncoded(innerCbor)
            .toByteArray();
      }
      case POINTER_PRESENT_IN_OUTPUT -> {
        CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(18);
        writeTxOutSource(w, detailAfterColon(e.getMessage()));
        yield w.toByteArray();
      }
      case SCRIPT_HASH_NOT_FOUND_FOR_PURPOSE -> {
        long[] ptr = parsePointer(detailAfterColon(e.getMessage()));
        // Tag 24 below W51A, 25 from it: #6382 inserted StartingAccountBalanceIntervalsNotSupported
        // at 22 and shifted every following summand by one. The LEVEL's own generation decides
        // (level.body().prototype()), never the armed global.
        int scriptHashTag =
            level != null
                    && level.body().prototype().atLeast(LeiosPrototype.W51A)
                ? 25
                : 24;
        yield new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(scriptHashTag)
            .writeArrayHeader(2)
            .writeUInt(ptr[0])
            .writeUInt(ptr[1])
            .toByteArray();
      }
      case TRANSLATION_LOGIC_MISSING_INPUT -> {
        Transaction.Input in = parseTxIn(detailAfterColon(e.getMessage()));
        yield encodeMissingInput16(in);
      }
      case BYRON_TX_OUT_IN_CONTEXT -> {
        CborWriter w =
            new CborWriter()
                .writeArrayHeader(2)
                .writeUInt(16)
                .writeArrayHeader(2)
                .writeUInt(8)
                .writeArrayHeader(2)
                .writeUInt(0);
        writeTxOutSource(w, detailAfterColon(e.getMessage()));
        yield w.toByteArray();
      }
      case REDEEMER_POINTER_POINTS_TO_NOTHING -> {
        long[] ptr = parsePointer(detailAfterColon(e.getMessage()));
        yield new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(16)
            .writeArrayHeader(2)
            .writeUInt(8)
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(ptr[0])
            .writeUInt(ptr[1])
            .toByteArray();
      }
      case REFERENCE_INPUTS_NOT_DISJOINT_FROM_INPUTS -> {
        Transaction tx = level.body().conway();
        List<Transaction.Input> sortedInputs = ScriptContextBuilder.sortedInputs(tx.inputs());
        Set<Transaction.Input> refs = new HashSet<>(tx.referenceInputs());
        List<Transaction.Input> both = sortedInputs.stream().filter(refs::contains).toList();
        CborWriter w =
            new CborWriter().writeArrayHeader(2).writeUInt(16).writeArrayHeader(2).writeUInt(15);
        boolean indef = beginColl(w, both.size());
        for (Transaction.Input in : both) {
          w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
        }
        endColl(w, indef);
        yield w.toByteArray();
      }
      case TIME_TRANSLATION_PAST_HORIZON ->
          encodeTimeTranslationPastHorizon16(detailAfterColon(e.getMessage()));
    };
  }

  private static byte[] encodeConwayContextError(
      ScriptContextBuilder.ContextError e,
      WitnessSet.PlutusScript.Language language,
      Transaction legacyTx,
      byte[] rawBody) {
    if (language == WitnessSet.PlutusScript.Language.V1
        || language == WitnessSet.PlutusScript.Language.V2) {
      Optional<ConwayApplyTxErr> v1v2 =
          HardForkApplyTxErrCodec.plutusV1V2ContextError(legacyTx, rawBody);
      if (v1v2.isPresent() && v1v2.get() instanceof ConwayApplyTxErr.BadTranslation bt) {
        return new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(16)
            .writeEncoded(bt.contextError())
            .toByteArray();
      }
    }
    String detail = detailAfterColon(e.getMessage());
    return switch (e.reason()) {
      case TRANSLATION_LOGIC_MISSING_INPUT -> {
        String ref =
            detail.startsWith("TxOutFromInput ")
                ? detail.substring("TxOutFromInput ".length()).trim()
                : detail;
        yield encodeMissingInput16(parseTxIn(ref));
      }
      case BYRON_TX_OUT_IN_CONTEXT -> {
        CborWriter w =
            new CborWriter()
                .writeArrayHeader(2)
                .writeUInt(16)
                .writeArrayHeader(2)
                .writeUInt(8)
                .writeArrayHeader(2)
                .writeUInt(0);
        writeTxOutSource(w, detail);
        yield w.toByteArray();
      }
      case INLINE_DATUMS_NOT_SUPPORTED -> {
        CborWriter w =
            new CborWriter()
                .writeArrayHeader(2)
                .writeUInt(16)
                .writeArrayHeader(2)
                .writeUInt(8)
                .writeArrayHeader(2)
                .writeUInt(4);
        writeTxOutSource(w, detail);
        yield w.toByteArray();
      }
      case REFERENCE_SCRIPTS_NOT_SUPPORTED -> {
        CborWriter w =
            new CborWriter()
                .writeArrayHeader(2)
                .writeUInt(16)
                .writeArrayHeader(2)
                .writeUInt(8)
                .writeArrayHeader(2)
                .writeUInt(5);
        writeTxOutSource(w, detail);
        yield w.toByteArray();
      }
      case REFERENCE_INPUTS_NOT_SUPPORTED -> {
        List<Transaction.Input> refs =
            ScriptContextBuilder.sortedInputs(legacyTx.referenceInputs());
        CborWriter w =
            new CborWriter()
                .writeArrayHeader(2)
                .writeUInt(16)
                .writeArrayHeader(2)
                .writeUInt(8)
                .writeArrayHeader(2)
                .writeUInt(6)
                .writeTag(SET_TAG);
        boolean indef = beginColl(w, refs.size());
        for (Transaction.Input in : refs) {
          w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
        }
        endColl(w, indef);
        yield w.toByteArray();
      }
      case CERTIFICATE_NOT_SUPPORTED ->
          new CborWriter()
              .writeArrayHeader(2)
              .writeUInt(16)
              .writeArrayHeader(2)
              .writeUInt(8)
              .writeArrayHeader(2)
              .writeUInt(8)
              .writeArrayHeader(2)
              .writeUInt(9)
              .writeEncoded(firstUnsupportedCertCbor(rawBody))
              .toByteArray();
      case REDEEMER_POINTER_POINTS_TO_NOTHING -> {
        long[] ptr = parseRedeemerPointer(detail);
        yield new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(16)
            .writeArrayHeader(2)
            .writeUInt(8)
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(ptr[0])
            .writeUInt(ptr[1])
            .toByteArray();
      }
      case CURRENT_TREASURY_FIELD_NOT_SUPPORTED ->
          new CborWriter()
              .writeArrayHeader(2)
              .writeUInt(16)
              .writeArrayHeader(2)
              .writeUInt(11)
              .writeUInt(legacyTx.currentTreasuryValue())
              .toByteArray();
      case VOTING_PROCEDURES_FIELD_NOT_SUPPORTED, PROPOSAL_PROCEDURES_FIELD_NOT_SUPPORTED ->
          throw new IllegalStateException(e.reason() + " raised without raw body field");
      case TREASURY_DONATION_FIELD_NOT_SUPPORTED ->
          new CborWriter()
              .writeArrayHeader(2)
              .writeUInt(16)
              .writeArrayHeader(2)
              .writeUInt(14)
              .writeUInt(legacyTx.donation())
              .toByteArray();
      case TIME_TRANSLATION_PAST_HORIZON -> encodeTimeTranslationPastHorizon16(detail);
      case REFERENCE_INPUTS_NOT_DISJOINT_FROM_INPUTS -> {
        // DijkstraContextError's ConwayContextError constructor (tag 16) around the Conway
        // ContextError tag 15 ([16, [15, nonEmptySet<TxIn>]]).
        List<Transaction.Input> refs = ScriptContextBuilder.sortedInputs(e.nonDisjointRefInputs());
        CborWriter w =
            new CborWriter()
                .writeArrayHeader(2)
                .writeUInt(16)
                .writeArrayHeader(2)
                .writeUInt(15)
                .writeTag(SET_TAG);
        boolean indef = beginColl(w, refs.size());
        for (Transaction.Input in : refs) {
          w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
        }
        endColl(w, indef);
        yield w.toByteArray();
      }
    };
  }

  private static byte[] encodeTimeTranslationPastHorizon16(String detail) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(16)
        .writeArrayHeader(2)
        .writeUInt(8)
        .writeArrayHeader(2)
        .writeUInt(8)
        .writeArrayHeader(2)
        .writeUInt(7)
        .writeText(detail)
        .toByteArray();
  }

  private static byte[] encodeMissingInput16(Transaction.Input in) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(16)
        .writeArrayHeader(2)
        .writeUInt(8)
        .writeArrayHeader(2)
        .writeUInt(8)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeBytes(in.txId())
        .writeUInt(in.index())
        .toByteArray();
  }

  private static void writeTxOutSource(CborWriter w, String detail) {
    if (detail.startsWith("TxOutFromInput ")) {
      Transaction.Input in = parseTxIn(detail.substring("TxOutFromInput ".length()).trim());
      w.writeArrayHeader(2)
          .writeUInt(0)
          .writeArrayHeader(2)
          .writeBytes(in.txId())
          .writeUInt(in.index());
    } else if (detail.startsWith("TxOutFromOutput ")) {
      long ix = Long.parseUnsignedLong(detail.substring("TxOutFromOutput ".length()).trim());
      w.writeArrayHeader(2).writeUInt(1).writeUInt(ix);
    } else {
      throw new IllegalStateException("unrecognised TxOutSource detail: " + detail);
    }
  }

  private static Transaction.Input parseTxIn(String text) {
    int hash = text.indexOf('#');
    byte[] txId = HEX.parseHex(text.substring(0, hash));
    long ix = Long.parseUnsignedLong(text.substring(hash + 1));
    return new Transaction.Input(txId, ix);
  }

  private static long[] parsePointer(String detail) {
    int sp = detail.indexOf(' ');
    V4TxInfoBuilder.Tag tag = V4TxInfoBuilder.Tag.valueOf(detail.substring(0, sp));
    long ix = Long.parseUnsignedLong(detail.substring(sp + 1));
    return new long[] {tag.ordinal(), ix};
  }

  private static long[] parseRedeemerPointer(String detail) {
    String prefix = "guarding redeemer ";
    if (detail.startsWith(prefix)) {
      int sp = detail.indexOf(' ', prefix.length());
      long ix =
          sp > prefix.length()
              ? Long.parseUnsignedLong(detail.substring(prefix.length(), sp))
              : Long.parseUnsignedLong(detail.substring(prefix.length()).trim());
      return new long[] {WitnessSet.Redeemer.Tag.GUARD.ordinal(), ix};
    }
    if (detail.startsWith("(") && detail.endsWith(")")) {
      String inner = detail.substring(1, detail.length() - 1);
      int comma = inner.indexOf(',');
      String tagName = inner.substring(0, comma).trim();
      long ix = Long.parseUnsignedLong(inner.substring(comma + 1).trim());
      return new long[] {WitnessSet.Redeemer.Tag.valueOf(tagName).ordinal(), ix};
    }
    return parsePointer(detail);
  }

  private static byte[] firstUnsupportedCertCbor(byte[] rawBody) {
    if (rawBody != null) {
      CborReader r = new CborReader(MemorySegment.ofArray(rawBody));
      long fields = r.readMapHeader();
      for (long i = 0; fields < 0 ? !r.tryReadBreak() : i < fields; i++) {
        long key = r.readUInt();
        if (key != 4) {
          r.skipValue();
          continue;
        }
        if (r.peekMajorType() == 6) {
          r.readTag();
        }
        long count = r.readArrayHeader();
        for (long j = 0; count < 0 ? !r.tryReadBreak() : j < count; j++) {
          byte[] certBytes = CborSegments.bytes(r.readRawItem());
          CborReader cr = new CborReader(MemorySegment.ofArray(certBytes));
          cr.readArrayHeader();
          long certTag = cr.readUInt();
          // Tags 0..4 and 7..8 (RegDepositTxCert, UnRegDepositTxCert) are supported in V1/V2;
          // tags 5..6 and >= 9 are unsupported in legacy Plutus contexts.
          if (certTag >= 5 && certTag != 7 && certTag != 8) {
            return certBytes;
          }
        }
      }
    }
    throw new IllegalStateException(
        "CertificateNotSupported raised without an unsupported certificate in rawBody");
  }

  private static String detailAfterColon(String msg) {
    int colon = msg.indexOf(": ");
    return colon >= 0 ? msg.substring(colon + 2) : msg;
  }

  private static boolean beginColl(CborWriter w, int size) {
    if (size <= LENGTH_THRESHOLD) {
      w.writeArrayHeader(size);
      return false;
    }
    w.beginIndefiniteArray();
    return true;
  }

  private static void endColl(CborWriter w, boolean indef) {
    if (indef) {
      w.writeBreak();
    }
  }
}
