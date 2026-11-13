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
package com.zw3rk.bean.ledger.dijkstra.plutus;

import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.credential;
import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.iBig;
import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.map;
import static com.zw3rk.bean.ledger.conway.ValueConservation.u64;

import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.ForecastHorizon;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
import com.zw3rk.bean.ledger.conway.ScriptDataBuilder;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.AccountBalanceIntervals;
import com.zw3rk.bean.ledger.dijkstra.DijkstraGuards;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTransaction;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.ledger.dijkstra.DirectDeposits;
import com.zw3rk.bean.ledger.dijkstra.RequiredTopLevelGuards;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The Plutus V4 {@code TxInfo} of one level of a Dijkstra transaction (the top-level transaction or
 * one sub-transaction): Plutus V4 step L3 of the w41 work (J4).
 *
 * <p>The rule is cardano-ledger {@code 505fa72260632fca6df33e18e18719730bf9a460} (rc-2026w41),
 * {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs} (below {@code TxInfo.hs}):
 * {@code toPlutusTxInfo} for {@code 'PlutusV4} ({@code :574-629}) fills the 19 fields of plutus
 * 1.71's {@code PV4.TxInfo}, whose bytes {@link PlutusV4Data.TxInfo} writes. Field by field, in the
 * order the record lists them:
 *
 * <ol start="0">
 *   <li>{@code txInfoId}: the level's own body id ({@code Conway.transTxBodyId}, {@code :608}).
 *   <li>{@code txInfoSubTxIx}: {@code Nothing} at the top, {@code Just i} for the sub-transaction
 *       at position {@code i} of {@code sub_transactions} ({@code :615-618}; the position is {@code
 *       zipWith … [TxIx 0 ..]}, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:134-139});
 *       {@link DijkstraTxLevels#indexedLevels} gives it.
 *   <li>{@code txInfoInputs}: the inputs in the ledger's {@code Set TxIn} order, each resolved in
 *       the UTxO ({@code transTxInInfoV4}, {@code :631-647}).
 *   <li>{@code txInfoReferenceInputs}: likewise ({@code :589}).
 *   <li>{@code txInfoOutputs}: body order ({@code :591-595}).
 *   <li>{@code txInfoMint}: {@code Conway.transMintValue}, no ada entry ({@code :603}).
 *   <li>{@code txInfoTxCerts}: body order, {@code transTxCertV4} ({@code :701-730}).
 *   <li>{@code txInfoWithdrawals}: {@code transWithdrawals}, keyed by the account's credential in
 *       the ledger's {@code Map AccountAddress} order ({@code :692-693}).
 *   <li>{@code txInfoDirectDeposits}: {@code transDirectDeposits}, the same shape ({@code
 *       :695-696}).
 *   <li>{@code txInfoAccountBalanceIntervals}: {@code transAccountBalanceIntervals} ({@code
 *       :758-768}).
 *   <li>{@code txInfoValidRange}: {@code [Maybe from, Maybe until]} in POSIX milliseconds ({@code
 *       transValidityInterval}, {@code :745-756}).
 *   <li>{@code txInfoGuards}: the guards {@code OSet}, wire order ({@code :770-771}).
 *   <li>{@code txInfoRequiredTopLevelGuards}: {@code Map Credential (Maybe Datum)} ({@code
 *       :732-736}).
 *   <li>{@code txInfoRedeemers}: the level's redeemers in the ledger's {@code Map} order (purpose
 *       tag, then index), each purpose carrying its script hash ({@code Babbage.transTxRedeemers},
 *       {@code eras/babbage/impl/src/Cardano/Ledger/Babbage/TxInfo.hs:195-229}; {@code
 *       transPlutusPurposeV4}, {@code :958-990}).
 *   <li>{@code txInfoData}: the witness datums, one per hash, ascending ({@code
 *       Alonzo.transTxWitsDatums}, {@code :607}).
 *   <li>{@code txInfoVotes}: {@code Map Voter (Map GovernanceActionId Vote)}, the action id now a
 *       {@code List} ({@code transVotingProcedures}, {@code :992-995}).
 *   <li>{@code txInfoProposalProcedures}: body order, V4 governance actions ({@code :997-1058}).
 *   <li>{@code txInfoCurrentTreasuryAmount}: {@code Maybe Lovelace} ({@code :612-613}).
 *   <li>{@code txInfoTreasuryDonation}: a plain {@code Lovelace}, {@code 0} included ({@code
 *       :614}).
 * </ol>
 *
 * <p><b>Context errors.</b> The translation is an {@code Either ContextError}; a {@code Left} is
 * not a script failure but a phase-1 {@code CollectErrors [BadTranslation err]} that refuses the
 * transaction. The checks run in the order {@code toPlutusTxInfo} binds them, so the first failure
 * is upstream's: the inputs, the reference inputs, their disjointness, the outputs, then the
 * redeemers. Each is a {@link ContextError} naming its upstream constructor and the {@code
 * DijkstraContextError} CBOR tag ({@code TxInfo.hs:253-288}): {@code 18} {@code
 * PointerPresentInOutput} (a pointer address in an input or an output, {@code :676-683}), {@code
 * 24} {@code ScriptHashNotFoundForPurpose} (a redeemer whose purpose has no Plutus script, {@code
 * :972-975}), and {@code 16} for the Conway errors it wraps ({@code TranslationLogicMissingInput},
 * {@code ByronTxOutInContext}, {@code RedeemerPointerPointsToNothing}, {@code
 * ReferenceInputsNotDisjointFromInputs}). {@code TimeTranslationPastHorizon} (tag 16) is raised
 * when the {@link SlotTime} carries a {@link ForecastHorizon} and a validity-interval bound lies
 * past that horizon ({@link #validRange}); with no horizon attached the schedule is unbounded, as
 * for the V1-V3 contexts.
 *
 * <p><b>Generation.</b> This is a rule of {@link LeiosPrototype#W42} (plutus 1.71); the live
 * testnet's {@code d93c6546} has no V4 script on chain ({@code eraMaxLanguage = PlutusV3}) and an
 * older {@code PV4.TxInfo} shape. A level decoded under an earlier generation is refused.
 *
 * <p>The {@code TopTxInfo} of a top-level guard ({@link V4TopTxInfoBuilder}, L4) and Dijkstra phase
 * 2 (L5) build on it.
 */
public final class V4TxInfoBuilder {

  private V4TxInfoBuilder() {}

  /** Reused on the context-error path: one stateless formatter, not one per error. */
  private static final HexFormat HEX = HexFormat.of();

  // ---- redeemer pointers ---------------------------------------------------

  /**
   * A redeemer tag: the constructors of {@code DijkstraPlutusPurpose} in declaration order, whose
   * position is the wire tag ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:
   * 122-129, 174-182} at {@code 505fa722}). The derived {@code Ord} compares the constructor first,
   * so this enum's order is the ledger's.
   */
  public enum Tag {
    SPENDING,
    MINTING,
    CERTIFYING,
    WITHDRAWING,
    VOTING,
    PROPOSING,
    GUARDING;

    /** The redeemer tag of the typed witness set (tags 0 to 6). */
    public static Tag of(WitnessSet.Redeemer.Tag tag) {
      return switch (tag) {
        case SPEND -> SPENDING;
        case MINT -> MINTING;
        case CERT -> CERTIFYING;
        case REWARD -> WITHDRAWING;
        case VOTE -> VOTING;
        case PROPOSE -> PROPOSING;
        case GUARD -> GUARDING;
      };
    }
  }

  /**
   * A redeemer pointer, upstream's {@code PlutusPurpose AsIx}: a tag and an index into the
   * collection the tag names. Ordered as the ledger's {@code Map (PlutusPurpose AsIx)}: tag, then
   * index.
   */
  public record Pointer(Tag tag, long index) implements Comparable<Pointer> {

    public Pointer {
      Objects.requireNonNull(tag, "tag");
    }

    @Override
    public int compareTo(Pointer o) {
      int t = tag.compareTo(o.tag);
      return t != 0 ? t : Long.compareUnsigned(index, o.index);
    }
  }

  /** A redeemer of the level: its pointer and its {@code Data} (the execution units are unused). */
  public record Redeemer(Pointer pointer, byte[] data) {

    public Redeemer {
      Objects.requireNonNull(pointer, "pointer");
      data = data.clone();
    }

    /** The redeemer of a typed (Conway-shaped) witness set. */
    public static Redeemer of(WitnessSet.Redeemer redeemer) {
      return new Redeemer(
          new Pointer(Tag.of(redeemer.tag()), Integer.toUnsignedLong(redeemer.index())),
          redeemer.redeemerCbor());
    }
  }

  // ---- the level ------------------------------------------------------------

  /**
   * One level of a transaction, as the {@code LedgerTxInfo} of that level holds it: the body, the
   * redeemers and the {@code plutus_data} of the level's own witness set, and its sub-transaction
   * index ({@code ltiLevelTxInfo}: empty at the top, {@code i} for the sub-transaction at position
   * {@code i}).
   */
  public record Level(
      DijkstraTransaction body,
      List<Redeemer> redeemers,
      List<byte[]> witnessDatums,
      OptionalLong subTxIx) {

    public Level {
      Objects.requireNonNull(body, "body");
      redeemers = List.copyOf(redeemers);
      witnessDatums = witnessDatums.stream().map(byte[]::clone).toList();
      Objects.requireNonNull(subTxIx, "subTxIx");
    }

    /** The level {@link DijkstraTxLevels#indexedLevels} lists, with its witness set's parts. */
    public static Level of(
        DijkstraTxLevels.IndexedLevel level, List<Redeemer> redeemers, List<byte[]> witnessDatums) {
      return new Level(level.body(), redeemers, witnessDatums, level.subTxIx());
    }
  }

  /**
   * One transaction level's pre-sorted views: the sorted inputs, mint policies, withdrawals and
   * voters, and the decoded guard credentials. Built once per level and shared by every redeemer of
   * that level, so {@link #scriptPurpose} and {@link #scriptInfo} neither re-sort nor re-decode
   * CBOR per redeemer. All lists are read-only and owned by the cache.
   */
  public static final class LevelCache {
    private final DijkstraTransaction body;
    private final List<Transaction.Input> sortedInputs;
    private final List<byte[]> sortedMintPolicies;
    private final List<Account> withdrawals;
    private final List<Governance.Voter> sortedVoters;
    private final List<Credential> guardCredentials;
    private List<byte[]> txCerts;
    private List<byte[]> proposals;
    private List<Account> directDeposits;
    private List<byte[][]> requiredTopLevelGuards;

    private LevelCache(
        DijkstraTransaction body,
        List<Transaction.Input> sortedInputs,
        List<byte[]> sortedMintPolicies,
        List<Account> withdrawals,
        List<Governance.Voter> sortedVoters,
        List<Credential> guardCredentials) {
      this.body = body;
      this.sortedInputs = sortedInputs;
      this.sortedMintPolicies = sortedMintPolicies;
      this.withdrawals = withdrawals;
      this.sortedVoters = sortedVoters;
      this.guardCredentials = guardCredentials;
    }

    /** The pre-sorted views of {@code body}, each computed once. */
    public static LevelCache of(DijkstraTransaction body) {
      Transaction tx = body.conway();
      return new LevelCache(
          body,
          ScriptContextBuilder.sortedInputs(tx.inputs()),
          ScriptContextBuilder.sortedMintPolicies(tx),
          V4TxInfoBuilder.withdrawals(tx),
          ScriptContextBuilder.sortedVoters(tx),
          V4TxInfoBuilder.guardCredentials(body));
    }

    public DijkstraTransaction body() {
      return body;
    }

    public List<Transaction.Input> sortedInputs() {
      return sortedInputs;
    }

    public List<byte[]> sortedMintPolicies() {
      return sortedMintPolicies;
    }

    public List<Account> withdrawals() {
      return withdrawals;
    }

    public List<Governance.Voter> sortedVoters() {
      return sortedVoters;
    }

    public List<Credential> guardCredentials() {
      return guardCredentials;
    }

    /**
     * The level's certificates encoded once and shared by {@link V4TxInfoBuilder#txInfo}, {@link
     * V4TxInfoBuilder#scriptPurpose} and {@link V4TxInfoBuilder#scriptInfo}. Cached only after the
     * whole list encodes successfully, so a failure throws the same error on every call.
     */
    public List<byte[]> txCerts() {
      if (txCerts == null) {
        List<Cert> certs = body.conway().certificates().certs();
        List<byte[]> encoded = new ArrayList<>(certs.size());
        for (Cert cert : certs) {
          encoded.add(V4TxInfoBuilder.txCert(cert));
        }
        txCerts = List.copyOf(encoded);
      }
      return txCerts;
    }

    /**
     * The level's proposal procedures encoded once and shared by {@link V4TxInfoBuilder#txInfo},
     * {@link V4TxInfoBuilder#scriptPurpose} and {@link V4TxInfoBuilder#scriptInfo}. Cached only
     * after the whole list encodes successfully, so a failure throws the same error on every call.
     */
    public List<byte[]> proposals() {
      if (proposals == null) {
        List<Governance.ProposalProcedure> procedures = body.conway().governanceProposals();
        List<byte[]> encoded = new ArrayList<>(procedures.size());
        for (Governance.ProposalProcedure p : procedures) {
          encoded.add(V4TxInfoBuilder.proposal(p));
        }
        proposals = List.copyOf(encoded);
      }
      return proposals;
    }

    /**
     * R5-S1-017: the level's direct deposits (body key 25) decoded once and shared by every {@link
     * V4TxInfoBuilder#txInfo} of the level, like {@link #txCerts}.
     */
    public List<Account> directDeposits() {
      if (directDeposits == null) {
        directDeposits = V4TxInfoBuilder.directDeposits(body);
      }
      return directDeposits;
    }

    /**
     * R5-S1-017: the level's required top-level guards (body key 24) decoded once and shared by
     * every {@link V4TxInfoBuilder#txInfo} of the level, like {@link #txCerts}.
     */
    public List<byte[][]> requiredTopLevelGuards() {
      if (requiredTopLevelGuards == null) {
        requiredTopLevelGuards = V4TxInfoBuilder.requiredTopLevelGuards(body);
      }
      return requiredTopLevelGuards;
    }
  }

  // ---- context errors -------------------------------------------------------

  /**
   * A translation failure: upstream's {@code DijkstraContextError}, which the ledger reports as a
   * phase-1 {@code CollectErrors [BadTranslation err]} (the transaction is refused; no script runs,
   * no collateral is taken). Extends {@link IllegalStateException}, as {@code
   * ScriptContextBuilder.ContextError} does, so a fail-closed catch site keeps refusing.
   */
  public static final class ContextError extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    /** The upstream constructor, and the {@code DijkstraContextError} CBOR tag it travels under. */
    public enum Reason {
      /** Alonzo: an input is not in the UTxO ({@code transLookupTxOut}). Under tag 16. */
      TRANSLATION_LOGIC_MISSING_INPUT("TranslationLogicMissingInput", 16),
      /** Babbage: a Byron ({@code AddrBootstrap}) output reached the context. Under tag 16. */
      BYRON_TX_OUT_IN_CONTEXT("ByronTxOutInContext", 16),
      /** Babbage: a redeemer pointer resolves to nothing in the body. Under tag 16. */
      REDEEMER_POINTER_POINTS_TO_NOTHING("RedeemerPointerPointsToNothing", 16),
      /** Conway: an input is also a reference input. Under tag 16. */
      REFERENCE_INPUTS_NOT_DISJOINT_FROM_INPUTS("ReferenceInputsNotDisjointFromInputs", 16),
      /**
       * Dijkstra tag 17: a sub-transaction's V4 {@code TxInfo}, which a top-level guard's {@code
       * TopTxInfo} lists, does not translate ({@code TxInfo.hs:844-856}); {@link #subTxId} and
       * {@link #subTxError} say which and why.
       */
      SUB_TX_CONTEXT_ERROR("SubTxContextError", 17),
      /** Dijkstra tag 18: an input or an output at a pointer address. */
      POINTER_PRESENT_IN_OUTPUT("PointerPresentInOutput", 18),
      /** Dijkstra tag 24: a redeemer's purpose has no Plutus script hash. */
      SCRIPT_HASH_NOT_FOUND_FOR_PURPOSE("ScriptHashNotFoundForPurpose", 24),
      /**
       * Alonzo: a validity-interval bound is past the consensus {@link
       * com.zw3rk.bean.ledger.conway.ForecastHorizon}. Under tag 16 ({@code
       * ConwayContextError}).
       */
      TIME_TRANSLATION_PAST_HORIZON("TimeTranslationPastHorizon", 16);

      private final String upstreamName;
      private final int dijkstraTag;

      Reason(String upstreamName, int dijkstraTag) {
        this.upstreamName = upstreamName;
        this.dijkstraTag = dijkstraTag;
      }

      /** The cardano-ledger constructor name. */
      public String upstreamName() {
        return upstreamName;
      }

      /**
       * The {@code DijkstraContextError} CBOR tag: 16 ({@code ConwayContextError}) for a Conway
       * error, else the Dijkstra constructor's own.
       */
      public int dijkstraTag() {
        return dijkstraTag;
      }
    }

    private final Reason reason;
    private final byte[] subTxId;

    ContextError(Reason reason, String detail) {
      super(reason.upstreamName() + ": " + detail);
      this.reason = reason;
      this.subTxId = null;
    }

    /**
     * {@code SubTxContextError subTxId err} ({@code TxInfo.hs:848}, encoded {@code [17, txId,
     * err]}, {@code :277}): the sub-transaction {@code subTxId} failed with {@code err}, its own
     * context error (the cause).
     */
    ContextError(byte[] subTxId, ContextError err) {
      super(
          Reason.SUB_TX_CONTEXT_ERROR.upstreamName()
              + ": "
              + HEX.formatHex(subTxId)
              + ": "
              + err.getMessage(),
          err);
      this.reason = Reason.SUB_TX_CONTEXT_ERROR;
      this.subTxId = subTxId.clone();
    }

    /** The upstream constructor this failure is. */
    public Reason reason() {
      return reason;
    }

    /** For {@link Reason#SUB_TX_CONTEXT_ERROR}: the id of the sub-transaction that failed. */
    public Optional<byte[]> subTxId() {
      return Optional.ofNullable(subTxId).map(byte[]::clone);
    }

    /** For {@link Reason#SUB_TX_CONTEXT_ERROR}: that sub-transaction's own context error. */
    public Optional<ContextError> subTxError() {
      return reason == Reason.SUB_TX_CONTEXT_ERROR
          ? Optional.of((ContextError) getCause())
          : Optional.empty();
    }
  }

  // ---- the TxInfo -----------------------------------------------------------

  /**
   * The V4 {@code TxInfo} of {@code level}.
   *
   * @param level the level (its body must be of {@link LeiosPrototype#W42} or later)
   * @param utxo the UTxO the inputs and reference inputs are resolved in (for a sub-transaction,
   *     the transaction's original UTxO, {@code Dijkstra.hs:134-139})
   * @param slotTime the slot schedule of the validity interval
   * @param scriptHashesUsed {@code ltiScriptHashesUsed}: the script hash of each purpose of the
   *     level whose needed script is a provided Plutus script ({@code toScriptHashByPurpose} of
   *     {@code resolveNeededPlutusScriptsWithPurpose}, {@code Dijkstra.hs:147, 199})
   * @throws ContextError for a translation the ledger refuses
   * @throws IllegalStateException for a level of an earlier generation, or a certificate the
   *     Dijkstra ledger cannot hold
   */
  public static PlutusV4Data.TxInfo txInfo(
      Level level,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      ForecastHorizon horizon,
      Map<Pointer, byte[]> scriptHashesUsed) {
    Objects.requireNonNull(slotTime, "slotTime");
    return txInfo(
        level, utxo, horizon != null ? slotTime.withHorizon(horizon) : slotTime, scriptHashesUsed);
  }

  public static PlutusV4Data.TxInfo txInfo(
      Level level,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      Map<Pointer, byte[]> scriptHashesUsed) {
    return txInfo(level, LevelCache.of(level.body()), utxo, slotTime, scriptHashesUsed);
  }

  /**
   * {@link #txInfo(Level, Map, SlotTime, ForecastHorizon, Map)} over a pre-built {@link
   * LevelCache}, so a level judged for many scripts sorts and decodes its views once.
   *
   * @param level the level (its body must be of {@link LeiosPrototype#W42} or later)
   * @param cache the pre-sorted views of {@code level}'s body
   * @param utxo the UTxO the inputs and reference inputs are resolved in (for a sub-transaction,
   *     the transaction's original UTxO, {@code Dijkstra.hs:134-139})
   * @param slotTime the slot schedule of the validity interval
   * @param scriptHashesUsed {@code ltiScriptHashesUsed}: the script hash of each purpose of the
   *     level whose needed script is a provided Plutus script ({@code toScriptHashByPurpose} of
   *     {@code resolveNeededPlutusScriptsWithPurpose}, {@code Dijkstra.hs:147, 199})
   * @throws ContextError for a translation the ledger refuses
   * @throws IllegalStateException for a level of an earlier generation, or a certificate the
   *     Dijkstra ledger cannot hold
   */
  public static PlutusV4Data.TxInfo txInfo(
      Level level,
      LevelCache cache,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      Map<Pointer, byte[]> scriptHashesUsed) {
    DijkstraTransaction body = level.body();
    Objects.requireNonNull(cache, "cache");
    if (!body.prototype().atLeast(LeiosPrototype.W42)) {
      throw new IllegalStateException(
          "the Plutus V4 TxInfo is a prototype-2026w41 rule (plutus 1.71); this level was decoded"
              + " under "
              + body.prototype());
    }
    Objects.requireNonNull(slotTime, "slotTime");
    Transaction tx = body.conway();
    // The order toPlutusTxInfo binds its Either steps (TxInfo.hs:584-597): the first Left wins.
    byte[] validRange = validRange(tx.validityInterval(), slotTime);
    List<Transaction.Input> inputs = cache.sortedInputs();
    List<Transaction.Input> referenceInputs =
        ScriptContextBuilder.sortedInputs(tx.referenceInputs());
    List<byte[]> inputInfos = txInInfos(inputs, utxo);
    List<byte[]> referenceInputInfos = txInInfos(referenceInputs, utxo);
    requireDisjoint(inputs, referenceInputs);
    List<byte[]> outputs = new ArrayList<>(tx.outputs().size());
    for (int ix = 0; ix < tx.outputs().size(); ix++) {
      outputs.add(output(tx.outputs().get(ix), ix));
    }
    List<byte[]> txCerts = cache.txCerts();
    List<byte[][]> redeemers = redeemers(level, cache, scriptHashesUsed);
    return new PlutusV4Data.TxInfo(
        body.txId(),
        level.subTxIx(),
        inputInfos,
        referenceInputInfos,
        outputs,
        ScriptDataBuilder.mintValueV3(tx.mint()),
        txCerts,
        accountAmounts(cache.withdrawals()),
        accountAmounts(cache.directDeposits()),
        accountBalanceIntervals(body),
        validRange,
        guards(cache.guardCredentials()),
        cache.requiredTopLevelGuards(),
        redeemers,
        ScriptContextBuilder.datumMap(level.witnessDatums()),
        votes(tx, cache.sortedVoters()),
        cache.proposals(),
        tx.currentTreasuryValuePresent()
            ? Optional.of(u64(tx.currentTreasuryValue()))
            : Optional.empty(),
        u64(tx.donation()));
  }

  /**
   * The V4 {@code ScriptPurpose} a redeemer {@code pointer} of {@code body} names: {@code
   * Babbage.transRedeemerPointerV2V3} then {@code transPlutusPurposeV4} ({@code
   * TxInfo.hs:958-990}). Every arm carries the purpose's script hash first; the guarding arm is
   * {@code Guarding [B sh, I ix]}, {@code ix} the position in the body's guards.
   *
   * @throws ContextError {@code RedeemerPointerPointsToNothing} when the pointer resolves to
   *     nothing ({@code dijkstraRedeemerPointerInverse}, {@code
   *     eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:1298-1317}; a guarding pointer at
   *     a key-hash guard is one, {@code GuardsScriptHashView}, {@code :1261-1273}), else {@code
   *     ScriptHashNotFoundForPurpose} when {@code scriptHashesUsed} has no hash for it
   */
  public static byte[] scriptPurpose(
      Pointer pointer, DijkstraTransaction body, Map<Pointer, byte[]> scriptHashesUsed) {
    return scriptPurpose(pointer, LevelCache.of(body), scriptHashesUsed);
  }

  /**
   * The pointer and script-hash checks of {@link #scriptPurpose(Pointer, LevelCache, Map)} without
   * the {@code ScriptPurpose} CBOR encoding: callers that only judge whether a purpose translates
   * (the purpose bytes are built later, once, by {@code scriptInfo}) skip one encode per redeemer.
   * Throws exactly what the encoding path would.
   */
  public static void requireScriptPurpose(
      Pointer pointer, LevelCache level, Map<Pointer, byte[]> scriptHashesUsed) {
    indexOf(pointer);
    item(pointer, level);
    if (scriptHashesUsed.get(pointer) == null) {
      throw new ContextError(
          ContextError.Reason.SCRIPT_HASH_NOT_FOUND_FOR_PURPOSE, describe(pointer));
    }
  }

  /**
   * {@link #scriptPurpose(Pointer, DijkstraTransaction, Map)} over a pre-sorted {@link LevelCache},
   * so every redeemer of the same level shares one round of sorting and guard decoding.
   */
  public static byte[] scriptPurpose(
      Pointer pointer, LevelCache level, Map<Pointer, byte[]> scriptHashesUsed) {
    int ix = indexOf(pointer);
    Object item = item(pointer, level);
    byte[] sh = scriptHashesUsed.get(pointer);
    if (sh == null) {
      throw new ContextError(
          ContextError.Reason.SCRIPT_HASH_NOT_FOUND_FOR_PURPOSE, describe(pointer));
    }
    return switch (pointer.tag()) {
      case SPENDING -> PlutusV4Data.spending(sh, txOutRef((Transaction.Input) item));
      case MINTING -> PlutusV4Data.minting(sh, (byte[]) item);
      case CERTIFYING -> PlutusV4Data.certifying(sh, ix, level.txCerts().get(ix));
      case WITHDRAWING -> PlutusV4Data.withdrawing(sh, credential(((Account) item).credential()));
      case VOTING ->
          PlutusV4Data.voting(sh, ScriptContextBuilder.plutusVoter((Governance.Voter) item));
      case PROPOSING -> PlutusV4Data.proposing(sh, ix, level.proposals().get(ix));
      case GUARDING -> PlutusV4Data.guarding(sh, ix);
    };
  }

  /**
   * The V4 {@code ScriptInfo} of the running script whose redeemer is {@code pointer}: {@code
   * scriptPurposeToScriptInfo} ({@code TxInfo.hs:773-807}), which takes the purpose's fields
   * without the script hash (the {@code ScriptContext} carries it as field 3) and adds the spending
   * datum to {@code SpendingScript} and the {@code TopTxInfo} to {@code GuardingScript}.
   *
   * @param spendingDatum {@code getSpendingDatum} for a spending pointer (the inline datum, or the
   *     witness datum the output's hash names), else empty
   * @param topTxInfo for a guarding pointer of the top-level transaction its {@code TopTxInfo}
   *     ({@link V4TopTxInfoBuilder}), inside a sub-transaction empty ({@code withBothTxLevels},
   *     {@code :802-806})
   * @throws ContextError {@code RedeemerPointerPointsToNothing} when the pointer resolves to
   *     nothing (as {@link #scriptPurpose}, which upstream runs first)
   */
  public static byte[] scriptInfo(
      Pointer pointer,
      DijkstraTransaction body,
      Optional<byte[]> spendingDatum,
      Optional<byte[]> topTxInfo) {
    return scriptInfo(pointer, LevelCache.of(body), spendingDatum, topTxInfo);
  }

  /**
   * {@link #scriptInfo(Pointer, DijkstraTransaction, Optional, Optional)} over a pre-sorted {@link
   * LevelCache}, so every redeemer of the same level shares one round of sorting and guard
   * decoding.
   */
  public static byte[] scriptInfo(
      Pointer pointer,
      LevelCache level,
      Optional<byte[]> spendingDatum,
      Optional<byte[]> topTxInfo) {
    int ix = indexOf(pointer);
    Object item = item(pointer, level);
    return switch (pointer.tag()) {
      case SPENDING ->
          PlutusV4Data.spendingScript(txOutRef((Transaction.Input) item), spendingDatum);
      case MINTING -> PlutusV4Data.mintingScript((byte[]) item);
      case CERTIFYING -> PlutusV4Data.certifyingScript(ix, level.txCerts().get(ix));
      case WITHDRAWING -> PlutusV4Data.withdrawingScript(credential(((Account) item).credential()));
      case VOTING ->
          PlutusV4Data.votingScript(ScriptContextBuilder.plutusVoter((Governance.Voter) item));
      case PROPOSING -> PlutusV4Data.proposingScript(ix, level.proposals().get(ix));
      case GUARDING -> PlutusV4Data.guardingScript(ix, topTxInfo);
    };
  }

  /**
   * The body item a redeemer {@code pointer} names ({@code dijkstraRedeemerPointerInverse}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:1298-1317}): an input, a policy, a
   * certificate, an account, a voter, a proposal or a script-hash guard.
   *
   * @throws ContextError {@code RedeemerPointerPointsToNothing} when it names nothing (Babbage
   *     {@code TxInfo.hs:206-210}); a guarding pointer at a key-hash guard is one ({@code
   *     GuardsScriptHashView}, {@code TxBody.hs:1261-1273})
   */
  private static Object item(Pointer pointer, LevelCache level) {
    Transaction tx = level.body().conway();
    int ix = indexOf(pointer);
    // redeemerPointerInverse: SNothing -> RedeemerPointerPointsToNothing (Babbage
    // TxInfo.hs:206-210)
    Object item =
        switch (pointer.tag()) {
          case SPENDING -> at(level.sortedInputs(), ix);
          case MINTING -> at(level.sortedMintPolicies(), ix);
          case CERTIFYING -> at(tx.certificates().certs(), ix);
          case WITHDRAWING -> at(level.withdrawals(), ix);
          case VOTING -> at(level.sortedVoters(), ix);
          case PROPOSING -> at(tx.governanceProposals(), ix);
          case GUARDING -> {
            Credential guard = at(level.guardCredentials(), ix);
            yield guard != null && guard.isScript() ? guard : null;
          }
        };
    if (item == null) {
      throw new ContextError(
          ContextError.Reason.REDEEMER_POINTER_POINTS_TO_NOTHING, describe(pointer));
    }
    return item;
  }

  // ---- inputs and outputs ---------------------------------------------------

  private static List<byte[]> txInInfos(
      List<Transaction.Input> inputs, Map<Transaction.Input, UtxoEntry> utxo) {
    List<byte[]> out = new ArrayList<>(inputs.size());
    for (Transaction.Input in : inputs) {
      out.add(PlutusV4Data.txInInfo(txOutRef(in), resolved(in, utxo.get(in))));
    }
    return out;
  }

  /** {@code TxOutRef} = {@code List [B txId, I index]} ({@code transTxInV4}, {@code :631-632}). */
  private static byte[] txOutRef(Transaction.Input in) {
    return PlutusV4Data.txOutRef(in.txIdReadOnly(), in.index());
  }

  /** {@code transTxInInfoV4} ({@code :634-647}): the input's output, from the UTxO. */
  private static byte[] resolved(Transaction.Input in, UtxoEntry e) {
    String source = "TxOutFromInput " + in;
    if (e == null) {
      throw new ContextError(ContextError.Reason.TRANSLATION_LOGIC_MISSING_INPUT, in.toString());
    }
    if (e.paymentCredential() == null) {
      throw new ContextError(ContextError.Reason.BYRON_TX_OUT_IN_CONTEXT, source);
    }
    if (e.stakingPointer() != null) {
      throw new ContextError(ContextError.Reason.POINTER_PRESENT_IN_OUTPUT, source);
    }
    return PlutusV4Data.txOut(
        PlutusV4Data.address(
            credential(e.paymentCredential()),
            Optional.ofNullable(e.stakingCredential()).map(ScriptDataBuilder::credential)),
        ScriptDataBuilder.value(
            u64(e.coin()), e.assets() == null ? MultiAsset.EMPTY : e.assets(), true),
        ScriptContextBuilder.outputDatumFor(e.datum()),
        Optional.ofNullable(e.referenceScriptHash()));
  }

  /**
   * {@code transTxOutV4} ({@code :650-690}) of the output at body position {@code ix}: the address
   * is {@code [Credential, Maybe AccountId]}, a base address's stake credential the account; a
   * pointer address is {@code PointerPresentInOutput} and a Byron one {@code ByronTxOutInContext}.
   */
  private static byte[] output(Transaction.Output o, int ix) {
    String source = "TxOutFromOutput " + ix;
    // One defensive clone shared by the three credential reads below (all read-only).
    byte[] address = o.address();
    Credential payment = Addresses.paymentCredentialOf(address);
    if (payment == null) {
      throw new ContextError(ContextError.Reason.BYRON_TX_OUT_IN_CONTEXT, source);
    }
    if (Addresses.stakePointerOf(address) != null) {
      throw new ContextError(ContextError.Reason.POINTER_PRESENT_IN_OUTPUT, source);
    }
    return PlutusV4Data.txOut(
        PlutusV4Data.address(
            credential(payment),
            Optional.ofNullable(Addresses.stakeCredentialOf(address))
                .map(ScriptDataBuilder::credential)),
        ScriptDataBuilder.value(u64(o.value().coin()), o.value().multiAsset(), true),
        ScriptContextBuilder.outputDatumFor(o.datum()),
        Optional.ofNullable(o.referenceScriptHash()));
  }

  /**
   * {@code Conway.checkReferenceInputsNotDisjointFromInputs} ({@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:825-836}), which the V4 translation runs
   * at every protocol version ({@code TxInfo.hs:590}).
   */
  private static void requireDisjoint(
      List<Transaction.Input> sortedInputs, List<Transaction.Input> referenceInputs) {
    if (sortedInputs.isEmpty() || referenceInputs.isEmpty()) {
      return;
    }
    // Both lists arrive in canonical TxIn order: a two-pointer merge scan reports the intersection
    // in that order, allocating the overlap list only when one is found.
    List<String> both = null;
    int i = 0;
    int j = 0;
    while (i < sortedInputs.size() && j < referenceInputs.size()) {
      int cmp =
          ScriptContextBuilder.INPUT_ORDER.compare(sortedInputs.get(i), referenceInputs.get(j));
      if (cmp == 0) {
        if (both == null) {
          both = new ArrayList<>();
        }
        both.add(sortedInputs.get(i).toString());
        i++;
        j++;
      } else if (cmp < 0) {
        i++;
      } else {
        j++;
      }
    }
    if (both != null) {
      throw new ContextError(
          ContextError.Reason.REFERENCE_INPUTS_NOT_DISJOINT_FROM_INPUTS, String.join(", ", both));
    }
  }

  // ---- certificates -----------------------------------------------------------

  /**
   * {@code transTxCertV4} ({@code :701-730}): accounts replace staking credentials and a deposit is
   * a plain {@code Lovelace}. The Dijkstra ledger has no deposit-free registration (certificate
   * tags 0 and 1 are refused at decode) and no Leios key registration ({@code DijkstraTxCert},
   * {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxCert.hs:185-189}), so either is refused
   * here as upstream's {@code error "Impossible"} would be.
   */
  private static byte[] txCert(Cert cert) {
    return switch (cert) {
      case Cert.RegStaking r ->
          PlutusV4Data.txCertRegAccount(
              credential(r.stake()), u64(deposit(r.deposit(), "a registration")));
      case Cert.UnRegStaking r ->
          PlutusV4Data.txCertUnRegAccount(
              credential(r.stake()), u64(deposit(r.refund(), "a deregistration")));
      case Cert.DelegStaking d ->
          PlutusV4Data.txCertDelegAccount(
              credential(d.stake()), ScriptContextBuilder.delegatee(d.delegatee()));
      case Cert.RegDeleg d ->
          PlutusV4Data.txCertRegAccountDeleg(
              credential(d.stake()),
              ScriptContextBuilder.delegatee(d.delegatee()),
              u64(d.deposit()));
      case Cert.RegDRep d -> PlutusV4Data.txCertRegDRep(credential(d.drep()), u64(d.deposit()));
      case Cert.UpdateDRep d -> PlutusV4Data.txCertUpdateDRep(credential(d.drep()));
      case Cert.UnRegDRep d -> PlutusV4Data.txCertUnRegDRep(credential(d.drep()), u64(d.refund()));
      case Cert.PoolRegister p -> PlutusV4Data.txCertPoolRegister(p.poolId(), p.vrfKeyHash());
      case Cert.PoolRetire p -> PlutusV4Data.txCertPoolRetire(p.poolId(), u64(p.epoch()));
      case Cert.AuthHotCommittee a ->
          PlutusV4Data.txCertAuthHotCommittee(credential(a.cold()), credential(a.hot()));
      case Cert.ResignColdCommittee a ->
          PlutusV4Data.txCertResignColdCommittee(credential(a.cold()));
      // PLT37-1: tags 5 and 6 do not exist in Dijkstra (DijkstraTxCert has no such
      // constructors), so a V4 context over a transaction carrying one is refused.
      case Cert.GenesisDelegCert ignored ->
          throw new IllegalStateException(
              "PlutusV4 context: pre-Conway genesis_key_delegation (on-chain tag 5) is not a"
                  + " Dijkstra certificate at cardano-ledger 505fa722");
      case Cert.MirCert ignored ->
          throw new IllegalStateException(
              "PlutusV4 context: pre-Conway move_instantaneous_rewards (on-chain tag 6) is not a"
                  + " Dijkstra certificate at cardano-ledger 505fa722");
      case Cert.LeiosKeyRegister ignored ->
          throw new IllegalStateException(
              "PlutusV4 context: a Leios BLS key registration is not a Dijkstra certificate at"
                  + " cardano-ledger 505fa722 (DijkstraTxCert has no such constructor)");
    };
  }

  private static long deposit(OptionalLong coin, String what) {
    if (coin.isEmpty()) {
      throw new IllegalStateException(
          "PlutusV4 context: "
              + what
              + " without a deposit is not a Dijkstra certificate (tags 0 and 1 are removed)");
    }
    return coin.getAsLong();
  }

  // ---- accounts ---------------------------------------------------------------

  /**
   * An account address ({@code reward_account}, 29 bytes: header ‖ credential hash) as the ledger
   * orders {@code AccountAddress}: by network ({@code Testnet < Mainnet}, the header's low nibble),
   * then by credential ({@code ScriptHashObj < KeyHashObj}, then the hash). cardano-ledger {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:183-190} and {@code
   * BaseTypes.hs:885-888}, {@code Credential.hs:98-101}, all derived {@code Ord}.
   */
  record Account(int network, Credential credential, BigInteger coin) {

    static Account of(byte[] rewardAccount, BigInteger coin) {
      if (rewardAccount.length != 29) {
        throw new IllegalStateException(
            "an account address is 29 bytes, was " + rewardAccount.length);
      }
      boolean isScript = (rewardAccount[0] & 0x10) != 0;
      return new Account(
          rewardAccount[0] & 0x0F,
          new Credential(isScript, Arrays.copyOfRange(rewardAccount, 1, 29)),
          coin);
    }
  }

  static final Comparator<Account> ACCOUNT_ORDER =
      Comparator.comparingInt(Account::network)
          .thenComparing(Account::credential, Credential.LEDGER_ORDER);

  /** The withdrawals in the ledger's {@code Map AccountAddress} order. */
  static List<Account> withdrawals(Transaction tx) {
    List<Account> out = new ArrayList<>();
    for (Transaction.Withdrawal w : tx.withdrawalEntries()) {
      out.add(Account.of(w.rewardAccount(), u64(w.coin())));
    }
    out.sort(ACCOUNT_ORDER);
    return out;
  }

  /** The direct deposits (body key 25) in the ledger's {@code Map AccountAddress} order. */
  static List<Account> directDeposits(DijkstraTransaction body) {
    List<Account> out = new ArrayList<>();
    for (DirectDeposits.Entry e :
        body.directDepositsDecoded().map(DirectDeposits::entries).orElse(List.of())) {
      out.add(Account.of(e.rewardAccount(), u64(e.coin())));
    }
    out.sort(ACCOUNT_ORDER);
    return out;
  }

  /** {@code Map Credential Lovelace} ({@code transMap transAccountAddressToCredential ...}). */
  static List<byte[][]> accountAmounts(List<Account> accounts) {
    List<byte[][]> out = new ArrayList<>(accounts.size());
    for (Account a : accounts) {
      out.add(new byte[][] {credential(a.credential()), iBig(a.coin())});
    }
    return out;
  }

  /**
   * {@code transAccountBalanceIntervals} ({@code :758-768}): {@code Map AccountId
   * AccountBalanceInterval} in {@code Map AccountAddress} order; inclusive lower and exclusive
   * upper bounds as {@code LowerBound} 0, {@code UpperBound} 1, {@code BothBounds} 2, {@code Exact}
   * 3.
   */
  private static List<byte[][]> accountBalanceIntervals(DijkstraTransaction body) {
    return accountBalanceIntervals(body.accountBalanceIntervalsDecoded());
  }

  /**
   * {@link #accountBalanceIntervals(DijkstraTransaction)} of a decoded field: key 26, or the top's
   * starting intervals (key 27, {@code TxInfo.hs:865-866}), which translate the same way.
   */
  static List<byte[][]> accountBalanceIntervals(Optional<AccountBalanceIntervals> field) {
    record Bound(Account account, AccountBalanceIntervals.Interval interval) {}
    List<Bound> bounds = new ArrayList<>();
    for (AccountBalanceIntervals.Entry e :
        field.map(AccountBalanceIntervals::entries).orElse(List.of())) {
      if (!(e.account() instanceof AccountBalanceIntervals.RewardAccountKey key)) {
        // A credential key is the prototype-2026w35 spelling, refused at decode from w36 on.
        throw new IllegalStateException(
            "account_balance_intervals keyed by credential is not a prototype-2026w41 body");
      }
      bounds.add(new Bound(Account.of(key.address(), BigInteger.ZERO), e.interval()));
    }
    bounds.sort(Comparator.comparing(Bound::account, ACCOUNT_ORDER));
    List<byte[][]> out = new ArrayList<>(bounds.size());
    for (Bound bound : bounds) {
      out.add(new byte[][] {credential(bound.account().credential()), interval(bound.interval())});
    }
    return out;
  }

  private static byte[] interval(AccountBalanceIntervals.Interval interval) {
    if (interval.exactBalance().isPresent()) {
      return PlutusV4Data.accountBalanceExact(u64(interval.exactBalance().getAsLong()));
    }
    OptionalLong lower = interval.inclusiveLowerBound();
    OptionalLong upper = interval.exclusiveUpperBound();
    if (lower.isPresent() && upper.isPresent()) {
      return PlutusV4Data.accountBalanceBothBounds(u64(lower.getAsLong()), u64(upper.getAsLong()));
    }
    return lower.isPresent()
        ? PlutusV4Data.accountBalanceLowerBound(u64(lower.getAsLong()))
        : PlutusV4Data.accountBalanceUpperBound(u64(upper.getAsLong()));
  }

  // ---- validity, guards -------------------------------------------------------

  /**
   * {@code transValidityInterval} ({@code :745-756}): {@code invalidBefore} is the inclusive lower
   * bound and {@code invalidHereafter} the exclusive upper bound, each the begin-of-slot POSIX
   * time, {@code Nothing} when absent. When {@code slotTime} carries a {@link ForecastHorizon},
   * checks {@code invalidBefore} then {@code invalidHereafter} and throws {@link
   * ContextError.Reason#TIME_TRANSLATION_PAST_HORIZON} on the first past-horizon bound.
   */
  static byte[] validRange(Transaction.ValidityInterval vi, SlotTime slotTime) {
    return PlutusV4Data.posixTimeRange(
        vi.start().isPresent()
            ? OptionalLong.of(slotToPosixMillis(vi.start().getAsLong(), slotTime))
            : OptionalLong.empty(),
        vi.end().isPresent()
            ? OptionalLong.of(slotToPosixMillis(vi.end().getAsLong(), slotTime))
            : OptionalLong.empty());
  }

  private static long slotToPosixMillis(long slot, SlotTime slotTime) {
    ForecastHorizon horizon = slotTime.horizon();
    if (horizon != null && !horizon.isWithinHorizon(slot)) {
      throw new ContextError(
          ContextError.Reason.TIME_TRANSLATION_PAST_HORIZON, horizon.pastHorizonDetail(slot));
    }
    return slotTime.posixMillis(slot);
  }

  private static List<Credential> guardCredentials(DijkstraTransaction body) {
    return body.guardsDecoded().map(DijkstraGuards::credentials).orElse(List.of());
  }

  /** {@code transTxBodyGuards} ({@code :770-771}): the guards {@code OSet} in its order. */
  private static List<byte[]> guards(List<Credential> guardCredentials) {
    List<byte[]> out = new ArrayList<>(guardCredentials.size());
    for (Credential c : guardCredentials) {
      out.add(credential(c));
    }
    return out;
  }

  /**
   * {@code transTxBodyRequiredTopLevelGuards} ({@code :732-736}): {@code Map Credential (Maybe
   * Datum)} in the ledger's {@code Credential} order.
   */
  private static List<byte[][]> requiredTopLevelGuards(DijkstraTransaction body) {
    List<RequiredTopLevelGuards.Entry> entries =
        new ArrayList<>(
            body.requiredTopLevelGuardsDecoded()
                .map(RequiredTopLevelGuards::entries)
                .orElse(List.of()));
    entries.sort(
        Comparator.comparing(RequiredTopLevelGuards.Entry::credential, Credential.LEDGER_ORDER));
    List<byte[][]> out = new ArrayList<>(entries.size());
    for (RequiredTopLevelGuards.Entry e : entries) {
      out.add(
          new byte[][] {
            credential(e.credential()),
            e.datum().map(ScriptDataBuilder::just).orElseGet(ScriptDataBuilder::nothing)
          });
    }
    return out;
  }

  // ---- redeemers ----------------------------------------------------------------

  /** {@code Babbage.transTxRedeemers}: every redeemer of the level, in {@code Map} order. */
  private static List<byte[][]> redeemers(
      Level level, LevelCache cache, Map<Pointer, byte[]> scriptHashesUsed) {
    List<Redeemer> sorted = new ArrayList<>(level.redeemers());
    sorted.sort(Comparator.comparing(Redeemer::pointer));
    List<byte[][]> out = new ArrayList<>(sorted.size());
    for (Redeemer r : sorted) {
      out.add(new byte[][] {scriptPurpose(r.pointer(), cache, scriptHashesUsed), r.data()});
    }
    return out;
  }

  private static int indexOf(Pointer pointer) {
    return pointer.index() < 0 || pointer.index() > Integer.MAX_VALUE ? -1 : (int) pointer.index();
  }

  private static <T> T at(List<T> items, int ix) {
    return ix >= 0 && ix < items.size() ? items.get(ix) : null;
  }

  private static String describe(Pointer pointer) {
    return pointer.tag() + " " + pointer.index();
  }

  // ---- governance ---------------------------------------------------------------

  /**
   * {@code transVotingProcedures} ({@code :992-995}): voters in the ledger's {@code Voter} order,
   * each action in {@code GovActionId} order, the action id a V4 {@code List}.
   */
  private static List<byte[][]> votes(Transaction tx) {
    return votes(tx.governance().votes(), ScriptContextBuilder.sortedVoters(tx));
  }

  /** {@link #votes(Transaction)} over a pre-sorted voter list. */
  private static List<byte[][]> votes(Transaction tx, List<Governance.Voter> sortedVoters) {
    return votes(tx.governance().votes(), sortedVoters);
  }

  /** {@link #votes(Transaction)} of a votes map whose voters are given in the ledger's order. */
  static List<byte[][]> votes(
      Map<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> votes,
      List<Governance.Voter> sortedVoters) {
    List<byte[][]> out = new ArrayList<>();
    for (Governance.Voter voter : sortedVoters) {
      Map<Governance.GovActionId, Governance.Vote> inner = votes.get(voter);
      List<Governance.GovActionId> ids = new ArrayList<>(inner.keySet());
      ids.sort(ScriptContextBuilder.GOV_ACTION_ID_ORDER);
      List<byte[][]> actions = new ArrayList<>(ids.size());
      for (Governance.GovActionId id : ids) {
        actions.add(new byte[][] {govActionId(id), ScriptDataBuilder.vote(inner.get(id))});
      }
      out.add(new byte[][] {ScriptContextBuilder.plutusVoter(voter), map(actions)});
    }
    return out;
  }

  /**
   * {@code transProposal} ({@code :997-1007}): the deposit, the return account's credential and the
   * V4 governance action.
   */
  private static byte[] proposal(Governance.ProposalProcedure p) {
    return PlutusV4Data.proposalProcedure(
        u64(p.deposit()),
        credential(Account.of(p.rewardAccount(), BigInteger.ZERO).credential()),
        governanceAction(p.action()));
  }

  private static byte[] govActionId(Governance.GovActionId id) {
    return PlutusV4Data.governanceActionId(id.txId(), id.index());
  }

  private static Optional<byte[]> prev(Optional<Governance.GovActionId> id) {
    return id.map(V4TxInfoBuilder::govActionId);
  }

  /**
   * {@code transGovAction} ({@code :1016-1051}). A {@code Set} or {@code Map} field is in the
   * ledger's order: the treasury withdrawals by {@code AccountAddress}, the committee members
   * removed and added by {@code Credential}. The quorum is the reduced ratio ({@code
   * transBoundedRational}, {@code :1057-1058}).
   */
  private static byte[] governanceAction(Governance.GovAction action) {
    return switch (action) {
      case Governance.GovAction.ParameterChange pc ->
          PlutusV4Data.parameterChange(
              prev(pc.prevActionId()),
              ScriptDataBuilder.changedParameters(pc.protocolParamUpdate()),
              pc.guardrailScriptHash());
      case Governance.GovAction.HardForkInitiation hf ->
          PlutusV4Data.hardForkInitiation(
              prev(hf.prevActionId()),
              PlutusV4Data.protocolVersion(
                  hf.protocolVersion().major(), hf.protocolVersion().exactMinor()));
      case Governance.GovAction.TreasuryWithdrawals tw -> {
        List<Account> accounts = new ArrayList<>();
        for (int k = 0; k < tw.rewardAccounts().size(); k++) {
          accounts.add(Account.of(tw.rewardAccounts().get(k), u64(tw.coins().get(k))));
        }
        accounts.sort(ACCOUNT_ORDER);
        yield PlutusV4Data.treasuryWithdrawals(accountAmounts(accounts), tw.guardrailScriptHash());
      }
      case Governance.GovAction.NoConfidence nc ->
          PlutusV4Data.noConfidence(prev(nc.prevActionId()));
      case Governance.GovAction.UpdateCommittee uc -> {
        List<Credential> removed = new ArrayList<>(uc.removed());
        removed.sort(Credential.LEDGER_ORDER);
        List<byte[]> removedData = new ArrayList<>(removed.size());
        for (Credential c : removed) {
          removedData.add(credential(c));
        }
        List<Governance.CommitteeMember> added = new ArrayList<>(uc.added());
        added.sort(
            Comparator.comparing(
                Governance.CommitteeMember::coldCredential, Credential.LEDGER_ORDER));
        List<byte[][]> addedData = new ArrayList<>(added.size());
        for (Governance.CommitteeMember m : added) {
          addedData.add(new byte[][] {credential(m.coldCredential()), iBig(u64(m.epoch()))});
        }
        yield PlutusV4Data.updateCommittee(
            prev(uc.prevActionId()),
            removedData,
            addedData,
            PlutusV4Data.rational(new Ratio(uc.quorum().numerator(), uc.quorum().denominator())));
      }
      case Governance.GovAction.NewConstitution nc ->
          PlutusV4Data.newConstitution(
              prev(nc.prevActionId()), PlutusV4Data.constitution(nc.scriptHash()));
      case Governance.GovAction.InfoAction ignored -> PlutusV4Data.infoAction();
    };
  }
}
