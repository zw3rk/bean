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
package com.zw3rk.bean.ledger.conway.api;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Immutable, owner-neutral projection of the facts a chain index applies from a Conway transaction.
 *
 * <p>This facade deliberately does not mirror the ledger's transaction, certificate, or witness
 * implementation types. It groups the supported boundary into three capabilities:
 *
 * <ul>
 *   <li>the trusted {@link LedgerTransactionProjection.TransactionView}, retaining the exact body,
 *       witness-set, auxiliary-data, and standalone CBOR;
 *   <li>the effects that actually apply, with phase-2-invalid transactions reduced to collateral
 *       consumption and collateral return; and
 *   <li>the exact datum, script, and redeemer artifacts carried by the witness set.
 * </ul>
 *
 * <p>Every mutable result is copied and every result collection is unmodifiable. Decoded
 * provider-owned transactions may implement {@link ProjectableTransaction}; consumers retain only
 * the returned neutral view.
 */
public final class LedgerIndexingProjection {

  private static final Comparator<LedgerTransactionProjection.Asset> ASSET_ORDER =
      (left, right) -> {
        int policy = Arrays.compareUnsigned(left.policyId(), right.policyId());
        return policy != 0 ? policy : Arrays.compareUnsigned(left.assetName(), right.assetName());
      };

  private LedgerIndexingProjection() {}

  /**
   * Project every transaction from a strict four-segment Conway block body.
   *
   * <p>Block order and every original transaction component are preserved. The base projection
   * performs the strict vector/cardinality and complete-CBOR checks before any effects are
   * returned.
   */
  public static List<IndexingView> fromBlockSegments(List<byte[]> bodySegments) {
    return LedgerTransactionProjection.fromBlockSegments(bodySegments).stream()
        .map(LedgerIndexingProjection::projectTrustedConway)
        .toList();
  }

  /**
   * Project transactions from a segregated-witness block body under an explicit owner-neutral body
   * format.
   *
   * <p>The Conway path retains the strict vector checks. The pre-Conway path admits the historical
   * three-segment form and the earlier value/set encodings while preserving exact component bytes.
   */
  public static List<IndexingView> fromBlockSegments(
      List<byte[]> bodySegments, LedgerStateEventProjection.BodyFormat bodyFormat) {
    Objects.requireNonNull(bodyFormat, "bodyFormat");
    if (bodyFormat == LedgerStateEventProjection.BodyFormat.CONWAY) {
      return fromBlockSegments(bodySegments);
    }
    return ConwayBlockBody.decode(bodySegments, true).transactions().stream()
        .map(LedgerIndexingProjection::projectBlockTransaction)
        .toList();
  }

  /**
   * Project one exact standalone Conway transaction envelope.
   *
   * <p>The base projection verifies definite four-element arity, complete input consumption, and
   * the exact component bytes before this facade derives indexing effects.
   */
  public static IndexingView fromStandalone(byte[] standaloneCbor) {
    return projectTrustedConway(LedgerTransactionProjection.fromStandalone(standaloneCbor));
  }

  /**
   * Project one exact Conway or Dijkstra standalone transaction envelope.
   *
   * <p>The owner-neutral transaction projection admits exactly the definite three-element Dijkstra
   * and four-element Conway forms, consumes the complete input, and preserves the exact transaction
   * components. This facade then derives the same declared body, applied effects, and witness
   * artifacts as its Conway-only entry.
   */
  public static IndexingView fromEraNeutralStandalone(byte[] standaloneCbor) {
    return projectTrusted(LedgerTransactionProjection.fromEraNeutralStandalone(standaloneCbor));
  }

  /**
   * Project one transaction from its exact raw block components.
   *
   * <p>Each supplied component must contain exactly one complete CBOR item. All bytes are
   * snapshotted before the strict standalone envelope is assembled, and the returned transaction
   * view retains those exact component encodings. Auxiliary data remains {@code null} when absent.
   */
  public static IndexingView fromComponents(
      byte[] bodyCbor, byte[] witnessSetCbor, boolean phase2Valid, byte[] auxiliaryDataCbor) {
    byte[] body = exactComponent(bodyCbor, "bodyCbor", TxPartGrammar.Part.BODY);
    byte[] witnesses =
        exactComponent(witnessSetCbor, "witnessSetCbor", TxPartGrammar.Part.WITNESS_SET);
    byte[] auxiliary =
        auxiliaryDataCbor == null
            ? null
            : exactComponent(
                auxiliaryDataCbor, "auxiliaryDataCbor", TxPartGrammar.Part.AUXILIARY_DATA);
    CborWriter writer =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeEncoded(witnesses)
            .writeBool(phase2Valid);
    if (auxiliary == null) {
      writer.writeNull();
    } else {
      writer.writeEncoded(auxiliary);
    }
    return fromStandalone(writer.toByteArray());
  }

  /**
   * Project one provider-owned decoded transaction through its owner-neutral adapter.
   *
   * <p>Callers should normally retain the result of {@link ProjectableTransaction#indexingView()}
   * instead. This entry exists so the provider can adapt historical decoded values without exposing
   * their implementation class in the supported signature.
   */
  public static IndexingView fromDecodedTransaction(ProjectableTransaction source) {
    Objects.requireNonNull(source, "source");
    if (source instanceof IndexingView view) {
      return view;
    }
    if (source instanceof ConwayBlockBody.BlockTransaction blockTransaction) {
      return projectBlockTransaction(blockTransaction);
    }
    throw new IllegalArgumentException(
        "unsupported decoded transaction source " + source.getClass().getName());
  }

  private static IndexingView projectBlockTransaction(
      ConwayBlockBody.BlockTransaction blockTransaction) {
    Objects.requireNonNull(blockTransaction, "blockTransaction");
    LedgerTransactionProjection.TransactionView transaction =
        LedgerTransactionProjection.projectBlockTransaction(blockTransaction);
    return projectDecoded(
        transaction,
        blockTransaction.tx(),
        blockTransaction.witnessSet(),
        transaction.components().bodyCbor(),
        blockTransaction.valid(),
        hasExactRawBody(transaction.components().bodyCbor()));
  }

  /**
   * Build the neutral value/effect view for a Byron transaction.
   *
   * <p>Byron has no witness artifacts, metadata, native assets, certificates, or phase-2 failure.
   * The supplied transaction id remains authoritative because Byron has no Conway body encoding
   * from which it could be recomputed.
   */
  public static IndexingView historicalValueOnly(
      byte[] transactionId,
      List<LedgerTransactionProjection.Input> inputs,
      List<LedgerTransactionProjection.Output> outputs) {
    byte[] checkedId = requireHash32(transactionId, "transactionId");
    List<LedgerTransactionProjection.Input> checkedInputs =
        List.copyOf(Objects.requireNonNull(inputs, "inputs"));
    List<LedgerTransactionProjection.Output> checkedOutputs =
        List.copyOf(Objects.requireNonNull(outputs, "outputs"));
    for (int i = 0; i < checkedInputs.size(); i++) {
      LedgerTransactionProjection.Input input =
          Objects.requireNonNull(checkedInputs.get(i), "inputs[" + i + "]");
      requireHash32(input.txId(), "inputs[" + i + "].txId");
      if (input.index() < 0) {
        throw new IllegalArgumentException("inputs[" + i + "].index must be non-negative");
      }
    }
    List<Output> declaredOutputs = new ArrayList<>(checkedOutputs.size());
    for (int i = 0; i < checkedOutputs.size(); i++) {
      LedgerTransactionProjection.Output output =
          Objects.requireNonNull(checkedOutputs.get(i), "outputs[" + i + "]");
      if (!output.value().assets().isEmpty()) {
        throw new IllegalArgumentException("outputs[" + i + "] must be ADA-only");
      }
      declaredOutputs.add(
          new Output(output.address(), output.value(), Optional.empty(), null, Optional.empty()));
    }
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    LedgerTransactionProjection.TransactionView transaction =
        new LedgerTransactionProjection.TransactionView(
            checkedId,
            checkedInputs,
            List.of(),
            checkedOutputs,
            0L,
            true,
            new LedgerTransactionProjection.Components(new byte[0], emptyMap, null),
            new byte[0]);
    DeclaredBody declared = new DeclaredBody(declaredOutputs, Optional.empty(), List.of());
    List<Spend> spends =
        checkedInputs.stream().map(input -> new Spend(input, Optional.empty())).toList();
    List<CreatedOutput> created = new ArrayList<>(declaredOutputs.size());
    for (int i = 0; i < declaredOutputs.size(); i++) {
      created.add(new CreatedOutput(i, declaredOutputs.get(i)));
    }
    return new IndexingView(
        transaction,
        declared,
        new AppliedEffects(spends, created, List.of(), List.of()),
        new WitnessArtifacts(List.of(), List.of(), List.of()),
        BodyFacts.EMPTY);
  }

  /**
   * Project an existing owner-neutral transaction view.
   *
   * <p>The exact standalone envelope is decoded again through the trusted transaction projection,
   * so a caller-constructed view cannot smuggle inconsistent decoded fields past the boundary.
   */
  public static IndexingView fromTransaction(
      LedgerTransactionProjection.TransactionView transaction) {
    Objects.requireNonNull(transaction, "transaction");
    return fromStandalone(transaction.standaloneCbor());
  }

  /**
   * Re-decode an already strictly-checked standalone envelope for the richer {@link Transaction}/
   * {@link WitnessSet} domain objects this facade needs (certs, withdrawals, mint, datums, scripts,
   * redeemers) that {@link LedgerTransactionProjection.TransactionView} does not carry. Used only
   * by {@link #fromEraNeutralStandalone(byte[])}, whose source may genuinely be Conway or Dijkstra,
   * so the era-neutral (version-12) decoder is correct here — see {@link #projectTrustedConway} for
   * the strict Conway-only entries.
   */
  private static IndexingView projectTrusted(
      LedgerTransactionProjection.TransactionView transaction) {
    ConwayTx.DecodedTransaction decoded = ConwayTx.decodeTransaction(transaction.standaloneCbor());
    return projectDecoded(
        transaction,
        decoded.body(),
        decoded.witnessSet(),
        decoded.rawBody(),
        decoded.valid(),
        true);
  }

  /**
   * As {@link #projectTrusted}, but for a transaction known to be Conway (WS82): {@code
   * fromBlockSegments} and {@code fromStandalone} both admit only the strict four-segment/
   * four-element Conway form before reaching here, so re-decoding at the era-neutral (Dijkstra)
   * version — as {@link #projectTrusted} does — would wrongly refuse a body or witness set framed
   * header-first (legal before Dijkstra, WS75/D-ENV-RECD-QUIRK).
   */
  private static IndexingView projectTrustedConway(
      LedgerTransactionProjection.TransactionView transaction) {
    ConwayTx.DecodedTransaction decoded =
        ConwayTx.decodeConwayTransaction(transaction.standaloneCbor());
    return projectDecoded(
        transaction,
        decoded.body(),
        decoded.witnessSet(),
        decoded.rawBody(),
        decoded.valid(),
        true);
  }

  private static IndexingView projectDecoded(
      LedgerTransactionProjection.TransactionView transaction,
      Transaction body,
      WitnessSet witnesses,
      byte[] rawBody,
      boolean phase2Valid,
      boolean hasExactRawBody) {
    WitnessArtifacts artifacts = projectArtifacts(witnesses);
    DeclaredBody declared = declaredBody(body, rawBody, hasExactRawBody);
    List<LedgerStateEventProjection.StakeEvent> stakeEvents =
        phase2Valid ? LedgerStateEventProjection.fromTransaction(body).stake() : List.of();
    AppliedEffects effects =
        phase2Valid
            ? validEffects(body, declared, artifacts.redeemers(), stakeEvents)
            : invalidEffects(body, declared);
    return new IndexingView(
        transaction, declared, effects, artifacts, bodyFacts(body, rawBody, hasExactRawBody));
  }

  private static BodyFacts bodyFacts(
      Transaction transaction, byte[] rawBody, boolean hasExactRawBody) {
    List<LedgerTransactionProjection.Input> collateralInputs =
        transaction.collateral().inputs().stream()
            .map(LedgerIndexingProjection::projectInput)
            .toList();
    List<Withdrawal> withdrawals =
        transaction.withdrawalEntries().stream()
            .map(entry -> new Withdrawal(entry.rewardAccount(), entry.coin()))
            .toList();
    List<String> certificateTypes =
        transaction.certificates().certs().stream()
            .map(certificate -> certificate.getClass().getSimpleName())
            .toList();
    byte[] scriptDataHash = hasExactRawBody ? ConwayTx.scriptDataHash(rawBody) : null;
    return new BodyFacts(
        collateralInputs,
        transaction.collateral().total(),
        transaction.validityInterval().start(),
        transaction.validityInterval().end(),
        transaction.currentTreasuryValue(),
        transaction.donation(),
        transaction.networkId(),
        withdrawals,
        certificateTypes,
        transaction.requiredSigners(),
        transaction.governance().proposals().size(),
        transaction.governance().votes().size(),
        scriptDataHash);
  }

  private static DeclaredBody declaredBody(
      Transaction transaction, byte[] rawBody, boolean hasExactRawBody) {
    // WS80: an output's exactCbor is its original bytes (ConwayTx.originalOutputs), never the
    // normalized view the readers use.
    List<byte[]> rawOutputs = hasExactRawBody ? ConwayTx.originalOutputs(rawBody) : List.of();
    List<Output> outputs = new ArrayList<>(transaction.outputs().size());
    for (int i = 0; i < transaction.outputs().size(); i++) {
      byte[] rawOutput = i < rawOutputs.size() ? rawOutputs.get(i) : null;
      outputs.add(projectOutput(transaction.outputs().get(i), rawOutput));
    }
    Optional<Output> collateralReturn =
        Optional.ofNullable(transaction.collateral().returnOutput())
            .map(
                output ->
                    projectOutput(
                        output,
                        hasExactRawBody ? ConwayTx.originalCollateralReturn(rawBody) : null));
    List<LedgerTransactionProjection.Asset> mint =
        transaction.mint().quantities().entrySet().stream()
            .map(LedgerIndexingProjection::projectAsset)
            .sorted(ASSET_ORDER)
            .toList();
    return new DeclaredBody(outputs, collateralReturn, mint);
  }

  private static AppliedEffects validEffects(
      Transaction transaction,
      DeclaredBody declared,
      List<Redeemer> redeemers,
      List<LedgerStateEventProjection.StakeEvent> stakeEvents) {
    Map<Integer, Redeemer> spendRedeemers = new HashMap<>();
    for (Redeemer redeemer : redeemers) {
      if (redeemer.purpose() == RedeemerPurpose.SPEND && redeemer.cborLength() > 0) {
        spendRedeemers.put(redeemer.index(), redeemer);
      }
    }

    List<Transaction.Input> sortedInputs = ScriptContextBuilder.sortedInputs(transaction.inputs());
    List<Spend> spends = new ArrayList<>(sortedInputs.size());
    for (int i = 0; i < sortedInputs.size(); i++) {
      spends.add(
          new Spend(projectInput(sortedInputs.get(i)), Optional.ofNullable(spendRedeemers.get(i))));
    }

    List<CreatedOutput> outputs = new ArrayList<>(declared.outputs().size());
    for (int i = 0; i < declared.outputs().size(); i++) {
      outputs.add(new CreatedOutput(i, declared.outputs().get(i)));
    }
    return new AppliedEffects(spends, outputs, declared.mint(), stakeChanges(stakeEvents));
  }

  private static AppliedEffects invalidEffects(Transaction transaction, DeclaredBody declared) {
    List<Spend> spends =
        transaction.collateral().inputs().stream()
            .map(input -> new Spend(projectInput(input), Optional.empty()))
            .toList();
    List<CreatedOutput> outputs =
        declared
            .collateralReturn()
            .map(output -> List.of(new CreatedOutput(declared.outputs().size(), output)))
            .orElseGet(List::of);
    return new AppliedEffects(spends, outputs, List.of(), List.of());
  }

  private static WitnessArtifacts projectArtifacts(WitnessSet witnesses) {
    List<Datum> datums =
        witnesses.plutusDatums().stream()
            .map(cbor -> new Datum(Blake2b.hash256(cbor), cbor))
            .toList();
    List<Script> scripts = new ArrayList<>();
    for (WitnessSet.NativeScriptWitness script : witnesses.nativeScripts()) {
      if (script.rawScript() != null) {
        scripts.add(new Script(ScriptLanguage.NATIVE, script.scriptHash(), script.rawScript()));
      }
    }
    addPlutusScripts(scripts, ScriptLanguage.PLUTUS_V1, witnesses.plutusV1Scripts());
    addPlutusScripts(scripts, ScriptLanguage.PLUTUS_V2, witnesses.plutusV2Scripts());
    addPlutusScripts(scripts, ScriptLanguage.PLUTUS_V3, witnesses.plutusV3Scripts());

    List<Redeemer> redeemers =
        witnesses.redeemers().stream().map(LedgerIndexingProjection::projectRedeemer).toList();
    return new WitnessArtifacts(datums, scripts, redeemers);
  }

  private static void addPlutusScripts(
      List<Script> output, ScriptLanguage language, List<WitnessSet.PlutusScript> scripts) {
    for (WitnessSet.PlutusScript script : scripts) {
      output.add(new Script(language, script.scriptHash(), script.cbor()));
    }
  }

  private static Redeemer projectRedeemer(WitnessSet.Redeemer redeemer) {
    byte[] cbor = redeemer.redeemerCbor();
    if (cbor == null || cbor.length == 0) {
      cbor = redeemer.datum();
    }
    return new Redeemer(
        switch (redeemer.tag()) {
          case SPEND -> RedeemerPurpose.SPEND;
          case MINT -> RedeemerPurpose.MINT;
          case CERT -> RedeemerPurpose.CERT;
          case REWARD -> RedeemerPurpose.REWARD;
          case VOTE -> RedeemerPurpose.VOTE;
          case PROPOSE -> RedeemerPurpose.PROPOSE;
          case GUARD -> RedeemerPurpose.GUARD;
        },
        redeemer.index(),
        cbor == null ? new byte[0] : cbor,
        redeemer.exUnitsMem(),
        redeemer.exUnitsSteps());
  }

  private static List<StakeChange> stakeChanges(
      List<LedgerStateEventProjection.StakeEvent> stakeEvents) {
    List<StakeChange> changes = new ArrayList<>();
    for (LedgerStateEventProjection.StakeEvent event : stakeEvents) {
      switch (event) {
        case LedgerStateEventProjection.StakeRegistered registration ->
            changes.add(
                new StakeChange(
                    StakeChangeKind.REGISTER,
                    projectCredential(registration.credential()),
                    Optional.empty()));
        case LedgerStateEventProjection.StakeUnregistered deregistration ->
            changes.add(
                new StakeChange(
                    StakeChangeKind.DEREGISTER,
                    projectCredential(deregistration.credential()),
                    Optional.empty()));
        case LedgerStateEventProjection.StakeDelegated delegation ->
            changes.add(
                new StakeChange(
                    StakeChangeKind.DELEGATE,
                    projectCredential(delegation.credential()),
                    delegation.pool().map(pool -> new Pool(pool.id()))));
      }
    }
    return List.copyOf(changes);
  }

  private static Credential projectCredential(LedgerStateEventProjection.Credential credential) {
    return new Credential(credential.script(), credential.hash());
  }

  private static LedgerTransactionProjection.Input projectInput(Transaction.Input input) {
    return new LedgerTransactionProjection.Input(input.txId(), input.index());
  }

  private static Output projectOutput(Transaction.Output output, byte[] rawOutput) {
    // Read the output normalized (a header-first value record reads definite, WS75); keep
    // rawOutput itself as the exactCbor.
    Script referenceScript = referenceScript(TxPartGrammar.normalizeOutput(rawOutput));
    if (referenceScript == null && output.referenceScript() != null) {
      WitnessSet.PlutusScript decoded = output.referenceScript();
      ScriptLanguage language =
          switch (decoded.language()) {
            case V1 -> ScriptLanguage.PLUTUS_V1;
            case V2 -> ScriptLanguage.PLUTUS_V2;
            case V3 -> ScriptLanguage.PLUTUS_V3;
            // The projection names no PlutusV4 script language; such a reference script keeps
            // its hash only, as the projection served it before V4 was a ledger language.
            case V4 -> null;
          };
      if (language != null) {
        referenceScript = new Script(language, decoded.scriptHash(), decoded.cbor());
      }
    }
    byte[] referenceScriptHash =
        referenceScript == null ? output.referenceScriptHash() : referenceScript.hash();
    return new Output(
        output.address(),
        projectValue(output.value()),
        projectDatum(output.datum()),
        referenceScriptHash,
        Optional.ofNullable(referenceScript),
        rawOutput);
  }

  private static Optional<OutputDatum> projectDatum(Transaction.Output.OutputDatum datum) {
    if (datum == null) {
      return Optional.empty();
    }
    if (datum.hash() != null) {
      return Optional.of(new DatumHash(datum.hash()));
    }
    // One copy: inline() clones on every call and the InlineDatum constructor takes ownership
    // with its own copy, so the decoded bytes must be read exactly once here.
    byte[] inline = datum.inline();
    return Optional.of(new InlineDatum(Blake2b.hash256(inline), inline));
  }

  private static LedgerTransactionProjection.Value projectValue(Transaction.Value value) {
    List<LedgerTransactionProjection.Asset> assets =
        value.multiAsset().quantities().entrySet().stream()
            .map(LedgerIndexingProjection::projectAsset)
            .sorted(ASSET_ORDER)
            .toList();
    return new LedgerTransactionProjection.Value(value.coin(), assets);
  }

  private static LedgerTransactionProjection.Asset projectAsset(
      Map.Entry<AssetId, BigInteger> entry) {
    return new LedgerTransactionProjection.Asset(
        entry.getKey().policyId(), entry.getKey().assetName(), entry.getValue());
  }

  /**
   * Read the exact original script content from a raw output.
   *
   * <p>The decoded ledger output deliberately retains no native reference-script body. The exact
   * raw output is therefore authoritative here: native scripts retain their encoded CBOR item,
   * while Plutus scripts retain the byte-string payload hashed by the ledger.
   */
  private static Script referenceScript(byte[] rawOutput) {
    if (rawOutput == null) {
      return null;
    }
    CborReader reader = new CborReader(MemorySegment.ofArray(rawOutput));
    if (reader.peekMajorType() != 5) {
      return null;
    }
    long count = reader.readMapHeader();
    boolean indefinite = count < 0;
    Script found = null;
    for (long i = 0; indefinite ? !reader.tryReadBreak() : i < count; i++) {
      long key = reader.readUInt();
      byte[] value = reader.readRawItem().toArray(ValueLayout.JAVA_BYTE);
      if (key == 3) {
        found = decodeReferenceScript(value);
      }
    }
    return found;
  }

  private static Script decodeReferenceScript(byte[] encoded) {
    try {
      CborReader outer = new CborReader(MemorySegment.ofArray(encoded));
      CborReader script = new CborReader(outer.readCborInCbor());
      long fields = script.readArrayHeader();
      if (fields != 2) {
        return null;
      }
      int type = Math.toIntExact(script.readUInt());
      ScriptLanguage language = ScriptLanguage.ofTag(type);
      byte[] cbor =
          type == 0
              ? script.readRawItem().toArray(ValueLayout.JAVA_BYTE)
              : CborSegments.bytes(script.readByteString());
      if (script.hasRemaining() || outer.hasRemaining()) {
        return null;
      }
      return new Script(language, scriptHash(type, cbor), cbor);
    } catch (RuntimeException malformed) {
      return null;
    }
  }

  private static byte[] scriptHash(int tag, byte[] cbor) {
    byte[] tagged = new byte[cbor.length + 1];
    tagged[0] = (byte) tag;
    System.arraycopy(cbor, 0, tagged, 1, cbor.length);
    return Blake2b.hash224(tagged);
  }

  private static boolean hasExactRawBody(byte[] rawBody) {
    if (rawBody == null || rawBody.length == 0) {
      return false;
    }
    try {
      // WS75: judged on the normalized body (TxPartGrammar), one item exactly when the verbatim
      // body is one transaction body as the node frames it.
      CborReader reader =
          new CborReader(
              MemorySegment.ofArray(TxPartGrammar.normalize(rawBody, TxPartGrammar.Part.BODY)));
      if (reader.peekMajorType() != 5) {
        return false;
      }
      reader.readRawItem();
      return !reader.hasRemaining();
    } catch (RuntimeException malformedOrUnavailable) {
      return false;
    }
  }

  private static byte[] exactComponent(byte[] cbor, String name, TxPartGrammar.Part part) {
    byte[] snapshot = Objects.requireNonNull(cbor, name).clone();
    // WS75: one transaction part as the node frames it — the normalized bytes are one item then.
    CborReader reader =
        new CborReader(MemorySegment.ofArray(TxPartGrammar.normalize(snapshot, part)));
    reader.readRawItem();
    if (reader.hasRemaining()) {
      throw new IllegalArgumentException(name + " has trailing bytes");
    }
    return snapshot;
  }

  private static byte[] requireHash32(byte[] value, String label) {
    byte[] snapshot = Objects.requireNonNull(value, label).clone();
    if (snapshot.length != 32) {
      throw new IllegalArgumentException(label + " must be 32 bytes, got " + snapshot.length);
    }
    return snapshot;
  }

  /**
   * Provider-owned decoded values implement this interface so consumers can immediately retain an
   * immutable owner-neutral view.
   */
  public interface ProjectableTransaction {

    /** The immutable owner-neutral indexing view. */
    IndexingView indexingView();
  }

  /**
   * One trusted transaction, its declared body, applied effects, and retained witness artifacts.
   */
  public record IndexingView(
      LedgerTransactionProjection.TransactionView transaction,
      DeclaredBody declared,
      AppliedEffects effects,
      WitnessArtifacts artifacts,
      BodyFacts bodyFacts)
      implements ProjectableTransaction {

    public IndexingView {
      Objects.requireNonNull(transaction, "transaction");
      Objects.requireNonNull(declared, "declared");
      Objects.requireNonNull(effects, "effects");
      Objects.requireNonNull(artifacts, "artifacts");
      Objects.requireNonNull(bodyFacts, "bodyFacts");
    }

    /** This value is already the immutable projection. */
    @Override
    public IndexingView indexingView() {
      return this;
    }
  }

  /** Additional body facts used by explorer and operational projections. */
  public record BodyFacts(
      List<LedgerTransactionProjection.Input> collateralInputs,
      long totalCollateral,
      OptionalLong validityStart,
      OptionalLong validityEnd,
      long currentTreasuryValue,
      long donation,
      int networkId,
      List<Withdrawal> withdrawals,
      List<String> certificateTypes,
      List<byte[]> requiredSigners,
      int governanceProposalCount,
      int governanceVoterCount,
      byte[] scriptDataHash) {

    public static final BodyFacts EMPTY =
        new BodyFacts(
            List.of(),
            0,
            OptionalLong.empty(),
            OptionalLong.empty(),
            -1,
            0,
            -1,
            List.of(),
            List.of(),
            List.of(),
            0,
            0,
            null);

    public BodyFacts {
      collateralInputs = List.copyOf(Objects.requireNonNull(collateralInputs, "collateralInputs"));
      Objects.requireNonNull(validityStart, "validityStart");
      Objects.requireNonNull(validityEnd, "validityEnd");
      withdrawals = List.copyOf(Objects.requireNonNull(withdrawals, "withdrawals"));
      certificateTypes = List.copyOf(Objects.requireNonNull(certificateTypes, "certificateTypes"));
      requiredSigners =
          Objects.requireNonNull(requiredSigners, "requiredSigners").stream()
              .map(byte[]::clone)
              .toList();
      scriptDataHash = scriptDataHash == null ? null : scriptDataHash.clone();
    }

    @Override
    public List<byte[]> requiredSigners() {
      return requiredSigners.stream().map(byte[]::clone).toList();
    }

    @Override
    public byte[] scriptDataHash() {
      return scriptDataHash == null ? null : scriptDataHash.clone();
    }
  }

  /** One reward-account withdrawal. */
  public record Withdrawal(byte[] rewardAccount, long coin) {

    public Withdrawal {
      rewardAccount = Objects.requireNonNull(rewardAccount, "rewardAccount").clone();
    }

    @Override
    public byte[] rewardAccount() {
      return rewardAccount.clone();
    }
  }

  /**
   * Values declared by the transaction body, independently of whether phase-2 makes them apply.
   *
   * <p>Ordinary outputs preserve body order. The collateral return is separate because it applies
   * only to a phase-2-invalid transaction, while declared mint remains visible even though invalid
   * transactions apply no mint.
   */
  public record DeclaredBody(
      List<Output> outputs,
      Optional<Output> collateralReturn,
      List<LedgerTransactionProjection.Asset> mint) {

    public DeclaredBody {
      outputs = List.copyOf(Objects.requireNonNull(outputs, "outputs"));
      collateralReturn = collateralReturn == null ? Optional.empty() : collateralReturn;
      mint = List.copyOf(Objects.requireNonNull(mint, "mint"));
    }
  }

  /** Effects that actually apply after respecting the transaction's phase-2 validity. */
  public record AppliedEffects(
      List<Spend> spends,
      List<CreatedOutput> createdOutputs,
      List<LedgerTransactionProjection.Asset> mint,
      List<StakeChange> stakeChanges) {

    public AppliedEffects {
      spends = List.copyOf(Objects.requireNonNull(spends, "spends"));
      createdOutputs = List.copyOf(Objects.requireNonNull(createdOutputs, "createdOutputs"));
      mint = List.copyOf(Objects.requireNonNull(mint, "mint"));
      stakeChanges = List.copyOf(Objects.requireNonNull(stakeChanges, "stakeChanges"));
    }
  }

  /** Exact witness artifacts, retained even when phase-2 validity is false. */
  public record WitnessArtifacts(
      List<Datum> datums, List<Script> scripts, List<Redeemer> redeemers) {

    public WitnessArtifacts {
      datums = List.copyOf(Objects.requireNonNull(datums, "datums"));
      scripts = List.copyOf(Objects.requireNonNull(scripts, "scripts"));
      redeemers = List.copyOf(Objects.requireNonNull(redeemers, "redeemers"));
    }
  }

  /** One consumed output reference and its canonical spend redeemer, when present. */
  public record Spend(LedgerTransactionProjection.Input input, Optional<Redeemer> redeemer) {

    public Spend {
      Objects.requireNonNull(input, "input");
      redeemer = redeemer == null ? Optional.empty() : redeemer;
    }
  }

  /** One created output with its ledger output index. */
  public record CreatedOutput(long index, Output output) {

    public CreatedOutput {
      if (index < 0) {
        throw new IllegalArgumentException("output index must be non-negative");
      }
      Objects.requireNonNull(output, "output");
    }
  }

  /** An output's complete value, indexable facts, and exact source CBOR when available. */
  public record Output(
      byte[] address,
      LedgerTransactionProjection.Value value,
      Optional<OutputDatum> datum,
      byte[] referenceScriptHash,
      Optional<Script> referenceScript,
      byte[] exactCbor) {

    public Output {
      address = Objects.requireNonNull(address, "address").clone();
      Objects.requireNonNull(value, "value");
      datum = datum == null ? Optional.empty() : datum;
      referenceScriptHash = referenceScriptHash == null ? null : referenceScriptHash.clone();
      referenceScript = referenceScript == null ? Optional.empty() : referenceScript;
      exactCbor = exactCbor == null ? null : exactCbor.clone();
    }

    /** Compatibility constructor for semantic-only historical outputs. */
    public Output(
        byte[] address,
        LedgerTransactionProjection.Value value,
        Optional<OutputDatum> datum,
        byte[] referenceScriptHash,
        Optional<Script> referenceScript) {
      this(address, value, datum, referenceScriptHash, referenceScript, null);
    }

    @Override
    public byte[] address() {
      return address.clone();
    }

    @Override
    public byte[] referenceScriptHash() {
      return referenceScriptHash == null ? null : referenceScriptHash.clone();
    }

    /** Exact original TxOut CBOR, or {@code null} for a semantic-only historical projection. */
    @Override
    public byte[] exactCbor() {
      return exactCbor == null ? null : exactCbor.clone();
    }
  }

  /** An output datum, either a hash reference or exact inline Plutus-data CBOR. */
  public sealed interface OutputDatum permits DatumHash, InlineDatum {

    /** The datum hash used by the output. */
    byte[] hash();
  }

  /** A datum-hash output. */
  public record DatumHash(byte[] hash) implements OutputDatum {

    public DatumHash {
      hash = Objects.requireNonNull(hash, "hash").clone();
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }
  }

  /** An inline datum and its hash over the exact inner Plutus-data CBOR. */
  public record InlineDatum(byte[] hash, byte[] cbor) implements OutputDatum {

    public InlineDatum {
      hash = Objects.requireNonNull(hash, "hash").clone();
      cbor = Objects.requireNonNull(cbor, "cbor").clone();
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }

    @Override
    public byte[] cbor() {
      return cbor.clone();
    }

    /**
     * The exact inline datum CBOR length, without copying.
     *
     * <p>Prefer this (or {@link #cborSegment()}) over {@link #cbor()} when only the size is
     * needed: {@code cbor()} defensively copies on every call.
     */
    public int cborLength() {
      return cbor.length;
    }

    /**
     * A zero-copy read-only view of the exact inline datum CBOR.
     *
     * <p>Unlike {@link #cbor()}, which defensively copies on every call, this shares the bytes:
     * downstream indexers should read through it instead of copying per output. The segment is
     * read-only, so the datum stays immutable.
     */
    public MemorySegment cborSegment() {
      return MemorySegment.ofArray(cbor).asReadOnly();
    }

    /**
     * Copies the exact inline datum CBOR into {@code dst} at {@code off}, without the
     * intermediate copy {@link #cbor()} allocates.
     */
    public void copyCborTo(byte[] dst, int off) {
      Objects.requireNonNull(dst, "dst");
      System.arraycopy(cbor, 0, dst, off, cbor.length);
    }
  }

  /** A witness datum and its hash over the exact Plutus-data CBOR. */
  public record Datum(byte[] hash, byte[] cbor) {

    public Datum {
      hash = Objects.requireNonNull(hash, "hash").clone();
      cbor = Objects.requireNonNull(cbor, "cbor").clone();
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }

    @Override
    public byte[] cbor() {
      return cbor.clone();
    }
  }

  /** The stable script-language tags used by Cardano script hashes. */
  public enum ScriptLanguage {
    NATIVE(0),
    PLUTUS_V1(1),
    PLUTUS_V2(2),
    PLUTUS_V3(3);

    private final int tag;

    ScriptLanguage(int tag) {
      this.tag = tag;
    }

    /** The byte tag prepended when hashing this script language. */
    public int tag() {
      return tag;
    }

    private static ScriptLanguage ofTag(int tag) {
      return switch (tag) {
        case 0 -> NATIVE;
        case 1 -> PLUTUS_V1;
        case 2 -> PLUTUS_V2;
        case 3 -> PLUTUS_V3;
        default -> throw new IllegalArgumentException("unknown script language tag " + tag);
      };
    }
  }

  /** One exact native or Plutus script and its ledger script hash. */
  public record Script(ScriptLanguage language, byte[] hash, byte[] cbor) {

    public Script {
      Objects.requireNonNull(language, "language");
      hash = Objects.requireNonNull(hash, "hash").clone();
      cbor = Objects.requireNonNull(cbor, "cbor").clone();
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }

    @Override
    public byte[] cbor() {
      return cbor.clone();
    }
  }

  /** Stable redeemer purposes in their wire order: the six Conway tags, then Dijkstra's tag 6. */
  public enum RedeemerPurpose {
    SPEND,
    MINT,
    CERT,
    REWARD,
    VOTE,
    PROPOSE,
    /** Dijkstra guarding redeemer, wire tag 6 ({@code WitnessSet.Redeemer.Tag.GUARD}). */
    GUARD
  }

  /** One exact redeemer payload and execution-unit budget. */
  public record Redeemer(RedeemerPurpose purpose, int index, byte[] cbor, long memory, long steps) {

    public Redeemer {
      Objects.requireNonNull(purpose, "purpose");
      if (index < 0) {
        throw new IllegalArgumentException("redeemer index must be non-negative");
      }
      cbor = Objects.requireNonNull(cbor, "cbor").clone();
      if (memory < 0 || steps < 0) {
        throw new IllegalArgumentException("redeemer execution units must be non-negative");
      }
    }

    @Override
    public byte[] cbor() {
      return cbor.clone();
    }

    /**
     * The exact redeemer payload length, without the copy {@link #cbor()} allocates.
     */
    public int cborLength() {
      return cbor.length;
    }
  }

  /** A key- or script-based staking credential. */
  public record Credential(boolean script, byte[] hash) {

    public Credential {
      hash = Objects.requireNonNull(hash, "hash").clone();
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }
  }

  /** A stake pool identifier. */
  public record Pool(byte[] id) {

    public Pool {
      id = Objects.requireNonNull(id, "id").clone();
    }

    @Override
    public byte[] id() {
      return id.clone();
    }
  }

  /** The stake-account changes needed by an account-history index. */
  public enum StakeChangeKind {
    REGISTER,
    DEREGISTER,
    DELEGATE
  }

  /** One ordered stake-account change; vote-only delegation has no pool. */
  public record StakeChange(StakeChangeKind kind, Credential credential, Optional<Pool> pool) {

    public StakeChange {
      Objects.requireNonNull(kind, "kind");
      Objects.requireNonNull(credential, "credential");
      pool = pool == null ? Optional.empty() : pool;
      if (kind != StakeChangeKind.DELEGATE && pool.isPresent()) {
        throw new IllegalArgumentException("only delegation may carry a pool");
      }
    }
  }
}
