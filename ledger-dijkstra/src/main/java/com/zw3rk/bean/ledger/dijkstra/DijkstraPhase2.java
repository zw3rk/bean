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
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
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
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * Phase 2 of a Dijkstra transaction under rc-2026w41: Plutus V4 step L5 of the w41 work (J4),
 * joined with step E5 (a PlutusV4 script must end in unit).
 *
 * <p>The rule is cardano-ledger {@code 505fa72260632fca6df33e18e18719730bf9a460} (the owner's W41
 * reference, ruling of 2026-10-14), {@code eras/} below:
 *
 * <ol>
 *   <li><b>Only the top-level transaction's scripts run.</b> UTXOS evaluates {@code
 *       plutusScriptsWithContextStAnnTx} of the top ({@code
 *       conway/impl/src/Cardano/Ledger/Conway/Rules/Utxos.hs:248}, {@code
 *       babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:130-160}), which for the top is
 *       {@code dsattPlutusScriptsWithContext} alone ({@code
 *       dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:258-270}), built from the top body's own
 *       needs ({@code dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:110-170}). A script a
 *       sub-transaction needs is never run (specification 4.2; the pin {@code a8202cd7f3} has the
 *       same top-only collection, {@code Dijkstra/UTxO.hs:238-250}, {@code Dijkstra.hs:156-157}).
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
 *       id). Context error 19 ({@code UnsupportedScriptInSubTx}, {@code :521-532}) is a V1-V3
 *       script of a sub-transaction, which is never collected (1.), so it is not reached. Upstream
 *       runs Conway's {@code guardConwayFeaturesForPlutusV1V2} before these for V1 and V2 ({@code
 *       :341}, {@code :400}); bean's V1/V2 context does not model that guard on any network, here
 *       as in Conway.
 *   <li><b>Evaluation</b> ({@link Phase2Validator#evaluateWithArguments}): each script within its
 *       redeemer's execution units, under the plutus release of the generation (plutus 1.71 for
 *       W41: PlutusV3's profile at protocol version 12 for V3 and V4, which must end in unit; V1/V2
 *       variant F). The verdict is valid iff every script passes; the caller compares it with the
 *       transaction's {@code is_valid}.
 * </ol>
 *
 * <p>{@code maxTxExUnits} is a phase-1 rule ({@code Alonzo.validateExUnitsTooBigUTxO}, {@code
 * dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:414-415}) over the top transaction's
 * redeemers; bean checks it over the top witness set ({@code LedgerValidator.requireExUnits}), not
 * here. {@code TimeTranslationPastHorizon} (a validity bound past the hard-fork horizon) is not
 * modelled: bean's {@link SlotTime} is a fixed schedule with no horizon, the same for every
 * language and era; modelling it needs the consensus horizon, not a phase-2 rule.
 *
 * <p><b>Generation.</b> A rule of {@link LeiosPrototype#W41}. The live testnet's {@code d93c6546}
 * runs no V4 script ({@code eraMaxLanguage = PlutusV3}, {@code Dijkstra/Scripts.hs:469}) and keeps
 * the J4 deferral; a transaction decoded under an earlier generation is refused here. The pin
 * {@code a8202cd7f3} builds an older V4 context (no {@code TopTxInfo}) and the relays' {@code
 * cardano-ledger-conway-1.22.1.0} stubs V4 and lacks the V1-V3 refusals; neither runs on a network
 * bean follows with V4 scripts.
 *
 * <p>Plutus V4 step L6 wires it into the block path's phase-2 pass ({@code BlockValidator} in
 * {@code node-app}), for every rc-2026w41 transaction the Conway decoder keeps as raw parts; {@link
 * DijkstraLedgerValidator} judges the same transactions' phase 1. The mempool does not admit such a
 * transaction (its Conway decoder refuses it), so it has no caller there.
 */
public final class DijkstraPhase2 {

  private DijkstraPhase2() {}

  private static final HexFormat HEX = HexFormat.of();

  // ---- results --------------------------------------------------------------------------------

  /** Why a script used could not be collected: upstream's {@code CollectError} constructors. */
  public enum CollectFailure {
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
   */
  public record CollectError(
      CollectFailure failure,
      WitnessSet.Redeemer.Tag tag,
      int index,
      OptionalInt contextErrorTag,
      String detail) {

    public CollectError {
      Objects.requireNonNull(failure, "failure");
      Objects.requireNonNull(tag, "tag");
      Objects.requireNonNull(contextErrorTag, "contextErrorTag");
      Objects.requireNonNull(detail, "detail");
    }
  }

  /** One script used by the top level, and its run. */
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

    /** The {@code DijkstraContextError} CBOR tag. */
    public int dijkstraTag() {
      return dijkstraTag;
    }
  }

  /**
   * The first refusal {@code guardDijkstraFeaturesForPlutusV1toV3} raises for the top body, in its
   * order: direct deposits, account balance intervals, required top-level guards, script-hash
   * guards. A field present but empty refuses nothing ({@code unless (null ...)}).
   */
  public static Optional<LegacyRefusal> legacyRefusal(DijkstraTransaction top) {
    if (!top.directDepositsDecoded().map(d -> d.entries().isEmpty()).orElse(true)) {
      return Optional.of(LegacyRefusal.DIRECT_DEPOSITS_NOT_SUPPORTED);
    }
    if (!top.accountBalanceIntervalsDecoded().map(a -> a.entries().isEmpty()).orElse(true)) {
      return Optional.of(LegacyRefusal.ACCOUNT_BALANCE_INTERVALS_NOT_SUPPORTED);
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
     * Type {@code rawWitnessSet} of a transaction of {@code generation} ({@link LeiosPrototype#W41}
     * or later): key 8 is read by {@link DijkstraWitnessSet#plutusV4Scripts}, every other key by
     * the Conway decoder at decoder version 12.
     *
     * @throws IllegalStateException or {@link CborException} for a malformed witness set
     */
    public static Witnesses of(byte[] rawWitnessSet, LeiosPrototype generation) {
      requireW41(generation);
      return new Witnesses(
          ConwayTx.decodeWitnessSet(
              withoutPlutusV4Key(rawWitnessSet), TxEnvelope.DIJKSTRA_DECODER_VERSION, generation),
          DijkstraWitnessSet.plutusV4Scripts(rawWitnessSet, generation));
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

  /**
   * The witness-set map without key 8, every other entry's bytes verbatim, so the Conway decoder
   * reads the rest. A repeated key 8 is refused (the witness set is a {@code SparseKeyed} map).
   */
  private static byte[] withoutPlutusV4Key(byte[] rawWitnessSet) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawWitnessSet));
    long n = r.readMapHeader();
    List<byte[]> kept = new ArrayList<>();
    boolean seenKey8 = false;
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      long key = r.readUInt();
      byte[] value = CborSegments.bytes(r.readRawItem());
      if (key == 8) {
        if (seenKey8) {
          throw new IllegalStateException("duplicate witness_set key 8");
        }
        seenKey8 = true;
        continue;
      }
      kept.add(new CborWriter().writeUInt(key).writeEncoded(value).toByteArray());
    }
    if (r.hasRemaining()) {
      throw new CborException("trailing bytes after transaction_witness_set");
    }
    CborWriter w = new CborWriter().writeMapHeader(kept.size());
    for (byte[] entry : kept) {
      w.writeEncoded(entry);
    }
    return w.toByteArray();
  }

  // ---- phase 2 ----------------------------------------------------------------------------------

  /**
   * Whether {@code transaction} carries any Plutus witness script (V1 to V4) or, when {@code utxo}
   * is supplied, uses any provided Plutus script (including reference scripts and sub-transaction
   * scripts) at the top level.
   */
  public static boolean hasPlutus(
      DijkstraTx.DecodedTransaction transaction, Map<Transaction.Input, UtxoEntry> utxo) {
    DijkstraTransaction top = transaction.body();
    requireW41(top.prototype());
    Witnesses topWitnesses = Witnesses.of(transaction.rawWitnessSet(), top.prototype());
    if (!topWitnesses.plutusScripts().isEmpty()) {
      return true;
    }
    if (utxo == null) {
      return false;
    }
    return !Batch.of(transaction, utxo).topUsed().isEmpty();
  }

  /**
   * Phase 2 of the top-level {@code transaction}: collect every Plutus script the top body uses
   * and, when nothing fails collection, run each. The sub-transactions provide scripts and feed a
   * top-level guard's {@code TopTxInfo}; their own scripts do not run.
   *
   * @param transaction the transaction, decoded under {@link LeiosPrototype#W41} or later
   * @param utxo the UTxO the transaction is applied to (every level's inputs are resolved in it)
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
    DijkstraTransaction top = transaction.body();
    requireW41(top.prototype());
    Objects.requireNonNull(utxo, "utxo");
    Objects.requireNonNull(slotTime, "slotTime");
    Batch batch = Batch.of(transaction, utxo);

    Map<Long, WitnessSet.Redeemer> redeemers = new HashMap<>();
    for (WitnessSet.Redeemer r : batch.topWitnesses().typed().redeemers()) {
      redeemers.put(pointerKey(r.tag(), r.index()), r);
    }
    TopContext context = new TopContext(transaction, batch, utxo, slotTime, protocolMajor);
    List<CollectError> errors = new ArrayList<>();
    List<Collected> collected = new ArrayList<>();
    for (Used used : batch.topUsed()) {
      WitnessSet.Redeemer redeemer = redeemers.get(pointerKey(used.tag(), used.index()));
      if (redeemer == null) {
        errors.add(error(CollectFailure.NO_REDEEMER, used, OptionalInt.empty(), "no redeemer"));
        continue;
      }
      WitnessSet.PlutusScript.Language language = used.script().language();
      if (!Phase2Validator.hasCostModel(language, pparams)) {
        errors.add(
            error(CollectFailure.NO_COST_MODEL, used, OptionalInt.empty(), "Plutus" + language));
        continue;
      }
      try {
        collected.add(new Collected(used, redeemer, context.arguments(used, redeemer)));
      } catch (V4TxInfoBuilder.ContextError e) {
        errors.add(
            error(
                CollectFailure.BAD_TRANSLATION,
                used,
                OptionalInt.of(e.reason().dijkstraTag()),
                e.getMessage()));
      } catch (LegacyRefused e) {
        errors.add(
            error(
                CollectFailure.BAD_TRANSLATION,
                used,
                OptionalInt.of(e.refusal.dijkstraTag()),
                e.refusal.upstreamName()));
      } catch (ScriptContextBuilder.ContextError e) {
        // A Conway context error travels as DijkstraContextError 16 (ConwayContextError).
        errors.add(error(CollectFailure.BAD_TRANSLATION, used, OptionalInt.of(16), e.getMessage()));
      } catch (IllegalStateException e) {
        // A translation bean refuses without a typed error (e.g. a purpose the language's context
        // cannot express, upstream's PlutusPurposeNotSupported): refused, as upstream refuses it.
        errors.add(error(CollectFailure.BAD_TRANSLATION, used, OptionalInt.empty(), e.toString()));
      }
    }
    if (!errors.isEmpty()) {
      return new Result(errors, List.of());
    }
    List<ScriptRun> runs = new ArrayList<>(collected.size());
    for (Collected c : collected) {
      Phase2Validator.ScriptRun run =
          Phase2Validator.evaluateWithArguments(
              c.used().script(),
              c.arguments(),
              c.redeemer().exUnitsMem(),
              c.redeemer().exUnitsSteps(),
              pparams,
              protocolMajor,
              top.prototype());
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

  private static CollectError error(
      CollectFailure failure, Used used, OptionalInt tag, String detail) {
    return new CollectError(failure, used.tag(), used.index(), tag, detail);
  }

  private static void requireW41(LeiosPrototype generation) {
    if (!generation.atLeast(LeiosPrototype.W41)) {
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

  // ---- the batch: scripts provided, scripts used ----------------------------------------------

  /** A purpose of a level whose needed script is a provided Plutus script. */
  private record Used(
      WitnessSet.Redeemer.Tag tag, int index, byte[] hash, WitnessSet.PlutusScript script) {}

  /** A collected script: its purpose, its redeemer and the arguments it is applied to. */
  private record Collected(Used used, WitnessSet.Redeemer redeemer, List<byte[]> arguments) {}

  /** One sub-transaction: its body, its witnesses and the purposes it uses. */
  private record SubLevel(SubTransaction sub, Witnesses witnesses, List<Used> used) {}

  /** The top level and the sub-transactions as one batch, scripts resolved once. */
  private record Batch(Witnesses topWitnesses, List<Used> topUsed, List<SubLevel> subs) {

    static Batch of(
        DijkstraTx.DecodedTransaction transaction, Map<Transaction.Input, UtxoEntry> utxo) {
      DijkstraTransaction top = transaction.body();
      LeiosPrototype generation = top.prototype();
      Witnesses topWitnesses = Witnesses.of(transaction.rawWitnessSet(), generation);
      List<SubTransaction> subs = top.subTransactionsDecoded().orElse(List.of());
      List<Witnesses> subWitnesses = new ArrayList<>(subs.size());
      for (SubTransaction sub : subs) {
        subWitnesses.add(Witnesses.of(sub.rawWitnessSet(), generation));
      }
      // getDijkstraScriptsProvided: the top's, then each sub-transaction's (Map.unions keeps the
      // first; one hash names one script, so the order changes nothing).
      Map<String, WitnessSet.PlutusScript> provided = new LinkedHashMap<>();
      addProvided(provided, top.conway(), topWitnesses, utxo);
      for (int i = 0; i < subs.size(); i++) {
        addProvided(provided, subs.get(i).body().conway(), subWitnesses.get(i), utxo);
      }
      List<SubLevel> subLevels = new ArrayList<>(subs.size());
      for (int i = 0; i < subs.size(); i++) {
        subLevels.add(
            new SubLevel(
                subs.get(i), subWitnesses.get(i), used(subs.get(i).body(), utxo, provided)));
      }
      return new Batch(topWitnesses, used(top, utxo, provided), subLevels);
    }
  }

  /**
   * {@code getBabbageScriptsProvided} of one level, its Plutus scripts only (a native script runs
   * no phase 2): the reference scripts of its inputs and reference inputs, and its witness scripts.
   */
  private static void addProvided(
      Map<String, WitnessSet.PlutusScript> provided,
      Transaction level,
      Witnesses witnesses,
      Map<Transaction.Input, UtxoEntry> utxo) {
    for (Transaction.Input in : level.readInputs()) {
      UtxoEntry entry = utxo.get(in);
      if (entry != null && entry.referenceScript() != null) {
        provided.putIfAbsent(
            HEX.formatHex(entry.referenceScript().scriptHash()), entry.referenceScript());
      }
    }
    for (WitnessSet.PlutusScript script : witnesses.plutusScripts()) {
      provided.putIfAbsent(HEX.formatHex(script.scriptHash()), script);
    }
  }

  /**
   * The purposes of {@code body} whose needed script is a provided Plutus script, in the order of
   * {@code getDijkstraScriptsNeeded}: Conway's needs, then the guarding needs.
   */
  private static List<Used> used(
      DijkstraTransaction body,
      Map<Transaction.Input, UtxoEntry> utxo,
      Map<String, WitnessSet.PlutusScript> provided) {
    List<Used> out = new ArrayList<>();
    for (ScriptPurposePlan.ScriptNeed need : ScriptPurposePlan.scriptsNeeded(body.conway(), utxo)) {
      WitnessSet.PlutusScript script = provided.get(HEX.formatHex(need.hash()));
      if (script != null) {
        out.add(new Used(need.tag(), need.index(), need.hash(), script));
      }
    }
    List<Credential> guards =
        body.guardsDecoded().map(DijkstraGuards::credentials).orElse(List.of());
    for (int ix = 0; ix < guards.size(); ix++) {
      Credential guard = guards.get(ix);
      if (!guard.isScript()) {
        continue; // a key-hash guard is a required signer, not a script need
      }
      WitnessSet.PlutusScript script = provided.get(HEX.formatHex(guard.hash()));
      if (script != null) {
        out.add(new Used(WitnessSet.Redeemer.Tag.GUARD, ix, guard.hash(), script));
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
  private static final class TopContext {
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

    /** The arguments {@code used}'s script is applied to, or a context error. */
    List<byte[]> arguments(Used used, WitnessSet.Redeemer redeemer) {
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
      Optional<LegacyRefusal> refusal = legacyRefusal(transaction.body());
      if (refusal.isPresent()) {
        throw new LegacyRefused(refusal.get());
      }
      return Phase2Validator.legacyArguments(
          language,
          redeemer,
          legacyTransaction,
          batch.topWitnesses().typed(),
          utxo,
          slotTime,
          protocolMajor);
    }

    /** The top level's V4 {@code Level}: its body, redeemers and witness datums, no index. */
    private V4TxInfoBuilder.Level topLevel() {
      WitnessSet typed = batch.topWitnesses().typed();
      return new V4TxInfoBuilder.Level(
          transaction.body(), v4Redeemers(typed), typed.plutusDatums(), OptionalLong.empty());
    }

    /** The top level's V4 {@code TxInfo}, built once; its context error, if any, every time. */
    private PlutusV4Data.TxInfo v4TxInfo() {
      if (v4TxInfoError != null) {
        throw v4TxInfoError;
      }
      if (v4TxInfo == null) {
        try {
          v4TxInfo = V4TxInfoBuilder.txInfo(topLevel(), utxo, slotTime, topHashesUsed);
          v4TxInfoData = v4TxInfo.toData();
        } catch (V4TxInfoBuilder.ContextError e) {
          v4TxInfoError = e;
          throw e;
        }
      }
      return v4TxInfo;
    }

    /**
     * {@code toPlutusV4Args}: the {@code TxInfo}, then the purpose (which checks the pointer and
     * its script hash), the spending datum, the {@code ScriptInfo} (with the {@code TopTxInfo} of a
     * guarding purpose, the top level being the top), and the {@code ScriptContext}.
     */
    private byte[] v4Context(Used used, WitnessSet.Redeemer redeemer) {
      PlutusV4Data.TxInfo txInfo = v4TxInfo();
      DijkstraTransaction top = transaction.body();
      V4TxInfoBuilder.Pointer pointer = pointer(used.tag(), used.index());
      V4TxInfoBuilder.scriptPurpose(pointer, top, topHashesUsed);
      Optional<byte[]> datum =
          Optional.ofNullable(
              Phase2Validator.spendingDatum(
                  redeemer, top.conway(), utxo, batch.topWitnesses().typed()));
      Optional<byte[]> topTxInfo = Optional.empty();
      if (used.tag() == WitnessSet.Redeemer.Tag.GUARD) {
        topTxInfo =
            Optional.of(
                V4TopTxInfoBuilder.topTxInfo(
                        new V4TopTxInfoBuilder.LevelInfo(topLevel(), topHashesUsed),
                        txInfo,
                        subLevelInfos(),
                        utxo,
                        slotTime,
                        used.hash())
                    .toData());
      }
      byte[] scriptInfo = V4TxInfoBuilder.scriptInfo(pointer, top, datum, topTxInfo);
      byte[] redeemerData =
          redeemer.redeemerCbor() != null
              ? redeemer.redeemerCbor()
              : ScriptDataBuilder.constr(0, List.of());
      return PlutusV4Data.scriptContext(v4TxInfoData, redeemerData, scriptInfo, used.hash());
    }

    /** Each sub-transaction's level, {@code Just i}, with its own script hashes used. */
    private List<V4TopTxInfoBuilder.LevelInfo> subLevelInfos() {
      List<V4TopTxInfoBuilder.LevelInfo> out = new ArrayList<>(batch.subs().size());
      for (int i = 0; i < batch.subs().size(); i++) {
        SubLevel sub = batch.subs().get(i);
        WitnessSet typed = sub.witnesses().typed();
        out.add(
            new V4TopTxInfoBuilder.LevelInfo(
                new V4TxInfoBuilder.Level(
                    sub.sub().body(), v4Redeemers(typed), typed.plutusDatums(), OptionalLong.of(i)),
                hashesUsed(sub.used())));
      }
      return out;
    }
  }
}
