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

import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.*;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.BytesKey;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

/**
 * Assembles a Plutus {@code ScriptContext} ({@code Data}) for a redeemer and applies it to a script
 * under the correct calling convention (V1/V2 spending = 3 args {@code (datum, redeemer, ctx)};
 * V1/V2 minting/cert/reward = 2 args {@code (redeemer, ctx)}; V3 = 1 arg {@code (ctx)}). The
 * per-field encoding is {@link ScriptDataBuilder} and the byte-exact target is <a
 * href="../../../../../../../../../lode/research/plutus/scriptcontext-encoding.md">scriptcontext-encoding.md</a>.
 *
 * <p><b>Model-limited fields.</b> Resolved-input {@code TxOut} (B2), output datum + reference
 * script (B1), withdrawals (B3), the V3 {@code TxCert} certificate list (B4), the V2/V3 redeemers
 * map (B6), the V3 {@code txInfoVotes} map (B5a) and the V3 proposal procedures (B5b — all seven
 * {@code GovernanceAction} arms, byte-exact vs the cardano-ledger golden in {@code
 * TranslationGoldenTest} + the per-arm {@code ScriptContextBuilderTest}) are now emitted. The
 * legacy V1/V2 {@code DCert} list is now emitted too — a strictly-narrower 1:1 translation that
 * matches the node's {@code transTxCertV1V2} and <em>throws</em> on a Conway-only cert exactly as
 * the node returns {@code Left CertificateNotSupported} (see {@link #dcertV1V2}). Still emitted
 * with the correct <em>shape</em> but partial until their B-stage extensions land (tracked in
 * {@code lode/plan/phase-2-enforcement.md}): the VOTE/PROPOSE redeemer-map entries. The live
 * block-validation differential measures the resulting gap; enforcement stays off until it is zero.
 */
public final class ScriptContextBuilder {

  private ScriptContextBuilder() {}

  /**
   * The Conway bootstrap-phase protocol major: {@code hardforkConwayBootstrapPhase pv = pvMajor pv
   * == 9} (cardano-ledger {@code Cardano.Ledger.Core.TxCert}). During this phase the V3 {@code
   * transTxCert} drops the deposit/refund of a deposit-carrying stake (de)registration (a
   * deliberately-preserved PV9 bug, cardano-ledger issue #4863 — "can never be removed for
   * Conway"). See {@link #txCertV3}.
   */
  private static final int CONWAY_BOOTSTRAP_PV = 9;

  /**
   * The default protocol major for callers that have no per-block protocol version handy (tests,
   * forensic capture, the standalone {@code DCert}/voting helpers). Any value other than {@link
   * #CONWAY_BOOTSTRAP_PV} selects the post-bootstrap (current/mainnet) translation — the deposit
   * {@code Maybe} is emitted as {@code Just deposit}. The phase-2 validator/soak path threads the
   * real per-block protocol version instead (see {@link Phase2Validator}).
   */
  static final int DEFAULT_PROTOCOL_MAJOR = 11; // van-Rossem; any non-9 value ⇒ post-bootstrap

  /**
   * The first protocol major of the <b>Babbage</b> era (upstream {@code vasilPV}). Babbage
   * introduced the three {@code BabbageContextError} arms a PlutusV1 context can hit — {@code
   * ReferenceInputsNotSupported}, {@code InlineDatumsNotSupported}, {@code
   * ReferenceScriptsNotSupported} — and promoted a Byron {@code TxOut} from a silently-dropped
   * entry (the Alonzo behaviour) to a hard {@code ByronTxOutInContext} failure. See {@link
   * #resolvedTxOutV1}.
   */
  private static final int BABBAGE_PV = 7;

  /**
   * The first protocol major of the <b>Conway</b> era (upstream {@code changPV}). Conway's own
   * {@code transTxOutV1} <em>drops</em> the reference-script restriction and no longer rejects
   * reference inputs outright — it translates them for their side effects instead (conformance
   * SCR-20). Carrying Babbage's two extra restrictions into Conway would false-reject Conway
   * history.
   */
  private static final int CONWAY_PV = 9;

  /**
   * A script-context <b>translation</b> failure — the node's {@code ContextError}, which reaches
   * the UTXOS rule as {@code CollectErrors [BadTranslation …]}. Upstream builds a {@code TxInfo} as
   * {@code Either ContextError TxInfo}, and a {@code Left} <b>rejects the transaction</b>; it is
   * emphatically not an {@code is_valid = false} phase-2 script failure. The translation therefore
   * fails closed rather than fabricating a credential, a datum or a whole {@code TxOut} — a
   * fabricated context makes bean evaluate a real script against inputs the network never agreed
   * to, and forge a block the network rejects (P-CTXERR).
   *
   * <p>Extends {@link IllegalStateException} so every existing fail-closed catch site (notably
   * {@link Phase2Validator}, which catches {@code Throwable} and marks the redeemer failed) keeps
   * behaving exactly as before, while a caller that wants to tell a translation failure apart from
   * a script-evaluation failure can test for this type and read {@link #reason()}.
   */
  public static final class ContextError extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    /** The upstream {@code ContextError} arm a failure corresponds to. */
    public enum Reason {
      /** Alonzo tag 1 — an input is absent from the UTxO map. Every era, every language. */
      TRANSLATION_LOGIC_MISSING_INPUT("TranslationLogicMissingInput"),
      /** Babbage tag 0 — a Byron ({@code AddrBootstrap}) {@code TxOut} reached the context. */
      BYRON_TX_OUT_IN_CONTEXT("ByronTxOutInContext"),
      /** Babbage tag 4 — a PlutusV1 context saw an inline datum. Babbage onwards. */
      INLINE_DATUMS_NOT_SUPPORTED("InlineDatumsNotSupported"),
      /** Babbage tag 5 — a PlutusV1 context saw a reference script. <b>Babbage only.</b> */
      REFERENCE_SCRIPTS_NOT_SUPPORTED("ReferenceScriptsNotSupported"),
      /** Babbage tag 6 — a PlutusV1 context saw reference inputs. <b>Babbage only.</b> */
      REFERENCE_INPUTS_NOT_SUPPORTED("ReferenceInputsNotSupported"),
      /** Conway tag 9 — a Conway-only certificate has no legacy {@code DCert} form. */
      CERTIFICATE_NOT_SUPPORTED("CertificateNotSupported"),
      /**
       * Babbage tag 2 — a redeemer pointer resolves to nothing in the body ({@code
       * Babbage.transTxRedeemers}, cardano-ledger {@code a8202cd7f3} {@code
       * eras/babbage/impl/src/Cardano/Ledger/Babbage/TxInfo.hs:206-213, 298-299}). Raised here only
       * for a Dijkstra guarding redeemer ({@link WitnessSet.Redeemer.Tag#GUARD}) in a PlutusV1-V3
       * context, see {@code guardingInLegacyContext}.
       */
      REDEEMER_POINTER_POINTS_TO_NOTHING("RedeemerPointerPointsToNothing"),
      /**
       * Conway tag 12 — a PlutusV1/V2 context in a transaction with {@code voting_procedures}. This
       * and the next three are {@link #guardConwayFeaturesForPlutusV1V2}'s.
       */
      VOTING_PROCEDURES_FIELD_NOT_SUPPORTED("VotingProceduresFieldNotSupported"),
      /**
       * Conway tag 13 — a PlutusV1/V2 context in a transaction with {@code proposal_procedures}.
       */
      PROPOSAL_PROCEDURES_FIELD_NOT_SUPPORTED("ProposalProceduresFieldNotSupported"),
      /** Conway tag 14 — a PlutusV1/V2 context in a transaction with a non-zero donation. */
      TREASURY_DONATION_FIELD_NOT_SUPPORTED("TreasuryDonationFieldNotSupported"),
      /** Conway tag 11 — a PlutusV1/V2 context in a transaction declaring the treasury value. */
      CURRENT_TREASURY_FIELD_NOT_SUPPORTED("CurrentTreasuryFieldNotSupported"),
      /**
       * Alonzo tag 7 (wrapped in Babbage tag 8 in ConwayContextError: {@code [8, [7, text]]}) — a
       * validity-interval bound is past the consensus {@link ForecastHorizon} ({@code
       * Alonzo/Plutus/TxInfo.hs:173, 211}, {@code Babbage/TxInfo.hs:306-307}, {@code
       * Conway/TxInfo.hs:249-250}).
       */
      TIME_TRANSLATION_PAST_HORIZON("TimeTranslationPastHorizon"),
      /**
       * Conway tag 15 — at {@code protocolMajor >= 11} a PlutusV3 context whose transaction spends
       * an input that is also a reference input fails translation ({@code
       * checkReferenceInputsNotDisjointFromInputs}, cardano-ledger {@code
       * eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:510-512,825-836}; unconditionally in
       * Dijkstra, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:447-449}).
       */
      REFERENCE_INPUTS_NOT_DISJOINT_FROM_INPUTS("ReferenceInputsNotDisjointFromInputs");

      private final String upstreamName;

      Reason(String upstreamName) {
        this.upstreamName = upstreamName;
      }

      /** The cardano-ledger {@code ContextError} constructor name. */
      public String upstreamName() {
        return upstreamName;
      }
    }

    private final Reason reason;
    private final String detail;
    private final transient Transaction.Input sourceInput;
    private final int sourceOutputIndex;
    private final WitnessSet.Redeemer.Tag redeemerTag;
    private final int redeemerIndex;
    private final List<Transaction.Input> nonDisjointRefInputs;

    ContextError(Reason reason, String message) {
      this(reason, message, message, null, -1, null, 0, List.of());
    }

    ContextError(Reason reason, String message, String detail) {
      this(reason, message, detail, null, -1, null, 0, List.of());
    }

    ContextError(
        Reason reason,
        String message,
        String detail,
        Transaction.Input sourceInput,
        int sourceOutputIndex,
        WitnessSet.Redeemer.Tag redeemerTag,
        int redeemerIndex) {
      this(
          reason,
          message,
          detail,
          sourceInput,
          sourceOutputIndex,
          redeemerTag,
          redeemerIndex,
          List.of());
    }

    ContextError(
        Reason reason,
        String message,
        String detail,
        Transaction.Input sourceInput,
        int sourceOutputIndex,
        WitnessSet.Redeemer.Tag redeemerTag,
        int redeemerIndex,
        List<Transaction.Input> nonDisjointRefInputs) {
      super(message);
      this.reason = reason;
      this.detail = detail;
      this.sourceInput = sourceInput;
      this.sourceOutputIndex = sourceOutputIndex;
      this.redeemerTag = redeemerTag;
      this.redeemerIndex = redeemerIndex;
      this.nonDisjointRefInputs = List.copyOf(nonDisjointRefInputs);
    }

    /** The upstream {@code ContextError} arm this failure corresponds to. */
    public Reason reason() {
      return reason;
    }

    /** The diagnostic detail string (for {@code TimeTranslationPastHorizon}, its {@code Text}). */
    public String detail() {
      return detail;
    }

    /** The spent or reference input that triggered a {@code TxOutSource} error, if any. */
    public Optional<Transaction.Input> sourceInput() {
      return Optional.ofNullable(sourceInput);
    }

    /** The created output index that triggered a {@code TxOutSource} error, if any. */
    public OptionalInt sourceOutputIndex() {
      return sourceOutputIndex >= 0 ? OptionalInt.of(sourceOutputIndex) : OptionalInt.empty();
    }

    /** The redeemer tag for {@link Reason#REDEEMER_POINTER_POINTS_TO_NOTHING}, if typed. */
    public Optional<WitnessSet.Redeemer.Tag> redeemerTag() {
      return Optional.ofNullable(redeemerTag);
    }

    /** The raw redeemer index for {@link Reason#REDEEMER_POINTER_POINTS_TO_NOTHING}. */
    public int redeemerIndex() {
      return redeemerIndex;
    }

    /**
     * The overlapping inputs for {@link Reason#REFERENCE_INPUTS_NOT_DISJOINT_FROM_INPUTS}, in
     * canonical {@code TxIn} order; empty for every other reason.
     */
    public List<Transaction.Input> nonDisjointRefInputs() {
      return nonDisjointRefInputs;
    }

    /**
     * A {@link ContextError} for {@code RedeemerPointerPointsToNothing (tag, index)} when a
     * redeemer pointer does not resolve to an entry in the transaction body.
     */
    public static ContextError redeemerPointerPointsToNothing(
        WitnessSet.Redeemer.Tag tag, int index) {
      String detail = "(" + tag + ", " + Integer.toUnsignedLong(index) + ")";
      return new ContextError(
          Reason.REDEEMER_POINTER_POINTS_TO_NOTHING,
          Reason.REDEEMER_POINTER_POINTS_TO_NOTHING.upstreamName() + ": " + detail,
          detail,
          null,
          -1,
          tag,
          index);
    }

    /**
     * A {@link ContextError} for {@code ReferenceInputsNotDisjointFromInputs} (Conway tag 15) when
     * {@code intersection} — the transaction's spent inputs that are also reference inputs, in
     * canonical {@code TxIn} order — is non-empty. The detail renders each input as {@code
     * txIdHex#index} so the message form decodes back to the same inputs.
     */
    public static ContextError referenceInputsNotDisjointFromInputs(
        List<Transaction.Input> intersection) {
      StringBuilder rendered = new StringBuilder();
      for (Transaction.Input in : intersection) {
        if (rendered.length() > 0) {
          rendered.append(", ");
        }
        rendered
            .append(HexFormat.of().formatHex(in.txId()))
            .append('#')
            .append(Long.toUnsignedString(in.index()));
      }
      String detail = rendered.toString();
      return new ContextError(
          Reason.REFERENCE_INPUTS_NOT_DISJOINT_FROM_INPUTS,
          Reason.REFERENCE_INPUTS_NOT_DISJOINT_FROM_INPUTS.upstreamName() + ": " + detail,
          detail,
          null,
          -1,
          null,
          0,
          intersection);
    }
  }

  /** A {@link ContextError} whose message leads with the upstream constructor name. */
  private static ContextError contextError(ContextError.Reason reason, String detail) {
    return new ContextError(reason, reason.upstreamName() + ": " + detail, detail);
  }

  /** A {@link ContextError} originating from a spent or reference input {@code in}. */
  private static ContextError contextErrorFromInput(
      ContextError.Reason reason, Transaction.Input in) {
    String detail = fromInput(in);
    return new ContextError(reason, reason.upstreamName() + ": " + detail, detail, in, -1, null, 0);
  }

  /** A {@link ContextError} originating from created output {@code outputIndex}. */
  private static ContextError contextErrorFromOutput(ContextError.Reason reason, int outputIndex) {
    String detail = fromOutput(outputIndex);
    return new ContextError(
        reason, reason.upstreamName() + ": " + detail, detail, null, outputIndex, null, 0);
  }

  /** A {@link ContextError} for {@code TimeTranslationPastHorizon Text} (X67). */
  static ContextError timeTranslationPastHorizon(String pastHorizonDetail) {
    return contextError(ContextError.Reason.TIME_TRANSLATION_PAST_HORIZON, pastHorizonDetail);
  }

  /** Upstream's {@code TxOutSource}: the spent input a translated {@code TxOut} came from. */
  private static String fromInput(Transaction.Input in) {
    return "TxOutFromInput " + HexFormat.of().formatHex(in.txId()) + "#" + in.index();
  }

  /**
   * Upstream's {@code TxOutSource}: the created-output index a translated {@code TxOut} came from.
   */
  private static String fromOutput(int index) {
    return "TxOutFromOutput " + index;
  }

  /** Ascending by (txId bytes, index) — the ledger's {@code TxIn} ordering for txInfo inputs. */
  private static final Comparator<Transaction.Input> TXIN_ORDER = Comparator.naturalOrder();

  /**
   * The ledger's {@code TxIn} ordering, shared by the two-pointer disjoint-input scans here and in
   * the Dijkstra context builder.
   */
  public static final Comparator<Transaction.Input> INPUT_ORDER = TXIN_ORDER;

  /**
   * The inputs sorted into the ledger's {@code TxIn} order (ascending by txId bytes, then index) —
   * a fresh list. This is the order the ledger's redeemer pointer indexes (the {@code inputs} field
   * is a set), so both the {@code ScriptPurpose}/{@code ScriptInfo} here and {@link
   * Phase2Validator#findScript} must index it (not the raw wire order) to pick the same spent
   * input.
   */
  public static List<Transaction.Input> sortedInputs(List<Transaction.Input> inputs) {
    List<Transaction.Input> sorted = new ArrayList<>(inputs);
    sorted.sort(TXIN_ORDER);
    return sorted;
  }

  /**
   * Build the applied UPLC term for {@code redeemer}'s script: the program applied to its arguments
   * (datum/redeemer/context) per the language's calling convention. The script is evaluated by the
   * caller ({@link Phase2Validator}).
   */
  public static UplcAst.Term apply(
      UplcAst.Program program,
      WitnessSet.PlutusScript.Language lang,
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      WitnessSet ws,
      Map<Transaction.Input, UtxoEntry> utxo) {
    return apply(program, lang, redeemer, tx, ws, utxo, null);
  }

  /**
   * As above, with a {@link SlotTime} for the validity-interval slot→POSIX conversion ({@code null}
   * emits raw slots — legacy). Defaults to the post-bootstrap protocol major (see {@link
   * #DEFAULT_PROTOCOL_MAJOR}); the phase-2 path uses the {@code protocolMajor} overload below.
   */
  public static UplcAst.Term apply(
      UplcAst.Program program,
      WitnessSet.PlutusScript.Language lang,
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      WitnessSet ws,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime) {
    return apply(program, lang, redeemer, tx, ws, utxo, slotTime, DEFAULT_PROTOCOL_MAJOR);
  }

  /**
   * Per-transaction {@code ScriptContext} memo: the redeemer-independent inputs (the sorted input
   * lists and the encoded {@code TxInfo} {@code byte[]} per language) computed once and shared
   * across every redeemer of the same transaction. The {@code TxInfo} encoding still runs its
   * validation first ({@link #guardConwayFeaturesForPlutusV1V2} then the {@code txInfo} build,
   * before the per-redeemer purpose/{@code scriptInfo}), so a cached hit is indistinguishable from
   * a fresh build — including which arm throws first. One instance per transaction: the cached
   * bytes are only valid for the ({@code tx}, {@code ws}, {@code utxo}, {@code slotTime}, {@code
   * protocolMajor}) it was created with.
   */
  static final class TxContextCache {
    private final Transaction tx;
    private final WitnessSet ws;
    private final Map<Transaction.Input, UtxoEntry> utxo;
    private final SlotTime slotTime;
    private final int protocolMajor;

    /**
     * The judging era's major for the era-indexed V1/V2 translation rules (the validity-interval
     * closure, the reference-input handling): the birth-era floor above the enacted major on a
     * from-genesis boot, the enacted major everywhere else. The V3 translation rules stay on {@link
     * #protocolMajor}: they are version-gated upstream (bootstrap phase, tag 15).
     */
    private final int eraMajor;

    private List<Transaction.Input> sortedInputs;
    private List<Transaction.Input> sortedRefInputs;
    private Map<BytesKey, DatumEntry> datumByHash;
    private List<DatumEntry> sortedDatums;
    private List<byte[]> sortedMintPolicies;
    private List<Credential> sortedWithdrawalCredentials;
    private List<Governance.Voter> sortedVoters;
    private List<Cert> certs;
    private List<Governance.ProposalProcedure> proposals;
    private final Map<WitnessSet.PlutusScript.Language, byte[]> txInfo =
        new EnumMap<>(WitnessSet.PlutusScript.Language.class);

    TxContextCache(
        Transaction tx,
        WitnessSet ws,
        Map<Transaction.Input, UtxoEntry> utxo,
        SlotTime slotTime,
        int protocolMajor) {
      this(tx, ws, utxo, slotTime, protocolMajor, protocolMajor);
    }

    TxContextCache(
        Transaction tx,
        WitnessSet ws,
        Map<Transaction.Input, UtxoEntry> utxo,
        SlotTime slotTime,
        int protocolMajor,
        int eraMajor) {
      this.tx = tx;
      this.ws = ws;
      this.utxo = utxo;
      this.slotTime = slotTime;
      this.protocolMajor = protocolMajor;
      this.eraMajor = eraMajor;
    }

    List<Transaction.Input> sortedInputs() {
      if (sortedInputs == null) {
        sortedInputs = ScriptContextBuilder.sortedInputs(tx.inputs());
      }
      return sortedInputs;
    }

    List<Transaction.Input> sortedRefInputs() {
      if (sortedRefInputs == null) {
        sortedRefInputs = ScriptContextBuilder.sortedInputs(tx.referenceInputs());
      }
      return sortedRefInputs;
    }

    /**
     * A witness datum by its {@code Blake2b.hash256}, built once over the witness set. The first
     * datum with a hash wins, exactly as the linear scan in {@link
     * ScriptContextBuilder#resolveSpendingDatum} returns the first match.
     */
    byte[] datumByHash(byte[] hash) {
      ensureDatums(ws);
      if (hash == null) {
        return null;
      }
      DatumEntry entry = datumByHash.get(BytesKey.of(hash));
      return entry == null ? null : entry.datum();
    }

    /**
     * R5-S1-010: hash every witness datum once, populating both the by-hash lookup and the
     * hash-sorted datum list. A lone {@link #datumByHash} lookup used to hash the whole datum list,
     * and every {@code txInfo} build hashed it again for the sorted view. One map serves both: the
     * lookup reads the entry's datum instead of keeping a second hash→bytes map.
     */
    private void ensureDatums(WitnessSet ws) {
      if (sortedDatums != null) {
        return;
      }
      List<byte[]> datums = ws.plutusDatums();
      Map<BytesKey, DatumEntry> byHash = HashMap.newHashMap(datums.size());
      for (byte[] d : datums) {
        byte[] hash = Blake2b.hash256(d);
        byHash.putIfAbsent(BytesKey.of(hash), new DatumEntry(hash, d));
      }
      datumByHash = byHash;
      List<DatumEntry> entries = new ArrayList<>(byHash.values());
      entries.sort((x, y) -> Arrays.compareUnsigned(x.hash(), y.hash()));
      sortedDatums = entries;
    }

    /**
     * R5-S1-010: the witness datums deduplicated by hash and sorted by hash, hashed once per
     * transaction and shared by the {@code txInfo} builds.
     */
    List<DatumEntry> sortedDatums(WitnessSet ws) {
      ensureDatums(ws);
      return sortedDatums;
    }

    List<byte[]> sortedMintPolicies() {
      if (sortedMintPolicies == null) {
        sortedMintPolicies = ScriptContextBuilder.sortedMintPolicies(tx);
      }
      return sortedMintPolicies;
    }

    List<Credential> sortedWithdrawalCredentials() {
      if (sortedWithdrawalCredentials == null) {
        sortedWithdrawalCredentials = ScriptContextBuilder.sortedWithdrawalCredentials(tx);
      }
      return sortedWithdrawalCredentials;
    }

    List<Governance.Voter> sortedVoters() {
      if (sortedVoters == null) {
        sortedVoters = ScriptContextBuilder.sortedVoters(tx);
      }
      return sortedVoters;
    }

    /**
     * The transaction's certificates in redeemer-pointer order, resolved once per transaction.
     * Every {@code Certifying} purpose of every redeemer indexes this same list, so the accessor
     * chain ({@code certificates().certs()}) runs once instead of once per redeemer.
     */
    List<Cert> certs() {
      if (certs == null) {
        certs = tx.certificates().certs();
      }
      return certs;
    }

    /**
     * The transaction's governance proposals in redeemer-pointer order, resolved once per
     * transaction — the {@code Proposing} counterpart of {@link #certs()}.
     */
    List<Governance.ProposalProcedure> proposals() {
      if (proposals == null) {
        proposals = tx.governanceProposals();
      }
      return proposals;
    }

    /**
     * The encoded {@code TxInfo} for {@code lang}, built once per language. The build keeps the
     * uncached validation order: the V1/V2 guard, then the {@code txInfo} construction (which is
     * what can throw a translation error), before the caller builds the per-redeemer purpose or
     * {@code scriptInfo}.
     */
    byte[] txInfo(WitnessSet.PlutusScript.Language lang) {
      byte[] cached = txInfo.get(lang);
      if (cached != null) {
        return cached;
      }
      List<Transaction.Input> si = sortedInputs();
      List<Transaction.Input> sri = sortedRefInputs();
      byte[] encoded =
          switch (lang) {
            case V1 -> {
              guardConwayFeaturesForPlutusV1V2(tx); // the first step of the V1 TxInfo
              yield txInfoV1(tx, ws, utxo, si, sri, slotTime, eraMajor, this);
            }
            case V2 -> {
              guardConwayFeaturesForPlutusV1V2(tx); // the first step of the V2 TxInfo
              yield txInfoV2(tx, ws, utxo, si, sri, slotTime, eraMajor, this);
            }
            case V3 -> txInfoV3(tx, ws, utxo, si, sri, slotTime, protocolMajor, this);
            case V4 ->
                throw new IllegalStateException(
                    "the PlutusV4 ScriptContext is not built by this builder (Plutus V4 steps"
                        + " L2-L4)");
          };
      txInfo.put(lang, encoded);
      return encoded;
    }
  }

  /**
   * As above, with the per-block {@code protocolMajor} version. It controls the V3 {@code
   * txInfoTxCerts} deposit translation: a deposit-carrying stake (de)registration's {@code Maybe
   * Lovelace} is {@code Nothing} during the Conway bootstrap phase ({@code protocolMajor == 9}) and
   * {@code Just deposit} otherwise — matching cardano-ledger Conway {@code transTxCert} (see {@link
   * #txCertV3}). The phase-2 validator/soak path MUST pass the real per-block protocol version.
   */
  public static UplcAst.Term apply(
      UplcAst.Program program,
      WitnessSet.PlutusScript.Language lang,
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      WitnessSet ws,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      int protocolMajor) {
    return apply(program, lang, redeemer, tx, ws, utxo, slotTime, protocolMajor, null);
  }

  /**
   * As above, sharing the redeemer-independent {@code TxInfo} (and sorted inputs) across the
   * redeemers of one transaction through {@code cache} (a per-transaction {@link TxContextCache};
   * {@code null} builds everything fresh). The V3 arm skips the pre-{@code buildContext} {@link
   * #resolveSpendingDatum} call: the V3 script takes a single argument (the datum is never a
   * separate script arg) and {@code buildContext} already resolves it inside {@code scriptInfoV3}.
   */
  public static UplcAst.Term apply(
      UplcAst.Program program,
      WitnessSet.PlutusScript.Language lang,
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      WitnessSet ws,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      int protocolMajor,
      TxContextCache cache) {

    byte[] redeemerData = redeemer.redeemerCbor();
    byte[] spendingDatum =
        lang == WitnessSet.PlutusScript.Language.V3
            ? null
            : resolveSpendingDatum(redeemer, tx, utxo, ws, cache);
    UplcAst.Term ctxArg =
        dataArg(buildContext(lang, redeemer, tx, ws, utxo, slotTime, protocolMajor, cache));

    return switch (lang) {
      case V1, V2 -> {
        // Spending scripts take (datum, redeemer, context); minting/cert/reward take (redeemer,
        // context).
        if (redeemer.tag() == WitnessSet.Redeemer.Tag.SPEND) {
          yield applyAll(program.term(), dataArg(spendingDatum), dataArg(redeemerData), ctxArg);
        }
        yield applyAll(program.term(), dataArg(redeemerData), ctxArg);
      }
      // V3: a single argument — the whole ScriptContext (redeemer + spending datum live inside it).
      // V4 likewise: the ledger applies the one V4 ScriptContext (cardano-ledger 505fa722,
      // Language.hs:582-601, mkTermToEvaluate ... . pure . PV3.toData . unPlutusV4Args).
      case V3, V4 -> applyAll(program.term(), ctxArg);
    };
  }

  /**
   * The Level 2a sibling of {@link #apply}: the same argument terms {@code apply} folds onto the
   * validator, returned unfolded — left-to-right, one {@link UplcAst.Term.Constant} per script
   * argument — so the prefix tier can resume from its pre-evaluated function value ({@link
   * com.zw3rk.bean.plutus.uplc.CekMachine#evaluateApplied}) and the compiled tier can ingest them
   * as constants. Reuses the same datum/redeemer/context builds as {@code apply} (an absent datum
   * or redeemer is unit); the per-transaction {@link TxContextCache} overload shares the
   * redeemer-independent prefix exactly as {@code apply} does.
   */
  public static UplcAst.Term[] arguments(
      WitnessSet.PlutusScript.Language lang,
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      WitnessSet ws,
      Map<Transaction.Input, UtxoEntry> utxo) {
    return arguments(lang, redeemer, tx, ws, utxo, null);
  }

  /**
   * As {@link #arguments(WitnessSet.PlutusScript.Language, WitnessSet.Redeemer, Transaction,
   * WitnessSet, Map)} with a {@link SlotTime} for the validity-interval slot→POSIX conversion.
   */
  public static UplcAst.Term[] arguments(
      WitnessSet.PlutusScript.Language lang,
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      WitnessSet ws,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime) {
    return arguments(lang, redeemer, tx, ws, utxo, slotTime, DEFAULT_PROTOCOL_MAJOR);
  }

  /**
   * As above, with the per-block {@code protocolMajor} version (the same version {@link #apply}
   * takes for the V3 deposit translation).
   */
  public static UplcAst.Term[] arguments(
      WitnessSet.PlutusScript.Language lang,
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      WitnessSet ws,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      int protocolMajor) {
    return arguments(lang, redeemer, tx, ws, utxo, slotTime, protocolMajor, null);
  }

  /**
   * As above, sharing the redeemer-independent {@code TxInfo} across the redeemers of one
   * transaction through {@code cache} (the same cache {@link #apply} takes).
   */
  public static UplcAst.Term[] arguments(
      WitnessSet.PlutusScript.Language lang,
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      WitnessSet ws,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      int protocolMajor,
      TxContextCache cache) {
    byte[] redeemerData = redeemer.redeemerCbor();
    byte[] spendingDatum =
        lang == WitnessSet.PlutusScript.Language.V3
            ? null
            : resolveSpendingDatum(redeemer, tx, utxo, ws, cache);
    UplcAst.Term ctxArg =
        dataArg(buildContext(lang, redeemer, tx, ws, utxo, slotTime, protocolMajor, cache));

    return switch (lang) {
      case V1, V2 -> {
        if (redeemer.tag() == WitnessSet.Redeemer.Tag.SPEND) {
          yield new UplcAst.Term[] {dataArg(spendingDatum), dataArg(redeemerData), ctxArg};
        }
        yield new UplcAst.Term[] {dataArg(redeemerData), ctxArg};
      }
      case V3, V4 -> new UplcAst.Term[] {ctxArg};
    };
  }

  /**
   * Build the {@code ScriptContext} {@code Data} (CBOR) for a redeemer. Public for tests (and the
   * forensic phase-2 capture).
   */
  public static byte[] buildContext(
      WitnessSet.PlutusScript.Language lang,
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      WitnessSet ws,
      Map<Transaction.Input, UtxoEntry> utxo) {
    return buildContext(lang, redeemer, tx, ws, utxo, null);
  }

  /**
   * As above, with a {@link SlotTime} for the validity-interval slot→POSIX conversion. A {@code
   * null} {@code slotTime} emits raw slots (legacy). Defaults to the post-bootstrap protocol major
   * (see {@link #DEFAULT_PROTOCOL_MAJOR}); the phase-2 path uses the {@code protocolMajor}
   * overload.
   */
  public static byte[] buildContext(
      WitnessSet.PlutusScript.Language lang,
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      WitnessSet ws,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime) {
    return buildContext(lang, redeemer, tx, ws, utxo, slotTime, DEFAULT_PROTOCOL_MAJOR);
  }

  /**
   * As above, with the per-block {@code protocolMajor} version (see the {@link #apply} overload).
   * It controls only the V3 {@code txInfoTxCerts} deposit translation ({@code Nothing} during the
   * Conway bootstrap phase, {@code protocolMajor == 9}); the rest of the context is
   * version-agnostic here. Public for tests and the forensic phase-2 capture.
   *
   * <p>WB-11: {@code protocolMajor} is the JUDGING era's major — the birth-era floor above the
   * enacted major on a born-ahead chain — exactly as the cached path's {@code TxContextCache}
   * carries it. The uncached path has no validator to read a floor from, so callers judging a
   * born-ahead chain must pass the floor themselves; passing the enacted major judges as the
   * earlier era (Babbage validity and ref-input rules on a major-8 Conway-born chain).
   */
  public static byte[] buildContext(
      WitnessSet.PlutusScript.Language lang,
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      WitnessSet ws,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      int protocolMajor) {
    return buildContext(lang, redeemer, tx, ws, utxo, slotTime, protocolMajor, null);
  }

  /**
   * As above, sharing the redeemer-independent {@code TxInfo} (and sorted inputs) across the
   * redeemers of one transaction through {@code cache} (a per-transaction {@link TxContextCache};
   * {@code null} builds everything fresh). The validation order is unchanged: the V1/V2 guard and
   * the {@code txInfo} build run before the per-redeemer purpose/{@code scriptInfo}.
   */
  public static byte[] buildContext(
      WitnessSet.PlutusScript.Language lang,
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      WitnessSet ws,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      int protocolMajor,
      TxContextCache cache) {
    if (cache != null) {
      List<Transaction.Input> cachedInputs = cache.sortedInputs();
      return switch (lang) {
        case V1 ->
            scriptContextV1V2(cache.txInfo(lang), purposeV1V2(redeemer, cachedInputs, tx, cache));
        case V2 ->
            scriptContextV1V2(cache.txInfo(lang), purposeV1V2(redeemer, cachedInputs, tx, cache));
        case V3 ->
            scriptContextV3(
                cache.txInfo(lang),
                orUnit(redeemer.redeemerCbor()),
                scriptInfoV3(
                    redeemer,
                    cachedInputs,
                    tx,
                    resolveSpendingDatum(redeemer, tx, utxo, ws, cache),
                    protocolMajor,
                    cache));
        case V4 ->
            throw new IllegalStateException(
                "the PlutusV4 ScriptContext is not built by this builder (Plutus V4 steps L2-L4)");
      };
    }

    List<Transaction.Input> sortedInputs = sortedInputs(tx.inputs());
    List<Transaction.Input> sortedRefInputs = sortedInputs(tx.referenceInputs());

    return switch (lang) {
      case V1 -> {
        guardConwayFeaturesForPlutusV1V2(tx); // the first step of the V1 TxInfo
        yield scriptContextV1V2(
            txInfoV1(tx, ws, utxo, sortedInputs, sortedRefInputs, slotTime, protocolMajor, null),
            purposeV1V2(redeemer, sortedInputs, tx, null));
      }
      case V2 -> {
        guardConwayFeaturesForPlutusV1V2(tx); // the first step of the V2 TxInfo
        yield scriptContextV1V2(
            txInfoV2(tx, ws, utxo, sortedInputs, sortedRefInputs, slotTime, protocolMajor, null),
            purposeV1V2(redeemer, sortedInputs, tx, null));
      }
      case V3 ->
          scriptContextV3(
              txInfoV3(tx, ws, utxo, sortedInputs, sortedRefInputs, slotTime, protocolMajor, null),
              orUnit(redeemer.redeemerCbor()),
              // The V3 ScriptInfo.SpendingScript carries the SAME Maybe Datum the node feeds —
              // Conway
              // resolves it with getBabbageSpendingDatum = `inlineDatum <|> witnessByHash` (inline
              // Just, hash Just, none Nothing), NOT the hash-only getAlonzoSpendingDatum. So reuse
              // resolveSpendingDatum (the V1/V2 spend-arg path), which already implements that. (A
              // prior fix wrongly made this hash-only via getAlonzoSpendingDatum, returning Nothing
              // for inline-datum spends → the validator read Nothing where the node had Just(datum)
              // and errored — a self-inflicted phase-2 divergence; see Cardano.Ledger.Babbage.UTxO
              // getBabbageSpendingDatum + lode/research/plutus/phase2-live-differential.md.)
              scriptInfoV3(
                  redeemer,
                  sortedInputs,
                  tx,
                  resolveSpendingDatum(redeemer, tx, utxo, ws),
                  protocolMajor,
                  null));
      // The PlutusV4 ScriptContext (a list-encoded record with a 19-field TxInfo, Plutus V4
      // specification section 3) is not built here: it is the Dijkstra context of steps L2 to L4.
      // Until then no V4 script reaches phase 2 (the Dijkstra validator defers witness-set key 8,
      // and a type-4 reference script is carried as a hash only), so this arm is a guard, never a
      // path.
      case V4 ->
          throw new IllegalStateException(
              "the PlutusV4 ScriptContext is not built by this builder (Plutus V4 steps L2-L4)");
    };
  }

  /**
   * A PlutusV1 or PlutusV2 script has no view of the Conway-only body fields, so the ledger refuses
   * to translate its context when the transaction carries one: cardano-ledger's {@code
   * guardConwayFeaturesForPlutusV1V2} ({@code a8202cd7f3} {@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:368-397}, the first step of the V1 and V2
   * {@code toPlutusTxInfo} at {@code :423, :467}; {@code cardano-ledger-conway-1.22.1.0} the same
   * at {@code :352-381, :405, :442}; the Dijkstra V1/V2 contexts call it too, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:328, :394}). It checks, in this order:
   * {@code voting_procedures} not empty ({@code VotingProceduresFieldNotSupported}, Conway context
   * error 12), {@code proposal_procedures} not empty ({@code ProposalProceduresFieldNotSupported},
   * 13), {@code treasury_donation} not zero ({@code TreasuryDonationFieldNotSupported}, 14), and
   * {@code current_treasury_value} declared, whatever its value ({@code
   * CurrentTreasuryFieldNotSupported}, 11; tags at {@code :247-264}).
   *
   * <p>Like every context error this is a script-collection failure ({@code CollectErrors
   * [BadTranslation …]}), not a failing script: it refuses the transaction on both {@code is_valid}
   * arms. {@link Phase2Validator} raises it as such on its enforcing path.
   *
   * @throws ContextError for the first Conway-only field {@code tx} carries
   */
  public static void guardConwayFeaturesForPlutusV1V2(Transaction tx) {
    if (!tx.governance().votes().isEmpty()) {
      throw contextError(
          ContextError.Reason.VOTING_PROCEDURES_FIELD_NOT_SUPPORTED,
          tx.governance().votes().size() + " voter(s) in a PlutusV1/V2 context");
    }
    if (!tx.governanceProposals().isEmpty()) {
      throw contextError(
          ContextError.Reason.PROPOSAL_PROCEDURES_FIELD_NOT_SUPPORTED,
          tx.governanceProposals().size() + " proposal(s) in a PlutusV1/V2 context");
    }
    if (tx.donation() != 0) { // a u64: any non-zero bit pattern is a non-zero donation
      throw contextError(
          ContextError.Reason.TREASURY_DONATION_FIELD_NOT_SUPPORTED,
          Long.toUnsignedString(tx.donation()) + " lovelace in a PlutusV1/V2 context");
    }
    if (tx.currentTreasuryValuePresent()) {
      throw contextError(
          ContextError.Reason.CURRENT_TREASURY_FIELD_NOT_SUPPORTED,
          Long.toUnsignedString(tx.currentTreasuryValue()) + " lovelace in a PlutusV1/V2 context");
    }
  }

  /**
   * Checks the validity-interval endpoints against the {@link ForecastHorizon} carried by {@code
   * slotTime}, in the ledger's {@code transValidityInterval} order ({@code invalidBefore} first,
   * then {@code invalidHereafter}; {@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:307-334}).
   *
   * @throws ContextError with {@link ContextError.Reason#TIME_TRANSLATION_PAST_HORIZON} on the
   *     first past-horizon bound
   */
  public static void guardValidityIntervalHorizon(
      Transaction.ValidityInterval vi, SlotTime slotTime) {
    if (slotTime != null) {
      guardValidityIntervalHorizon(vi, slotTime.horizon());
    }
  }

  /**
   * Checks the validity-interval endpoints against {@code horizon} ({@code invalidBefore} first,
   * then {@code invalidHereafter}). No-op when {@code horizon} is {@code null} or unscheduled.
   *
   * @throws ContextError with {@link ContextError.Reason#TIME_TRANSLATION_PAST_HORIZON} on the
   *     first past-horizon bound
   */
  public static void guardValidityIntervalHorizon(
      Transaction.ValidityInterval vi, ForecastHorizon horizon) {
    if (horizon == null || vi == null) {
      return;
    }
    if (vi.start().isPresent()) {
      long startSlot = vi.start().getAsLong();
      if (!horizon.isWithinHorizon(startSlot)) {
        throw timeTranslationPastHorizon(horizon.pastHorizonDetail(startSlot));
      }
    }
    if (vi.end().isPresent()) {
      long endSlot = vi.end().getAsLong();
      if (!horizon.isWithinHorizon(endSlot)) {
        throw timeTranslationPastHorizon(horizon.pastHorizonDetail(endSlot));
      }
    }
  }

  /** Plutus {@code Data} unit (Constr 0 []) — the placeholder for an absent datum/redeemer Data. */
  private static final byte[] UNIT_DATA = constr(0, List.of());

  /**
   * A non-null Plutus {@code Data} value: the argument, or unit when absent (never feed null Data).
   */
  private static byte[] orUnit(byte[] data) {
    return data != null ? data : UNIT_DATA;
  }

  // ---- ScriptPurpose / ScriptInfo ------------------------------------------

  /** V1/V2 {@code ScriptPurpose} for a redeemer. */
  private static byte[] purposeV1V2(
      WitnessSet.Redeemer redeemer,
      List<Transaction.Input> sortedInputs,
      Transaction tx,
      TxContextCache cache) {
    return switch (redeemer.tag()) {
      // V1/V2 Spending purpose: the TxOutRef's TxId is wrapped Constr 0 [B] (not the V3 bare B).
      case SPEND -> constr(1, List.of(txOutRef(spentInput(redeemer, sortedInputs), true)));
      case MINT -> constr(0, List.of(b(mintPolicy(redeemer, tx, cache))));
      // Rewarding=Constr 2 [StakingCredential] — the withdrawn reward account (B3 sorted order).
      case REWARD -> constr(2, List.of(stakingHash(rewardCred(redeemer, tx, cache))));
      // Certifying=Constr 3 [DCert] — the legacy V1/V2 DCert for the certificate the redeemer
      // indexes (like SPEND indexes an input). The cert→DCert translation is `transTxCertV1V2`,
      // matching the node exactly (see {@link #dcertV1V2}); a Conway-only cert (the unsupported
      // arms) throws, mirroring the node's `Left CertificateNotSupported`.
      case CERT -> constr(3, List.of(dcertV1V2(certAtForCert(tx, redeemer.index(), cache))));
      // Voting/proposing are Conway (PlutusV3) purposes — a V1/V2 script is never run for them.
      case VOTE, PROPOSE ->
          throw new IllegalStateException("voting/proposing redeemer with a PlutusV1/V2 script");
      case GUARD -> throw guardingInLegacyContext(redeemer);
    };
  }

  /**
   * A Dijkstra guarding redeemer reached a PlutusV1-V3 context. Dijkstra phase 2 refuses every
   * V1-V3 script of a transaction with a script-hash guard first ({@code
   * GuardScriptHashesNotSupported}, cardano-ledger {@code 505fa722} {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:486-519}), so a guarding pointer that
   * still arrives here names a key-hash guard: {@code dijkstraRedeemerPointerInverse} resolves it
   * to nothing ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:1265-1270,
   * 1316-1317}) and the redeemers translation fails with {@code RedeemerPointerPointsToNothing}
   * ({@code eras/babbage/impl/src/Cardano/Ledger/Babbage/TxInfo.hs:206-213}).
   */
  private static ContextError guardingInLegacyContext(WitnessSet.Redeemer redeemer) {
    String detail =
        "guarding redeemer "
            + Integer.toUnsignedLong(redeemer.index())
            + " in a PlutusV1-V3 context";
    return new ContextError(
        ContextError.Reason.REDEEMER_POINTER_POINTS_TO_NOTHING,
        ContextError.Reason.REDEEMER_POINTER_POINTS_TO_NOTHING.upstreamName() + ": " + detail,
        detail,
        null,
        -1,
        redeemer.tag(),
        redeemer.index());
  }

  /**
   * The certificate a {@code Certifying} redeemer indexes — the cert at {@code index} in the
   * transaction's certificate list (its insertion order, as the ledger's redeemer pointer indexes
   * it). Throws if out of range (a malformed redeemer pointer — the node would not have a cert
   * there either).
   */
  private static Cert certAtForCert(Transaction tx, int index) {
    return certAtForCert(tx, index, null);
  }

  private static Cert certAtForCert(Transaction tx, int index, TxContextCache cache) {
    List<Cert> certs = cache != null ? cache.certs() : tx.certificates().certs();
    if (index < 0 || index >= certs.size()) {
      throw ContextError.redeemerPointerPointsToNothing(WitnessSet.Redeemer.Tag.CERT, index);
    }
    return certs.get(index);
  }

  /**
   * Translate one Conway certificate to a legacy PlutusV1/V2 {@code DCert} ({@code
   * PlutusLedgerApi.V1.DCert}) — byte-exact with cardano-ledger's {@code transTxCertV1V2} (Conway
   * {@code TxInfo.hs}; the shared subset is {@code Alonzo.transTxCertCommon}). The legacy {@code
   * DCert} is strictly narrower than the Conway {@code TxCert}: the translation is a 1:1 map
   * (exactly one {@code DCert} per cert), and any Conway-only certificate <b>fails</b> the context
   * build ({@code Left CertificateNotSupported}) rather than being dropped, duplicated, or emitted
   * as a placeholder. The supported arms:
   *
   * <ul>
   *   <li>stake <b>register</b> (deposit or not) → {@code DCertDelegRegKey [StakingHash cred]}
   *       (Constr 0); the deposit is dropped (legacy {@code DCert} has no deposit field).
   *   <li>stake <b>deregister</b> (refund or not) → {@code DCertDelegDeRegKey [StakingHash cred]}
   *       (Constr 1); refund dropped.
   *   <li><b>delegate to a pool</b> — pure {@code DelegStake pool} only → {@code DCertDelegDelegate
   *       [StakingHash cred, PubKeyHash pool]} (Constr 2).
   *   <li><b>pool register</b> → {@code DCertPoolRegister [PubKeyHash poolId, PubKeyHash vrf]}
   *       (Constr 3). The VRF field is the pool's VRF <em>key-hash</em> wrapped as a PubKeyHash
   *       (28-byte ADDRHASH form), per upstream {@code transTxCertCommon}.
   *   <li><b>pool retire</b> → {@code DCertPoolRetire [PubKeyHash poolId, Integer epoch]} (Constr
   *       4).
   * </ul>
   *
   * <p>Everything else is a Conway-only certificate with no legacy representation and therefore
   * throws (matching the node's typed {@code CertificateNotSupported} error):
   *
   * <ul>
   *   <li>vote-only delegation ({@code DelegVote}) and combined ({@code DelegStakeVote}) — the
   *       legacy {@code DelegStakeTxCert} pattern matches <em>only</em> {@code DelegStake}.
   *   <li>combined register+delegate ({@code RegDeleg}, on-chain tags 11/12/13) — no legacy
   *       constructor (V3's {@code TxCertRegDeleg} is genuinely new).
   *   <li>all governance certs — DRep (un)register/update, committee hot-auth / cold-resign.
   * </ul>
   *
   * <p>Constr indices verified against {@code PlutusLedgerApi.V1.DCert} (upstream {@code
   * makeIsDataIndexed}: RegKey 0, DeRegKey 1, Delegate 2, PoolRegister 3, PoolRetire 4, Genesis 5,
   * Mir 6) and the per-arm mapping against the node oracle ({@code ctxdump v2info}) on real
   * cert-bearing Preprod transactions.
   */
  private static byte[] dcertV1V2(Cert c) {
    return switch (c) {
      // Register (Shelley tag 0 / Conway deposit tag 7): DCertDelegRegKey (StakingHash cred).
      case Cert.RegStaking r -> constr(0, List.of(stakingHash(r.stake())));
      // Deregister (Shelley tag 1 / Conway refund tag 8): DCertDelegDeRegKey (StakingHash cred).
      case Cert.UnRegStaking r -> constr(1, List.of(stakingHash(r.stake())));
      // Delegate to a pool — ONLY the pure DelegStake form maps; vote/stake-vote forms are
      // Conway-only and unsupported in the legacy DCert (the node falls through to a Left).
      case Cert.DelegStaking d ->
          switch (d.delegatee()) {
            case Cert.Delegatee.Stake s ->
                constr(2, List.of(stakingHash(d.stake()), b(s.poolId())));
            case Cert.Delegatee.Vote ignored ->
                throw certNotSupported("vote-only delegation (DelegVote)");
            case Cert.Delegatee.StakeVote ignored ->
                throw certNotSupported("combined stake+vote delegation (DelegStakeVote)");
          };
      // Pool register: DCertPoolRegister (PubKeyHash poolId) (PubKeyHash vrfKeyHash).
      case Cert.PoolRegister p -> constr(3, List.of(b(p.poolId()), b(p.vrfKeyHash())));
      // Pool retire: DCertPoolRetire (PubKeyHash poolId) (Integer epoch).
      case Cert.PoolRetire p ->
          constr(4, List.of(b(p.poolId()), iBig(ValueConservation.u64(p.epoch()))));
      // PLT37-1: pre-Conway genesis delegation and MIR — DCertGenesis (Constr 5 []) and
      // DCertMir (Constr 6 []), per transTxCertV1V2 (Alonzo/Plutus/TxInfo.hs:359-366, 423-432).
      case Cert.GenesisDelegCert ignored -> constr(5, List.of());
      case Cert.MirCert ignored -> constr(6, List.of());
      // Conway-only certs with no legacy DCert representation — the node errors (Left), so do we.
      case Cert.RegDeleg ignored -> throw certNotSupported("combined register+delegate (RegDeleg)");
      case Cert.RegDRep ignored -> throw certNotSupported("DRep registration");
      case Cert.UpdateDRep ignored -> throw certNotSupported("DRep update");
      case Cert.UnRegDRep ignored -> throw certNotSupported("DRep deregistration");
      case Cert.AuthHotCommittee ignored ->
          throw certNotSupported("committee hot-key authorization");
      case Cert.ResignColdCommittee ignored ->
          throw certNotSupported("committee cold-key resignation");
      case Cert.LeiosKeyRegister ignored ->
          throw certNotSupported("Leios BLS voting-key registration (Dijkstra tag 19)");
    };
  }

  /**
   * The Conway-only-certificate failure for a PlutusV1/V2 context (node: CertificateNotSupported).
   */
  private static ContextError certNotSupported(String what) {
    // Same typed channel as the other translation failures; the message is unchanged.
    return new ContextError(
        ContextError.Reason.CERTIFICATE_NOT_SUPPORTED,
        "PlutusV1/V2 context: Conway-only certificate not supported by the legacy DCert: " + what);
  }

  /** V3 {@code ScriptInfo} (third ScriptContext field), injecting the spending datum. */
  private static byte[] scriptInfoV3(
      WitnessSet.Redeemer redeemer,
      List<Transaction.Input> sortedInputs,
      Transaction tx,
      byte[] spendingDatum,
      int protocolMajor,
      TxContextCache cache) {
    return switch (redeemer.tag()) {
      case SPEND ->
          constr(
              1,
              List.of(
                  txOutRef(spentInput(redeemer, sortedInputs)),
                  spendingDatum == null ? nothing() : just(spendingDatum)));
      case MINT -> constr(0, List.of(b(mintPolicy(redeemer, tx, cache))));
      case REWARD ->
          constr(2, List.of(credential(rewardCred(redeemer, tx, cache)))); // bare cred (B3)
      case CERT -> // CertifyingScript=Constr 3 [Integer idx, TxCert]
          constr(
              3,
              List.of(
                  i(Integer.toUnsignedLong(redeemer.index())),
                  certAt(tx, redeemer.index(), protocolMajor, cache)));
      // VotingScript=Constr 4 [Voter], ProposingScript=Constr 5 [Integer idx, ProposalProcedure].
      case VOTE -> constr(4, List.of(voterAt(tx, redeemer.index(), cache)));
      case PROPOSE ->
          constr(
              5,
              List.of(
                  i(Integer.toUnsignedLong(redeemer.index())),
                  proposalAt(tx, redeemer.index(), cache)));
      case GUARD -> throw guardingInLegacyContext(redeemer);
    };
  }

  private static Transaction.Input spentInput(
      WitnessSet.Redeemer redeemer, List<Transaction.Input> sortedInputs) {
    int index = redeemer.index();
    if (index < 0 || index >= sortedInputs.size()) {
      throw ContextError.redeemerPointerPointsToNothing(WitnessSet.Redeemer.Tag.SPEND, index);
    }
    return sortedInputs.get(index);
  }

  /**
   * The redeemer-indexed minting policy id (ascending by policy-id bytes) — the ledger's {@code
   * Mint} {@code RdmrPtr} order. Package-visible so {@link Phase2Validator} resolves a mint
   * redeemer's script through the SAME policy this builds into the scriptInfo/purpose (they must
   * agree, else a multi-policy mint runs the wrong script).
   */
  static byte[] mintPolicy(WitnessSet.Redeemer redeemer, Transaction tx) {
    return mintPolicy(redeemer, tx, null);
  }

  static byte[] mintPolicy(WitnessSet.Redeemer redeemer, Transaction tx, TxContextCache cache) {
    List<byte[]> policies = cache != null ? cache.sortedMintPolicies() : sortedMintPolicies(tx);
    int index = redeemer.index();
    if (index < 0 || index >= policies.size()) {
      throw ContextError.redeemerPointerPointsToNothing(WitnessSet.Redeemer.Tag.MINT, index);
    }
    return policies.get(index);
  }

  /**
   * Distinct mint policy ids in the ledger's {@code Set ScriptHash} order. Package-visible so the
   * script-purpose plan and ScriptContext cannot assign different redeemer indexes.
   */
  public static List<byte[]> sortedMintPolicies(Transaction tx) {
    if (tx.mint().quantities().isEmpty()) {
      return List.of();
    }
    List<byte[]> policies = new ArrayList<>();
    // Borrowed views: wrap the asset's bytes for the dedup probe and clone only the first
    // occurrence into the output — one copy per distinct policy instead of one per mint entry.
    Set<ByteBuffer> seen = HashSet.newHashSet(tx.mint().quantities().size());
    for (AssetId aid : tx.mint().quantities().keySet()) {
      byte[] policy = aid.policyIdReadOnly();
      if (seen.add(ByteBuffer.wrap(policy))) {
        policies.add(policy.clone());
      }
    }
    policies.sort(Arrays::compareUnsigned);
    return policies;
  }

  /** The reward-account credential a REWARD redeemer redeems (B3 sorted-withdrawal order). */
  static Credential rewardCred(WitnessSet.Redeemer redeemer, Transaction tx) {
    return rewardCred(redeemer, tx, null);
  }

  static Credential rewardCred(WitnessSet.Redeemer redeemer, Transaction tx, TxContextCache cache) {
    List<Credential> credentials =
        cache != null ? cache.sortedWithdrawalCredentials() : sortedWithdrawalCredentials(tx);
    int index = redeemer.index();
    if (index < 0 || index >= credentials.size()) {
      throw ContextError.redeemerPointerPointsToNothing(WitnessSet.Redeemer.Tag.REWARD, index);
    }
    return credentials.get(index);
  }

  /**
   * The script credential a VOTE redeemer's voter is controlled by (the voter at the redeemer's
   * index in the ledger's {@code Ord Voter} order), or {@code null} for a key voter / stake-pool
   * voter (which carry no Plutus script).
   */
  static Credential voteCred(WitnessSet.Redeemer redeemer, Transaction tx) {
    return voteCred(redeemer, tx, null);
  }

  static Credential voteCred(WitnessSet.Redeemer redeemer, Transaction tx, TxContextCache cache) {
    List<Governance.Voter> voters = cache != null ? cache.sortedVoters() : sortedVoters(tx);
    int index = redeemer.index();
    if (index < 0 || index >= voters.size()) {
      throw ContextError.redeemerPointerPointsToNothing(WitnessSet.Redeemer.Tag.VOTE, index);
    }
    Governance.Voter v = voters.get(index);
    return voterIsScript(v) ? new Credential(true, v.hash()) : null;
  }

  /**
   * Whether {@code redeemer}'s index is within the bounds of its target collection in {@code tx}.
   */
  static boolean isRedeemerPointerInRange(WitnessSet.Redeemer redeemer, Transaction tx) {
    return isRedeemerPointerInRange(redeemer, tx, null);
  }

  static boolean isRedeemerPointerInRange(
      WitnessSet.Redeemer redeemer, Transaction tx, TxContextCache cache) {
    int index = redeemer.index();
    if (index < 0) {
      return false;
    }
    return switch (redeemer.tag()) {
      case SPEND ->
          index < (cache != null ? cache.sortedInputs() : sortedInputs(tx.inputs())).size();
      case MINT ->
          index < (cache != null ? cache.sortedMintPolicies() : sortedMintPolicies(tx)).size();
      case REWARD ->
          index
              < (cache != null
                      ? cache.sortedWithdrawalCredentials()
                      : sortedWithdrawalCredentials(tx))
                  .size();
      case CERT -> index < (cache != null ? cache.certs() : tx.certificates().certs()).size();
      case VOTE -> index < (cache != null ? cache.sortedVoters() : sortedVoters(tx)).size();
      case PROPOSE -> index < (cache != null ? cache.proposals() : tx.governanceProposals()).size();
      case GUARD -> false;
    };
  }

  // ---- redeemers map (B6) --------------------------------------------------

  /**
   * The V3 {@code ScriptPurpose} for a redeemer (the redeemers-map key): Minting=0[CurrencySymbol],
   * Spending=1[TxOutRef], Rewarding=2[Credential bare], Certifying=3[Integer idx, TxCert]. (Unlike
   * the V3 {@code ScriptInfo}, a Spending purpose carries no datum.)
   */
  private static byte[] scriptPurposeV3(
      WitnessSet.Redeemer redeemer,
      List<Transaction.Input> sortedInputs,
      Transaction tx,
      int protocolMajor,
      TxContextCache cache) {
    return switch (redeemer.tag()) {
      case SPEND -> constr(1, List.of(txOutRef(spentInput(redeemer, sortedInputs))));
      case MINT -> constr(0, List.of(b(mintPolicy(redeemer, tx, cache))));
      case REWARD -> constr(2, List.of(credential(rewardCred(redeemer, tx, cache))));
      case CERT ->
          constr(
              3,
              List.of(
                  i(Integer.toUnsignedLong(redeemer.index())),
                  certAt(tx, redeemer.index(), protocolMajor, cache)));
      // Voting=Constr 4 [Voter], Proposing=Constr 5 [Integer idx, ProposalProcedure] (B5a/B5b).
      case VOTE -> constr(4, List.of(voterAt(tx, redeemer.index(), cache)));
      case PROPOSE ->
          constr(
              5,
              List.of(
                  i(Integer.toUnsignedLong(redeemer.index())),
                  proposalAt(tx, redeemer.index(), cache)));
      case GUARD -> throw guardingInLegacyContext(redeemer);
    };
  }

  /**
   * The transaction's redeemers in the ledger's {@code RdmrPtr} order — ascending by {@code (tag,
   * index)} — the order the {@code Map ScriptPurpose Redeemer} is iterated. The tag order is the
   * Conway {@code PlutusPurpose} constructor order (Spending,Minting,Certifying,Rewarding,…) with a
   * derived {@code Ord}, which equals bean's {@code Redeemer.Tag} ordinal order
   * (SPEND,MINT,CERT,REWARD). Verified vs upstream {@code ConwayPlutusPurpose}.
   */
  public static List<WitnessSet.Redeemer> sortedRedeemers(WitnessSet ws) {
    List<WitnessSet.Redeemer> sorted = new ArrayList<>(ws.redeemers());
    sorted.sort(
        Comparator.comparingInt((WitnessSet.Redeemer r) -> r.tag().ordinal())
            .thenComparing((a, b) -> Integer.compareUnsigned(a.index(), b.index())));
    return sorted;
  }

  /**
   * V2 redeemers map: {@code Map ScriptPurpose Redeemer} (V1/V2 purpose key, redeemer Data value).
   */
  private static List<byte[][]> redeemersV2(
      Transaction tx, WitnessSet ws, List<Transaction.Input> sortedInputs, TxContextCache cache) {
    List<byte[][]> out = new ArrayList<>();
    for (WitnessSet.Redeemer r : sortedRedeemers(ws)) {
      out.add(new byte[][] {purposeV1V2(r, sortedInputs, tx, cache), orUnit(r.redeemerCbor())});
    }
    return out;
  }

  /** V3 redeemers map: {@code Map ScriptPurpose Redeemer} (V3 purpose key, redeemer Data value). */
  private static List<byte[][]> redeemersV3(
      Transaction tx,
      WitnessSet ws,
      List<Transaction.Input> sortedInputs,
      int protocolMajor,
      TxContextCache cache) {
    List<byte[][]> out = new ArrayList<>();
    for (WitnessSet.Redeemer r : sortedRedeemers(ws)) {
      out.add(
          new byte[][] {
            scriptPurposeV3(r, sortedInputs, tx, protocolMajor, cache), orUnit(r.redeemerCbor())
          });
    }
    return out;
  }

  // ---- governance votes (B5a) ----------------------------------------------

  /** Voter outer-map order: CommitteeVoter(0) &lt; DRepVoter(1) &lt; StakePoolVoter(2). */
  private static int voterRank(Governance.Voter v) {
    return switch (v.role()) {
      case CC_HOT_KEY, CC_HOT_SCRIPT -> 0;
      case DREP_KEY, DREP_SCRIPT -> 1;
      case POOL_KEY -> 2;
    };
  }

  private static boolean voterIsScript(Governance.Voter v) {
    return v.role() == Governance.Role.CC_HOT_SCRIPT || v.role() == Governance.Role.DREP_SCRIPT;
  }

  /**
   * The ledger's {@code Ord Voter} (verified vs upstream {@code ConwayPlutusPurpose}/{@code
   * Voter}): by constructor (Committee &lt; DRep &lt; StakePool), then for Committee/DRep by the
   * credential's {@code Ord} (script-hash before key-hash, then hash ascending), and StakePool by
   * key-hash.
   */
  public static final Comparator<Governance.Voter> VOTER_ORDER =
      (a, b) -> {
        int r = Integer.compare(voterRank(a), voterRank(b));
        if (r != 0) {
          return r;
        }
        if (voterRank(a) != 2) { // Committee/DRep credential Ord: script before key, then hash
          int s = Integer.compare(voterIsScript(a) ? 0 : 1, voterIsScript(b) ? 0 : 1);
          if (s != 0) {
            return s;
          }
        }
        return a.compareHashUnsigned(b);
      };

  /**
   * Ledger {@code Map Voter} order, shared by redeemer planning and the V3 and V4 ScriptContext
   * translations.
   */
  public static List<Governance.Voter> sortedVoters(Transaction tx) {
    List<Governance.Voter> voters = new ArrayList<>(tx.governance().votes().keySet());
    voters.sort(VOTER_ORDER);
    return voters;
  }

  /** {@code Ord GovActionId}: by transaction id bytes, then the action index. */
  public static final Comparator<Governance.GovActionId> GOV_ACTION_ID_ORDER =
      (a, b) -> {
        int c = a.compareTxIdUnsigned(b);
        return c != 0 ? c : Integer.compare(a.index(), b.index());
      };

  /**
   * A Plutus {@code Voter}: Committee=0[cred], DRep=1[cred], StakePool=2[PubKeyHash]. The V3 sum,
   * which PlutusV4 reuses ({@link ScriptDataBuilder#committeeVoter}).
   */
  public static byte[] plutusVoter(Governance.Voter v) {
    return switch (v.role()) {
      case CC_HOT_KEY -> committeeVoter(credential(Credential.keyHash(v.hash())));
      case CC_HOT_SCRIPT -> committeeVoter(credential(Credential.scriptHash(v.hash())));
      case DREP_KEY -> drepVoter(credential(Credential.keyHash(v.hash())));
      case DREP_SCRIPT -> drepVoter(credential(Credential.scriptHash(v.hash())));
      case POOL_KEY -> stakePoolVoter(v.hash());
    };
  }

  /** A Plutus V3 {@code GovernanceActionId} = {@code Constr 0 [TxId(bare), idx]}. */
  public static byte[] plutusGovActionId(Governance.GovActionId id) {
    return constr(0, List.of(b(id.txId()), i(id.index())));
  }

  /**
   * A Plutus {@code Vote}: VoteNo=0, VoteYes=1, Abstain=2. The V3 sum, which PlutusV4 reuses
   * ({@link ScriptDataBuilder#vote}).
   */
  public static byte[] plutusVote(Governance.Vote vote) {
    return vote(vote);
  }

  /**
   * V3 {@code txInfoVotes :: Map Voter (Map GovActionId Vote)} — outer ascending by {@code Voter},
   * inner ascending by {@code GovActionId} (the ledger Map order the translation preserves; the
   * anchor on each voting procedure is dropped).
   */
  private static List<byte[][]> votesV3(Transaction tx, TxContextCache cache) {
    Map<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> votes =
        tx.governance().votes();
    List<Governance.Voter> voters = cache != null ? cache.sortedVoters() : sortedVoters(tx);
    List<byte[][]> out = new ArrayList<>();
    for (Governance.Voter v : voters) {
      out.add(new byte[][] {plutusVoter(v), map(innerVotes(votes.get(v)))});
    }
    return out;
  }

  private static List<byte[][]> innerVotes(Map<Governance.GovActionId, Governance.Vote> inner) {
    List<Governance.GovActionId> ids = new ArrayList<>(inner.keySet());
    ids.sort(GOV_ACTION_ID_ORDER);
    List<byte[][]> out = new ArrayList<>();
    for (Governance.GovActionId id : ids) {
      out.add(new byte[][] {plutusGovActionId(id), plutusVote(inner.get(id))});
    }
    return out;
  }

  // ---- proposals (B5b) -----------------------------------------------------

  /** V3 {@code txInfoProposalProcedures :: [ProposalProcedure]} — in transaction order. */
  private static List<byte[]> proposalsV3(Transaction tx) {
    List<byte[]> out = new ArrayList<>();
    for (Governance.ProposalProcedure p : tx.governanceProposals()) {
      out.add(proposalProcedure(p));
    }
    return out;
  }

  /**
   * The Plutus {@code Voter} a VOTE redeemer redeems — the {@code voting_procedures} voter at the
   * redeemer index, in {@code Voter} {@code Ord} (the order the votes map iterates, B5a).
   */
  private static byte[] voterAt(Transaction tx, int index, TxContextCache cache) {
    List<Governance.Voter> voters = cache != null ? cache.sortedVoters() : sortedVoters(tx);
    if (index < 0 || index >= voters.size()) {
      throw ContextError.redeemerPointerPointsToNothing(WitnessSet.Redeemer.Tag.VOTE, index);
    }
    return plutusVoter(voters.get(index));
  }

  /**
   * The Plutus {@code ProposalProcedure} a PROPOSE redeemer redeems — the tx proposal at the index.
   */
  private static byte[] proposalAt(Transaction tx, int index) {
    return proposalAt(tx, index, null);
  }

  private static byte[] proposalAt(Transaction tx, int index, TxContextCache cache) {
    List<Governance.ProposalProcedure> ps =
        cache != null ? cache.proposals() : tx.governanceProposals();
    if (index < 0 || index >= ps.size()) {
      throw ContextError.redeemerPointerPointsToNothing(WitnessSet.Redeemer.Tag.PROPOSE, index);
    }
    return proposalProcedure(ps.get(index));
  }

  /**
   * {@code ProposalProcedure} = {@code Constr 0 [deposit(I), returnAddr(Credential), govAction]}.
   */
  private static byte[] proposalProcedure(Governance.ProposalProcedure p) {
    return constr(
        0,
        List.of(
            iBig(ValueConservation.u64(p.deposit())),
            credential(accountCredential(p.rewardAccount())),
            governanceAction(p.action())));
  }

  /** The bare stake {@link Credential} of a 29-byte reward account (header bit 4 = script). */
  private static Credential accountCredential(byte[] account) {
    boolean isScript = (account[0] & 0x10) != 0;
    return new Credential(isScript, Arrays.copyOfRange(account, 1, account.length));
  }

  /**
   * A Plutus V3 {@code GovernanceAction} (Constr 0-6), grounded in plutus {@code V3/Contexts.hs}.
   */
  public static byte[] governanceAction(Governance.GovAction a) {
    return switch (a) {
      case Governance.GovAction.ParameterChange pc ->
          constr(
              0,
              List.of(
                  maybeGovActionId(pc.prevActionId()),
                  changedParameters(pc.protocolParamUpdate()),
                  maybeScriptHash(pc.guardrailScriptHash())));
      case Governance.GovAction.HardForkInitiation hf ->
          constr(
              1,
              List.of(maybeGovActionId(hf.prevActionId()), protocolVersion(hf.protocolVersion())));
      case Governance.GovAction.TreasuryWithdrawals tw ->
          constr(
              2,
              List.of(map(treasuryWithdrawalsMap(tw)), maybeScriptHash(tw.guardrailScriptHash())));
      case Governance.GovAction.NoConfidence nc ->
          constr(3, List.of(maybeGovActionId(nc.prevActionId())));
      case Governance.GovAction.UpdateCommittee uc ->
          constr(
              4,
              List.of(
                  maybeGovActionId(uc.prevActionId()),
                  list(removedMembersList(uc.removed())),
                  map(addedMembersMap(uc.added())),
                  committeeQuorum(uc.quorum())));
      case Governance.GovAction.NewConstitution cn ->
          // Constitution = Constr 0 [Maybe ScriptHash] (the anchor is dropped by the translation).
          constr(
              5,
              List.of(
                  maybeGovActionId(cn.prevActionId()),
                  constr(0, List.of(maybeScriptHash(cn.scriptHash())))));
      case Governance.GovAction.InfoAction ia -> constr(6, List.of());
    };
  }

  /** {@code Maybe GovernanceActionId}: {@code Just (Constr 0 [..])} / {@code Nothing}. */
  private static byte[] maybeGovActionId(java.util.Optional<Governance.GovActionId> id) {
    return id.isPresent() ? just(plutusGovActionId(id.get())) : nothing();
  }

  /** {@code Maybe ScriptHash}: {@code Just (B hash)} / {@code Nothing}. */
  private static byte[] maybeScriptHash(java.util.Optional<byte[]> h) {
    return h.isPresent() ? just(b(h.get())) : nothing();
  }

  /** Plutus V3 {@code ProtocolVersion} = {@code Constr 0 [I major, I minor]}. */
  public static byte[] protocolVersion(Governance.ProtocolVersion pv) {
    return constr(0, List.of(i(pv.major()), iBig(pv.exactMinor())));
  }

  /**
   * The committee quorum: a Plutus {@code Rational} = the tuple {@code Constr 0 [I num, I den]}, in
   * lowest terms. Upstream hands the script {@code transBoundedRational threshold} = {@code
   * PV3.fromHaskellRatio . unboundRational} (cardano-ledger {@code a8202cd7f3} {@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:710}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/TxInfo.hs:118-119}; the same lines at {@code
   * cardano-ledger-conway-1.22.1.0}, {@code TxInfo.hs:675}), the ratio the decoder built as {@code
   * n % d} ({@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168}), which
   * divides both terms by their greatest common divisor. bean keeps the written terms, so it
   * reduces here: a quorum written {@code 2/4} reaches the script as {@code 1/2}.
   */
  public static byte[] committeeQuorum(Governance.UnitInterval q) {
    BigInteger gcd = q.numerator().gcd(q.denominator());
    BigInteger num = gcd.signum() == 0 ? q.numerator() : q.numerator().divide(gcd);
    BigInteger den = gcd.signum() == 0 ? q.denominator() : q.denominator().divide(gcd);
    return constr(0, List.of(iBig(num), iBig(den)));
  }

  /**
   * {@code Set.toList ccToRemove}: the removed cold credentials in {@link Credential#LEDGER_ORDER},
   * not in the order the transaction wrote them ({@code Conway/TxInfo.hs:708}; relays {@code
   * :673}).
   */
  private static List<byte[]> removedMembersList(List<Credential> removed) {
    List<Credential> sorted = new ArrayList<>(removed);
    sorted.sort(Credential.LEDGER_ORDER);
    List<byte[]> out = new ArrayList<>(sorted.size());
    for (Credential c : sorted) {
      out.add(credential(c));
    }
    return out;
  }

  /**
   * {@code transMap … ccToAdd}: the added members in {@link Credential#LEDGER_ORDER} of their cold
   * credential, the order of {@code Map.toList} ({@code Conway/TxInfo.hs:709, :726-728}; relays
   * {@code :674, :691-693}).
   */
  private static List<byte[][]> addedMembersMap(List<Governance.CommitteeMember> added) {
    List<Governance.CommitteeMember> sorted = new ArrayList<>(added);
    sorted.sort(
        Comparator.comparing(Governance.CommitteeMember::coldCredential, Credential.LEDGER_ORDER));
    List<byte[][]> out = new ArrayList<>(sorted.size());
    for (Governance.CommitteeMember m : sorted) {
      out.add(
          new byte[][] {credential(m.coldCredential()), iBig(ValueConservation.u64(m.epoch()))});
    }
    return out;
  }

  /**
   * Plutus {@code Map Credential Lovelace} of treasury withdrawals: {@code transMap
   * transAccountAddress transCoinToLovelace withdrawals} ({@code Conway/TxInfo.hs:700-703}; relays
   * {@code :665-668}), so in the order of the ledger's {@code Map AccountAddress Coin}: the derived
   * {@code Ord AccountAddress} compares the network first ({@code Testnet < Mainnet}, the low
   * nibble of the header, {@code libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:183-190},
   * {@code BaseTypes.hs:885-888}), then the credential ({@link Credential#LEDGER_ORDER}); the key
   * keeps only the credential ({@code Plutus/TxInfo.hs:157-158}).
   *
   * <p>The coin is emitted through its exact <em>unsigned</em> 64-bit magnitude: a {@code coin} is
   * a uint64 held in a signed {@code long}, so one ≥ 2^63 reads negative and {@code i(long)} would
   * put a negative {@code I} where upstream's unbounded {@code Coin} puts a positive one — a
   * script-context byte divergence on the same map A-HIGH-13 fixed the total of.
   */
  private static List<byte[][]> treasuryWithdrawalsMap(
      Governance.GovAction.TreasuryWithdrawals tw) {
    List<byte[]> accounts = tw.rewardAccounts();
    List<Integer> order = new ArrayList<>(accounts.size());
    for (int k = 0; k < accounts.size(); k++) {
      order.add(k);
    }
    order.sort(
        (i, j) -> {
          byte[] a = accounts.get(i);
          byte[] b = accounts.get(j);
          int net = Integer.compare(a[0] & 0x0F, b[0] & 0x0F);
          if (net != 0) {
            return net;
          }
          int script = Integer.compare((a[0] & 0x10) != 0 ? 0 : 1, (b[0] & 0x10) != 0 ? 0 : 1);
          return script != 0 ? script : Arrays.compareUnsigned(a, 1, a.length, b, 1, b.length);
        });
    List<byte[][]> out = new ArrayList<>(order.size());
    for (int k : order) {
      out.add(
          new byte[][] {
            credential(accountCredential(tw.rewardAccounts().get(k))),
            iBig(ValueConservation.u64(tw.coins().get(k)))
          });
    }
    return out;
  }

  // ---- TxInfo (per version) ------------------------------------------------

  /**
   * The PlutusV1 {@code TxInfo}. Reference inputs are era-dependent and are <b>never</b> a field of
   * {@code PV1.TxInfo}:
   *
   * <ul>
   *   <li><b>Babbage</b> ({@code BABBAGE_PV}‥{@code CONWAY_PV}) rejects a transaction that carries
   *       any reference input outright — {@code unless (Set.null refInputs) $ Left
   *       (ReferenceInputsNotSupported refInputs)} (conformance SCR-19).
   *   <li><b>Conway onwards</b> allows them, but still runs {@code mapM_ (transTxInInfoV1 ltiUTxO)}
   *       over them for its <em>side effects</em> — so a Byron, inline-datum or unresolved
   *       reference input still fails the context even though it is invisible to the script
   *       (SCR-20).
   *   <li><b>Alonzo</b> has no reference-input field at all, so neither applies. Gating the Babbage
   *       rejection below {@code BABBAGE_PV} would be unreachable in practice but wrong in
   *       principle, so it is bounded on both sides.
   * </ul>
   */
  private static byte[] txInfoV1(
      Transaction tx,
      WitnessSet ws,
      Map<Transaction.Input, UtxoEntry> utxo,
      List<Transaction.Input> sortedInputs,
      List<Transaction.Input> sortedRefInputs,
      SlotTime slotTime,
      int protocolMajor,
      TxContextCache cache) {
    if (!sortedRefInputs.isEmpty() && protocolMajor >= BABBAGE_PV && protocolMajor < CONWAY_PV) {
      throw contextError(
          ContextError.Reason.REFERENCE_INPUTS_NOT_SUPPORTED,
          sortedRefInputs.size() + " reference input(s) in a PlutusV1 context");
    }
    byte[] validRange = validityInterval(tx.validityInterval(), slotTime, protocolMajor);
    List<byte[]> inputs = inputsV1(sortedInputs, utxo, protocolMajor);
    if (!sortedRefInputs.isEmpty() && protocolMajor >= CONWAY_PV) {
      // Translated purely for the failure side effects; the result is deliberately discarded.
      for (Transaction.Input in : sortedRefInputs) {
        resolvedTxOutV1(in, utxo.get(in), protocolMajor);
      }
    }
    return constr(
        0,
        List.of(
            list(inputs),
            list(outputsV1(tx, protocolMajor)),
            value(tx.fee(), MultiAsset.EMPTY, true),
            mintValueV1V2(tx.mint()),
            list(dcertsV1V2(tx)), // dcert: [DCert] (legacy V1/V2 translation, B4)
            list(withdrawalsV1(tx)), // wdrl: [(StakingCredential, Integer)]
            validRange,
            list(signatories(tx)),
            // R5-S1-010: the cache hashed the datums once; without one (the direct
            // script-context path) hash them here as before.
            list(
                datumAssocList(
                    cache != null ? cache.sortedDatums(ws) : sortedDatums(ws))), // data assoc list
            constr(0, List.of(b(tx.txId()))))); // id: V1 TxId = Constr 0 [B]
  }

  private static byte[] txInfoV2(
      Transaction tx,
      WitnessSet ws,
      Map<Transaction.Input, UtxoEntry> utxo,
      List<Transaction.Input> sortedInputs,
      List<Transaction.Input> sortedRefInputs,
      SlotTime slotTime,
      int protocolMajor,
      TxContextCache cache) {
    byte[] validRange = validityInterval(tx.validityInterval(), slotTime, protocolMajor);
    return constr(
        0,
        List.of(
            list(inputsV2(sortedInputs, utxo, true)),
            list(inputsV2(sortedRefInputs, utxo, true)), // reference inputs (V2: wrapped TxId)
            list(outputsV2(tx)),
            value(tx.fee(), MultiAsset.EMPTY, true),
            mintValueV1V2(tx.mint()),
            list(dcertsV1V2(tx)), // dcert: [DCert] (legacy V1/V2 translation, B4)
            map(withdrawalsV2(tx)), // wdrl: Map StakingCredential Integer
            validRange,
            list(signatories(tx)),
            map(redeemersV2(tx, ws, sortedInputs, cache)), // redeemers: Map ScriptPurpose Redeemer
            // R5-S1-010: the cache hashed the datums once (see txInfoV1).
            map(
                datumMapEntries(
                    cache != null ? cache.sortedDatums(ws) : sortedDatums(ws))), // data Map
            constr(0, List.of(b(tx.txId()))))); // id: V2 TxId = Constr 0 [B]
  }

  private static byte[] txInfoV3(
      Transaction tx,
      WitnessSet ws,
      Map<Transaction.Input, UtxoEntry> utxo,
      List<Transaction.Input> sortedInputs,
      List<Transaction.Input> sortedRefInputs,
      SlotTime slotTime,
      int protocolMajor,
      TxContextCache cache) {
    // Upstream evaluation order is preserved: transValidityInterval first (a past-horizon bound
    // wins over a missing input on every version), then the inputs, then the reference inputs.
    byte[] validRange = validityInterval(tx.validityInterval(), slotTime, protocolMajor);
    List<byte[]> resolvedInputs = inputsV2(sortedInputs, utxo, false);
    List<byte[]> resolvedRefInputs = inputsV2(sortedRefInputs, utxo, false);
    // checkReferenceInputsNotDisjointFromInputs (Conway/TxInfo.hs:510-512,825-836): from PV 11 a
    // spent input that is also a reference input fails V3 context translation with
    // ReferenceInputsNotDisjointFromInputs (Conway ContextError tag 15), even though phase 1
    // accepts the overlap (BabbageNonDisjointRefInputs is PV 9 and 10 only). Both lists arrive in
    // canonical TxIn order, so the intersection is reported in that order.
    if (protocolMajor >= 11 && !sortedInputs.isEmpty() && !sortedRefInputs.isEmpty()) {
      // Both lists arrive in canonical TxIn order: a two-pointer merge scan reports the
      // intersection in that order, allocating the overlap list only when one is found.
      List<Transaction.Input> overlap = null;
      int i = 0;
      int j = 0;
      while (i < sortedInputs.size() && j < sortedRefInputs.size()) {
        int cmp = INPUT_ORDER.compare(sortedInputs.get(i), sortedRefInputs.get(j));
        if (cmp == 0) {
          if (overlap == null) {
            overlap = new ArrayList<>();
          }
          overlap.add(sortedRefInputs.get(j));
          i++;
          j++;
        } else if (cmp < 0) {
          i++;
        } else {
          j++;
        }
      }
      if (overlap != null) {
        throw ContextError.referenceInputsNotDisjointFromInputs(overlap);
      }
    }
    return constr(
        0,
        List.of(
            list(resolvedInputs),
            list(resolvedRefInputs), // V3: bare TxId
            list(outputsV2(tx)),
            iBig(ValueConservation.u64(tx.fee())), // fee is bare Lovelace in V3
            mintValueV3(tx.mint()), // no ada entry
            list(certsV3(tx, protocolMajor)), // txCerts: [TxCert]
            map(withdrawalsV3(tx)), // wdrl: Map Credential Lovelace
            validRange,
            list(signatories(tx)),
            map(
                redeemersV3(
                    tx, ws, sortedInputs, protocolMajor, cache)), // redeemers: Map Purpose Redeemer
            // R5-S1-010: the cache hashed the datums once (see txInfoV1).
            map(datumMapEntries(cache != null ? cache.sortedDatums(ws) : sortedDatums(ws))),
            b(tx.txId()),
            map(votesV3(tx, cache)), // votes: Map Voter (Map GovActionId Vote)
            list(proposalsV3(tx)), // proposalProcedures (B5b)
            // Maybe Coin: upstream hands the script the unsigned Word64 value, so 2^63 or more is
            // `Just 9223372036854775808`, never Nothing and never a negative integer.
            tx.currentTreasuryValuePresent()
                ? just(iBig(ValueConservation.u64(tx.currentTreasuryValue())))
                : nothing(),
            tx.donation() == 0 ? nothing() : just(iBig(ValueConservation.u64(tx.donation())))));
  }

  // ---- withdrawals (B3) ----------------------------------------------------

  /**
   * A withdrawal resolved to its stake {@link Credential} and coin, ready to encode, with its
   * reward account's network nibble (HC87).
   */
  private record Wdrl(Credential cred, long coin, int network) {}

  /**
   * The transaction's withdrawals as {@link Wdrl}s in the ledger's {@code Ord RewardAccount} order
   * — the order the Plutus {@code TxInfo} withdrawals list/map carries, because the ledger
   * translation iterates {@code Map.toList} and the encoder does not re-sort ({@code
   * transTxBodyWithdrawals}; lode/research/plutus/scriptcontext-encoding.md §5). Within a <b>The
   * order is version-dependent</b> (verified against the cardano-ledger translation golden, {@code
   * TranslationGoldenTest}):
   *
   * <ul>
   *   <li><b>V1/V2</b> ({@code Map StakingCredential Integer}) re-sorts by the <em>Plutus</em>
   *       {@code Credential} {@code Ord} — {@code PubKeyCredential} before {@code ScriptCredential}
   *       — so <b>key-hash before script-hash</b> ({@code keyFirst=true}).
   *   <li><b>V3</b> ({@code Map Credential Lovelace}) preserves the <em>ledger</em> {@code Map
   *       RewardAccount} order (translated via {@code unsafeFromList}), whose derived {@code
   *       Credential} {@code Ord} is {@code ScriptHashObj} before {@code KeyHashObj} — so
   *       <b>script-hash before key-hash</b> ({@code keyFirst=false}).
   * </ul>
   *
   * Within a group, ties break on the 28-byte hash ascending. A reward account is {@code header ‖
   * 28-byte hash}; header bit 4 ({@code 0x10}) set = script credential.
   *
   * <p>HC87: the ledger order compares the network FIRST — {@code AccountAddress} derives {@code
   * Ord} over {@code (aaNetworkId, aaId)} with {@code Testnet < Mainnet} (cardano-ledger {@code
   * a8202cd7f3} {@code Address.hs:182-186}, {@code BaseTypes.hs:885-888}) — so the ledger-order arm
   * ({@code keyFirst=false}: V3 and the REWARD pointer plan) sorts on the header's low nibble
   * before the credential. Latent behind {@code WrongNetworkWithdrawal}, which refuses a mixed
   * network set in phase 1; the Plutus arm ({@code keyFirst=true}) orders credentials only.
   */
  private static List<Wdrl> sortedWithdrawals(Transaction tx, boolean keyFirst) {
    List<Wdrl> out = new ArrayList<>(tx.withdrawalEntries().size());
    for (Transaction.Withdrawal w : tx.withdrawalEntries()) {
      byte[] account = w.rewardAccount();
      if (account.length != 29) {
        continue; // malformed reward account — cannot resolve a 28-byte hash; skip defensively.
      }
      boolean isScript = (account[0] & 0x10) != 0;
      byte[] hash = Arrays.copyOfRange(account, 1, 29);
      out.add(new Wdrl(new Credential(isScript, hash), w.coin(), account[0] & 0x0F));
    }
    Comparator<Wdrl> byCredential =
        Comparator.<Wdrl>comparingInt(e -> e.cred().isScript() == keyFirst ? 1 : 0)
            .thenComparing((a, b) -> a.cred().compareHashUnsigned(b.cred()));
    out.sort(
        keyFirst
            ? byCredential
            : Comparator.<Wdrl>comparingInt(Wdrl::network).thenComparing(byCredential));
    return out;
  }

  /**
   * Ledger {@code Map RewardAccount} order (script credential first), shared by the REWARD pointer
   * plan and the V3 ScriptContext translation.
   */
  static List<Credential> sortedWithdrawalCredentials(Transaction tx) {
    return sortedWithdrawals(tx, false).stream().map(Wdrl::cred).toList();
  }

  /**
   * V1 {@code txInfoWdrl :: [(StakingCredential, Integer)]} — a tuple is {@code Constr 0 [k, v]}.
   */
  private static List<byte[]> withdrawalsV1(Transaction tx) {
    List<byte[]> out = new ArrayList<>();
    for (Wdrl w : sortedWithdrawals(tx, true)) { // V1: Plutus StakingCredential Ord (key-first)
      out.add(constr(0, List.of(stakingHash(w.cred()), iBig(ValueConservation.u64(w.coin())))));
    }
    return out;
  }

  /** V2 {@code txInfoWdrl :: Map StakingCredential Integer} (key = {@code StakingHash cred}). */
  private static List<byte[][]> withdrawalsV2(Transaction tx) {
    List<byte[][]> out = new ArrayList<>();
    for (Wdrl w : sortedWithdrawals(tx, true)) { // V2: Plutus StakingCredential Ord (key-first)
      out.add(new byte[][] {stakingHash(w.cred()), iBig(ValueConservation.u64(w.coin()))});
    }
    return out;
  }

  /** V3 {@code txInfoWdrl :: Map Credential Lovelace} (key = bare {@code Credential}). */
  private static List<byte[][]> withdrawalsV3(Transaction tx) {
    List<byte[][]> out = new ArrayList<>();
    // V3 wdrl preserves the ledger's `Map RewardAccount` order (ledger Credential Ord =
    // ScriptHashObj < KeyHashObj, i.e. script-first), NOT the Plutus StakingCredential Ord that
    // V1/V2 re-sort to. Verified vs the cardano-ledger translation golden.
    for (Wdrl w : sortedWithdrawals(tx, false)) { // V3 wdrl: script-first (ledger Credential Ord)
      out.add(new byte[][] {credential(w.cred()), iBig(ValueConservation.u64(w.coin()))});
    }
    return out;
  }

  // ---- certificates (B4, V3 TxCert) ----------------------------------------

  /**
   * The transaction's certificates as V3 {@code TxCert} {@code Data}, in transaction order (the
   * order is insertion, not sorted; a certificate's index is the V3 {@code Certifying} purpose
   * index). The Plutus constructor index per variant is fixed by upstream {@code
   * makeIsDataSchemaIndexed ''TxCert} (verified — see {@link Cert}). The legacy V1/V2 {@code DCert}
   * list is {@link #dcertsV1V2} (a strictly narrower 1:1 translation).
   */
  private static List<byte[]> certsV3(Transaction tx, int protocolMajor) {
    List<byte[]> out = new ArrayList<>();
    for (Cert c : tx.certificates().certs()) {
      out.add(txCertV3(c, protocolMajor));
    }
    return out;
  }

  /**
   * The transaction's certificates as legacy PlutusV1/V2 {@code DCert} {@code Data}, in transaction
   * order — a 1:1 map through {@link #dcertV1V2} (the node's {@code transTxCertV1V2}). The list is
   * the {@code txInfoDCert} field for both V1 and V2. A Conway-only certificate makes the whole
   * build throw (the node's {@code Left CertificateNotSupported}), so a V1/V2 script tx carrying an
   * unrepresentable cert fails its context build rather than seeing a wrong/partial list.
   */
  private static List<byte[]> dcertsV1V2(Transaction tx) {
    List<byte[]> out = new ArrayList<>();
    for (Cert c : tx.certificates().certs()) {
      out.add(dcertV1V2(c));
    }
    return out;
  }

  /**
   * A single V3 {@code TxCert} as {@code Data}, at protocol-major version {@code protocolMajor}.
   *
   * <p>The deposit/refund {@code Maybe Lovelace} of a <em>deposit-carrying</em> stake registration
   * ({@code RegDepositTxCert}, on-chain tag 7) and deregistration ({@code UnRegDepositTxCert}, tag
   * 8) is <b>{@code Nothing} during the Conway bootstrap phase</b> ({@code protocolMajor == 9},
   * {@code hardforkConwayBootstrapPhase}), and {@code Just deposit} otherwise — matching upstream
   * cardano-ledger Conway {@code transTxCert} ({@code Conway/TxInfo.hs}) exactly:
   *
   * <pre>{@code
   * RegDepositTxCert _ deposit -> ... transDeposit | bootstrap = Nothing | otherwise = Just deposit
   * UnRegDepositTxCert _ refund -> ... transRefund | bootstrap = Nothing | otherwise = Just refund
   * }</pre>
   *
   * This is a deliberately-preserved PV9 bug (cardano-ledger issue #4863 — "can never be removed
   * for Conway"). The bare Shelley register/deregister (tags 0/1, with an absent {@code
   * OptionalLong}) are {@code Nothing} at every version, and {@code RegDeleg} (tags 11/12/13)
   * carries an unconditional bare {@code Lovelace} — neither is touched by the bootstrap
   * conditional. Package-visible so {@code regression.Regression_v3_pv9_deposit_cert} can assert
   * the per-PV {@code Maybe}.
   */
  static byte[] txCertV3(Cert c, int protocolMajor) {
    boolean bootstrap = protocolMajor == CONWAY_BOOTSTRAP_PV;
    return switch (c) {
      case Cert.RegStaking r ->
          constr(0, List.of(credential(r.stake()), maybeDeposit(r.deposit(), bootstrap)));
      case Cert.UnRegStaking r ->
          constr(1, List.of(credential(r.stake()), maybeDeposit(r.refund(), bootstrap)));
      case Cert.DelegStaking d ->
          constr(2, List.of(credential(d.stake()), delegatee(d.delegatee())));
      case Cert.RegDeleg d ->
          constr(
              3,
              List.of(
                  credential(d.stake()),
                  delegatee(d.delegatee()),
                  iBig(ValueConservation.u64(d.deposit()))));
      case Cert.RegDRep d ->
          constr(4, List.of(credential(d.drep()), iBig(ValueConservation.u64(d.deposit()))));
      case Cert.UpdateDRep d -> constr(5, List.of(credential(d.drep())));
      case Cert.UnRegDRep d ->
          constr(6, List.of(credential(d.drep()), iBig(ValueConservation.u64(d.refund()))));
      case Cert.PoolRegister p -> constr(7, List.of(b(p.poolId()), b(p.vrfKeyHash())));
      case Cert.PoolRetire p ->
          constr(8, List.of(b(p.poolId()), iBig(ValueConservation.u64(p.epoch()))));
      case Cert.AuthHotCommittee a -> constr(9, List.of(credential(a.cold()), credential(a.hot())));
      case Cert.ResignColdCommittee a -> constr(10, List.of(credential(a.cold())));
      // PLT37-1: tags 5 and 6 do not exist in Conway (or Dijkstra): transTxCert has no arm for
      // them, so building a V3 context over a transaction carrying one is an error, not a guess.
      case Cert.GenesisDelegCert ignored ->
          throw new IllegalStateException(
              "PlutusV3 context: pre-Conway genesis_key_delegation (on-chain tag 5) is not a"
                  + " Conway TxCert");
      case Cert.MirCert ignored ->
          throw new IllegalStateException(
              "PlutusV3 context: pre-Conway move_instantaneous_rewards (on-chain tag 6) is not a"
                  + " Conway TxCert");
      // The Dijkstra Leios key registration (tag 19) has NO settled Plutus representation. Its
      // upstream pull request (cardano-ledger#6048) marks the certificate script-witness-free, and
      // whether it appears in the Dijkstra TxInfo certs list — and at which constructor index —
      // is unresolved (plan §8-U6). Refusing is loud and local: only a transaction that both
      // registers a Leios key AND runs a Plutus script can reach here, and it fails visibly rather
      // than feeding the script a guessed index whose wrong answer would be silent. Settle this
      // against the merged ledger before the respin.
      case Cert.LeiosKeyRegister ignored ->
          throw new IllegalStateException(
              "PlutusV3 context: the Dijkstra Leios BLS key registration (on-chain tag 19) has no"
                  + " pinned TxCert constructor index at cardano-ledger#6048's head — refusing"
                  + " rather than guessing one (plan §8-U6, re-verify at the release pin)");
    };
  }

  /**
   * The V3 {@code TxCert} for the certificate at {@code index} (the {@code Certifying} purpose), at
   * protocol-major version {@code protocolMajor} (see {@link #txCertV3} for the PV9 deposit rule).
   */
  private static byte[] certAt(Transaction tx, int index, int protocolMajor) {
    return certAt(tx, index, protocolMajor, null);
  }

  private static byte[] certAt(Transaction tx, int index, int protocolMajor, TxContextCache cache) {
    return txCertV3(certAtForCert(tx, index, cache), protocolMajor);
  }

  /**
   * The {@code Maybe Lovelace} deposit/refund of a deposit-carrying stake (de)registration. An
   * absent {@code OptionalLong} (the bare Shelley register/deregister, tags 0/1) is always {@code
   * Nothing}; a present deposit (tags 7/8) is {@code Nothing} during the Conway {@code bootstrap}
   * phase (protocol major 9) and {@code Just (I coin)} otherwise — cardano-ledger {@code
   * transTxCert} (see {@link #txCertV3}).
   */
  private static byte[] maybeDeposit(java.util.OptionalLong coin, boolean bootstrap) {
    return coin.isPresent() && !bootstrap
        ? just(iBig(ValueConservation.u64(coin.getAsLong())))
        : nothing();
  }

  /**
   * A {@code Delegatee}: DelegStake=0[pool], DelegVote=1[DRep], DelegStakeVote=2[pool, DRep]. The
   * V3 sum, which PlutusV4 reuses ({@link ScriptDataBuilder#delegStake}).
   */
  public static byte[] delegatee(Cert.Delegatee d) {
    return switch (d) {
      case Cert.Delegatee.Stake s -> delegStake(s.poolId());
      case Cert.Delegatee.Vote v -> delegVote(drep(v.drep()));
      case Cert.Delegatee.StakeVote sv -> delegStakeVote(sv.poolId(), drep(sv.drep()));
    };
  }

  /**
   * A {@code DRep}: DRep=0[Credential], AlwaysAbstain=1, AlwaysNoConfidence=2. The V3 sum, which
   * PlutusV4 reuses ({@link ScriptDataBuilder#drep}).
   */
  public static byte[] drep(Cert.DRep d) {
    return switch (d) {
      case Cert.DRep.Cred c -> ScriptDataBuilder.drep(credential(c.credential()));
      case Cert.DRep.AlwaysAbstain ignored -> drepAlwaysAbstain();
      case Cert.DRep.AlwaysNoConfidence ignored -> drepAlwaysNoConfidence();
    };
  }

  // ---- TxInfo field builders -----------------------------------------------

  /**
   * V1 {@code txInfoInputs}. A {@code null} from {@link #resolvedTxOutV1} means "drop this entry" —
   * the Alonzo {@code catMaybes} behaviour for a Byron input, which makes the list the script sees
   * <em>shorter</em> than the transaction's input set (conformance SCR-18).
   */
  private static List<byte[]> inputsV1(
      List<Transaction.Input> inputs, Map<Transaction.Input, UtxoEntry> utxo, int protocolMajor) {
    List<byte[]> out = new ArrayList<>(inputs.size());
    for (Transaction.Input in : inputs) {
      byte[] resolved = resolvedTxOutV1(in, utxo.get(in), protocolMajor);
      if (resolved == null) {
        continue; // Alonzo drops a Byron input rather than failing or fabricating one.
      }
      out.add(txInInfo(txOutRef(in, true), resolved)); // V1: wrapped TxId
    }
    return out;
  }

  private static List<byte[]> inputsV2(
      List<Transaction.Input> inputs, Map<Transaction.Input, UtxoEntry> utxo, boolean wrapTxId) {
    List<byte[]> out = new ArrayList<>(inputs.size());
    for (Transaction.Input in : inputs) {
      // V2 wraps the TxOutRef's TxId (Constr 0 [B]); V3 leaves it bare. Shared by
      // txInfoV2/txInfoV3.
      out.add(txInInfo(txOutRef(in, wrapTxId), resolvedTxOutV2(in, utxo.get(in))));
    }
    return out;
  }

  /**
   * Resolved {@code TxOut} (V1 shape) for a spent (or, from Conway, a reference) input — address
   * (payment + staking), value, datum. Fails closed instead of fabricating; returns {@code null}
   * only for the one case upstream drops rather than rejects.
   *
   * <p>Check order matters and is upstream's: Babbage's {@code transTxOutV1} tests the reference
   * script <em>before</em> the inline datum and {@code Either} short-circuits, so an output
   * carrying both reports {@code ReferenceScriptsNotSupported} (conformance SCR-19). Conway's own
   * {@code transTxOutV1} keeps only the inline-datum test and then falls through to {@code
   * Alonzo.transTxOut}, whose {@code Nothing} becomes {@code ByronTxOutInContext} (SCR-20).
   */
  private static byte[] resolvedTxOutV1(Transaction.Input in, UtxoEntry e, int protocolMajor) {
    if (e == null) {
      // Phase 1 normally pre-empts this with BadInputsUTxO; reaching it means something upstream is
      // wrong, and upstream still fails loudly rather than inventing an input.
      throw contextErrorFromInput(ContextError.Reason.TRANSLATION_LOGIC_MISSING_INPUT, in);
    }
    if (protocolMajor >= BABBAGE_PV
        && protocolMajor < CONWAY_PV
        && e.referenceScriptHash() != null) {
      throw contextErrorFromInput(ContextError.Reason.REFERENCE_SCRIPTS_NOT_SUPPORTED, in);
    }
    if (protocolMajor >= BABBAGE_PV && e.datum() != null && e.datum().inline() != null) {
      throw contextErrorFromInput(ContextError.Reason.INLINE_DATUMS_NOT_SUPPORTED, in);
    }
    Credential pay = e.paymentCredential();
    if (pay == null) {
      // A bootstrap (Byron) output has no payment credential. Alonzo filtered it out of the list;
      // Babbage turned that into a hard failure. Never a fabricated zero-hash credential.
      if (protocolMajor < BABBAGE_PV) {
        return null;
      }
      throw contextErrorFromInput(ContextError.Reason.BYRON_TX_OUT_IN_CONTEXT, in);
    }
    return txOutV1(
        address(pay, e.stakingCredential(), e.stakingPointer()),
        value(e.coin(), e.assets(), true),
        maybeDatumHashV1(e.datum()));
  }

  /**
   * Resolved {@code TxOut} (V2/V3 shape) — address (payment + staking), value, datum, ref script.
   * Inline datums and reference scripts are legal here; a Byron address is not, at any version
   * ({@code transTxOutAddr} returns {@code Nothing} for {@code AddrBootstrap} and {@code
   * transTxOutV2} turns that into {@code ByronTxOutInContext}). Reference inputs run through this
   * same translator, so a Byron reference input fails a V2/V3 context too (conformance SCR-30).
   */
  private static byte[] resolvedTxOutV2(Transaction.Input in, UtxoEntry e) {
    if (e == null) {
      throw contextErrorFromInput(ContextError.Reason.TRANSLATION_LOGIC_MISSING_INPUT, in);
    }
    Credential pay = e.paymentCredential();
    if (pay == null) {
      throw contextErrorFromInput(ContextError.Reason.BYRON_TX_OUT_IN_CONTEXT, in);
    }
    return txOutV2(
        address(pay, e.stakingCredential(), e.stakingPointer()),
        value(e.coin(), e.assets(), true),
        outputDatumFor(e.datum()),
        refScriptHashMaybe(e.referenceScriptHash()));
  }

  /**
   * V1 {@code txInfoOutputs}. Same era-dependent rules as {@link #resolvedTxOutV1}, against the
   * transaction's created outputs: Alonzo drops a Byron output ({@code mapMaybe}), Babbage onwards
   * rejects it, and the inline-datum / reference-script restrictions apply as documented there.
   */
  private static List<byte[]> outputsV1(Transaction tx, int protocolMajor) {
    List<Transaction.Output> outputs = tx.outputs();
    List<byte[]> out = new ArrayList<>(outputs.size());
    for (int ix = 0; ix < outputs.size(); ix++) {
      Transaction.Output o = outputs.get(ix);
      if (protocolMajor >= BABBAGE_PV
          && protocolMajor < CONWAY_PV
          && o.referenceScriptHash() != null) {
        throw contextErrorFromOutput(ContextError.Reason.REFERENCE_SCRIPTS_NOT_SUPPORTED, ix);
      }
      if (protocolMajor >= BABBAGE_PV && o.datum() != null && o.datum().inline() != null) {
        throw contextErrorFromOutput(ContextError.Reason.INLINE_DATUMS_NOT_SUPPORTED, ix);
      }
      byte[] address = o.address();
      Credential pay = Addresses.paymentCredentialOf(address);
      if (pay == null) {
        if (protocolMajor < BABBAGE_PV) {
          continue; // Alonzo drops a Byron output rather than failing or fabricating one.
        }
        throw contextErrorFromOutput(ContextError.Reason.BYRON_TX_OUT_IN_CONTEXT, ix);
      }
      out.add(
          txOutV1(
              address(pay, Addresses.stakeCredentialOf(address), Addresses.stakePointerOf(address)),
              value(o.value().coin(), o.value().multiAsset(), true),
              maybeDatumHashV1(o.datum())));
    }
    return out;
  }

  private static List<byte[]> outputsV2(Transaction tx) {
    List<Transaction.Output> outputs = tx.outputs();
    List<byte[]> out = new ArrayList<>(outputs.size());
    for (int ix = 0; ix < outputs.size(); ix++) {
      Transaction.Output o = outputs.get(ix);
      out.add(
          txOutV2(
              outputAddress(o, ix),
              value(o.value().coin(), o.value().multiAsset(), true),
              outputDatumFor(o.datum()),
              refScriptHashMaybe(o.referenceScriptHash())));
    }
    return out;
  }

  /**
   * V1 {@code TxOut} datum field — {@code Maybe DatumHash}. V1 has no inline datums, and an inline
   * datum is <em>not</em> silently translated to {@code Nothing}: from Babbage on it fails the
   * whole context ({@code InlineDatumsNotSupported}), and pre-Babbage it cannot occur, because an
   * Alonzo {@code transaction_output} is the legacy array form {@code [address, value,
   * ?datum_hash]} with no {@code datum_option}. Both callers reject it before reaching here, so a
   * {@code null} hash at this point genuinely means "no datum".
   */
  private static byte[] maybeDatumHashV1(Transaction.Output.OutputDatum d) {
    byte[] hash = d == null ? null : d.hash();
    return hash != null ? just(b(hash)) : nothing();
  }

  /**
   * V2/V3 {@code OutputDatum}: NoOutputDatum / OutputDatumHash / inline OutputDatum. PlutusV4
   * reuses the V2 sum unchanged.
   */
  public static byte[] outputDatumFor(Transaction.Output.OutputDatum d) {
    if (d == null) {
      return noOutputDatum();
    }
    byte[] inline = d.inline();
    if (inline != null) {
      return outputDatumInline(inline);
    }
    byte[] hash = d.hash();
    if (hash != null) {
      return outputDatumHash(hash);
    }
    return noOutputDatum();
  }

  /**
   * V2/V3 {@code TxOut} reference-script field — {@code Maybe ScriptHash}. The hash carries any
   * reference-script type (native scripts too), so it is passed in pre-computed rather than derived
   * from the typed Plutus script (which is {@code null} for a native reference script).
   */
  private static byte[] refScriptHashMaybe(byte[] refScriptHash) {
    return refScriptHash != null ? just(b(refScriptHash)) : nothing();
  }

  /**
   * Full {@code Address} of a V2/V3 output (payment + optional staking from the address bytes). A
   * Byron/bootstrap address has no payment credential and fails the context — {@code
   * transTxOutAddr} returns {@code Nothing} for {@code AddrBootstrap}, which {@code transTxOutV2}
   * turns into {@code ByronTxOutInContext} at every version that has a V2 translator. It is never
   * fabricated as a zero-hash key credential: that silently hands the script an address no one
   * controls. (The V1 path needs the Alonzo drop as well, so it inlines its own copy of this in
   * {@link #outputsV1}.)
   */
  private static byte[] outputAddress(Transaction.Output o, int index) {
    byte[] address = o.address();
    Credential pay = Addresses.paymentCredentialOf(address);
    if (pay == null) {
      throw contextErrorFromOutput(ContextError.Reason.BYRON_TX_OUT_IN_CONTEXT, index);
    }
    return address(pay, Addresses.stakeCredentialOf(address), Addresses.stakePointerOf(address));
  }

  /** Required-signer key hashes, ascending — {@code txInfoSignatories}. */
  private static List<byte[]> signatories(Transaction tx) {
    List<byte[]> hashes = new ArrayList<>(tx.requiredSigners());
    hashes.sort((x, y) -> Arrays.compareUnsigned(x, y));
    List<byte[]> out = new ArrayList<>(hashes.size());
    for (byte[] h : hashes) {
      out.add(b(h));
    }
    return out;
  }

  /**
   * Witness datums <b>deduplicated by hash</b> and sorted ascending by Blake2b-256 hash: list of
   * {@code (DatumHash, Datum)} entries. The node's witness datum set is a {@code Map DatumHash
   * Data} ({@code TxDats}, Alonzo {@code TxWits.hs} — {@code TxDatsRaw (Map DataHash Data)}), and
   * both V1 {@code txInfoData} ({@code map transDataPair (Map.toList (unTxDats …))}, Alonzo {@code
   * TxInfo.hs}) and the V2/V3 {@code Map} are built from that map — so a transaction carrying the
   * <em>same datum twice</em> on the wire collapses to a single entry. Bean decodes {@code
   * plutus_data} as a flat list ({@code ConwayTx} witness key 4), so without this dedup it emits a
   * duplicate {@code txInfoData} entry, inflating the ScriptContext a script folds over (a
   * constant, input-independent phase-2 ExBudget over-count — the safe-direction Class A V1-SPEND
   * memory cluster). A map keyed by the hash content keeps the first datum per hash; the subsequent
   * sort makes the result independent of first-seen order anyway. Regression: {@code
   * Regression_duplicate_witness_datum_dedup}.
   */
  private static List<DatumEntry> sortedDatums(WitnessSet ws) {
    return sortedDatums(ws.plutusDatums());
  }

  /** {@link #sortedDatums(WitnessSet)} over the witness set's {@code plutus_data} list. */
  private static List<DatumEntry> sortedDatums(List<byte[]> plutusDatums) {
    Map<BytesKey, DatumEntry> byHash = HashMap.newHashMap(plutusDatums.size());
    for (byte[] datum : plutusDatums) {
      byte[] hash = Blake2b.hash256(datum);
      byHash.putIfAbsent(BytesKey.of(hash), new DatumEntry(hash, datum));
    }
    List<DatumEntry> entries = new ArrayList<>(byHash.values());
    entries.sort((x, y) -> Arrays.compareUnsigned(x.hash(), y.hash()));
    return entries;
  }

  /**
   * V1 {@code txInfoData}: assoc list of {@code (DatumHash, Datum)} tuples = Constr 0 [hash,
   * datum].
   */
  private static List<byte[]> datumAssocList(WitnessSet ws) {
    return datumAssocList(sortedDatums(ws));
  }

  /** The {@code data} assoc list over an already-sorted datum list. */
  private static List<byte[]> datumAssocList(List<DatumEntry> datums) {
    List<byte[]> out = new ArrayList<>();
    for (DatumEntry e : datums) {
      out.add(constr(0, List.of(b(e.hash()), e.datum())));
    }
    return out;
  }

  /** V2/V3 {@code txInfoData}: {@code Map DatumHash Datum}, ascending by hash. */
  private static List<byte[][]> datumMap(WitnessSet ws) {
    return datumMap(ws.plutusDatums());
  }

  /**
   * {@code txInfoData} from a witness set's {@code plutus_data} list: {@code Map DatumHash Datum},
   * one entry per hash, ascending by hash — the ledger's {@code TxDats} map ({@code
   * transTxWitsDatums}), which PlutusV4 fills the same way.
   */
  public static List<byte[][]> datumMap(List<byte[]> plutusDatums) {
    return datumMapEntries(sortedDatums(plutusDatums));
  }

  /** The {@code data} map over an already-sorted datum list. */
  private static List<byte[][]> datumMapEntries(List<DatumEntry> datums) {
    List<byte[][]> out = new ArrayList<>();
    for (DatumEntry e : datums) {
      out.add(new byte[][] {b(e.hash()), e.datum()});
    }
    return out;
  }

  private record DatumEntry(byte[] hash, byte[] datum) {}

  /**
   * Resolve the spending datum for a SPEND redeemer exactly as cardano-ledger's {@code
   * getBabbageSpendingDatum} does (Conway's {@code getSpendingDatum}): {@code inlineDatum <|>
   * witnessByHash} — an inline datum on the spent output is used directly; otherwise a datum
   * <b>hash</b> on the output is matched against the witness datum set (Blake2b-256); otherwise
   * {@code Nothing}. There is deliberately NO single-witness-datum fallback: for a valid spend the
   * inline/hash branch always resolves, and the fallback emitted {@code Just} where the node emits
   * {@code Nothing} (a self-inflicted phase-2 divergence). Used for both the V1/V2 spend-argument
   * datum and the V3 {@code SpendingScript} scriptInfo datum (the node feeds the same value).
   */
  // Package-private so the forensic phase-2 budget capture (Phase2Validator#maybeCapture) can emit
  // the exact V1/V2 SPEND first argument (the datum) alongside the redeemer + context — the three
  // Data args needed to reproduce the per-builtin budget tally offline against the node oracle.
  static byte[] resolveSpendingDatum(
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      Map<Transaction.Input, UtxoEntry> utxo,
      WitnessSet ws) {
    return resolveSpendingDatum(redeemer, tx, utxo, ws, null);
  }

  static byte[] resolveSpendingDatum(
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      Map<Transaction.Input, UtxoEntry> utxo,
      WitnessSet ws,
      TxContextCache cache) {
    if (redeemer.tag() == WitnessSet.Redeemer.Tag.SPEND && utxo != null) {
      List<Transaction.Input> sorted =
          cache != null ? cache.sortedInputs() : sortedInputs(tx.inputs());
      if (redeemer.index() >= 0 && redeemer.index() < sorted.size()) {
        UtxoEntry e = utxo.get(sorted.get(redeemer.index()));
        Transaction.Output.OutputDatum datum = e == null ? null : e.datum();
        if (datum != null) {
          byte[] inline = datum.inline();
          if (inline != null) {
            return inline;
          }
          byte[] hash = datum.hash();
          if (cache != null) {
            return cache.datumByHash(hash);
          }
          if (hash != null) {
            for (byte[] d : ws.plutusDatums()) {
              if (Arrays.equals(Blake2b.hash256(d), hash)) {
                return d;
              }
            }
          }
        }
      }
    }
    // No datum resolvable from the spent output → Nothing (getBabbageSpendingDatum returns Nothing;
    // no single-witness-datum fallback — that emitted Just where the node emits Nothing).
    return null;
  }

  // ---- Application helpers -------------------------------------------------

  private static UplcAst.Term dataArg(byte[] dataCbor) {
    return new UplcAst.Term.Constant(new UplcAst.Const.DataValue(orUnit(dataCbor)));
  }

  /** Left-to-right application: {@code (((term a) b) c)}. */
  private static UplcAst.Term applyAll(UplcAst.Term term, UplcAst.Term... args) {
    UplcAst.Term acc = term;
    for (UplcAst.Term arg : args) {
      acc = new UplcAst.Term.Apply(acc, arg);
    }
    return acc;
  }
}
