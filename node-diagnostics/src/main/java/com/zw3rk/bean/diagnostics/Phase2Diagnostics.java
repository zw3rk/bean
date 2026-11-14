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
package com.zw3rk.bean.diagnostics;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.TPraosHeader;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.diagnostics.internal.BoundedFileReader;
import com.zw3rk.bean.diagnostics.phase2.EpochCostModelTable;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
import com.zw3rk.bean.ledger.conway.ScriptDataBuilderBridge;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxInputPlan;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

/**
 * Stable, JDK-only phase-2 diagnostic operations for offline RCA tools.
 *
 * <p>Network selection, epoch lookup, file handling, and enforcement policy belong to the calling
 * application. This facade accepts the already-selected script bytes, data arguments, and deployed
 * cost vector, then delegates to the same ledger/UPLC implementation used by the node.
 */
public final class Phase2Diagnostics {

  private static final int MAX_CHUNK_INDEX = 10_000_000;
  private static final int MAX_CHUNKS_PER_REQUEST = 100_000;
  private static final long MAX_CHUNK_SIZE = 1024L * 1024L * 1024L;
  private static final long MAX_TRANSACTION_COUNT = 1_000_000_000L;
  private static final int MAX_CAPTURE_IDS = 1_000_000;
  private static final int MAX_PROTOCOL_MAJOR = 65_535;
  private static final int MAX_ARTIFACTS = 1_000_000;
  private static final int CONWAY_ARM = 7;

  private Phase2Diagnostics() {}

  /** The on-chain Plutus language represented by a deployed cost vector. */
  public enum Language {
    PLUTUS_V1(0),
    PLUTUS_V2(1),
    PLUTUS_V3(2);

    private final int id;

    Language(int id) {
      this.id = id;
    }

    int id() {
      return id;
    }
  }

  /** The V1/V2 semantics template selected by the enacted protocol version. */
  public enum Semantics {
    A,
    B,
    D
  }

  /** An immutable deployed cost vector. */
  public record CostVector(Language language, long[] coefficients) {

    public CostVector {
      Objects.requireNonNull(language, "language");
      Objects.requireNonNull(coefficients, "coefficients");
      if (coefficients.length == 0) {
        throw new IllegalArgumentException("cost vector must not be empty");
      }
      coefficients = coefficients.clone();
    }

    @Override
    public long[] coefficients() {
      return coefficients.clone();
    }

    /** Parse the comma- or whitespace-separated form accepted by the RCA command line. */
    public static CostVector parse(Language language, String encoded) {
      Objects.requireNonNull(encoded, "encoded");
      String normalized = encoded.trim().replaceAll("[\\[\\]]", "").trim();
      if (normalized.isEmpty()) {
        throw new IllegalArgumentException("cost vector must not be empty");
      }
      String[] tokens = normalized.split("[,\\s]+");
      long[] coefficients = new long[tokens.length];
      for (int i = 0; i < tokens.length; i++) {
        coefficients[i] = Long.parseLong(tokens[i]);
      }
      return new CostVector(language, coefficients);
    }
  }

  /** An immutable, deeply copied sequence of encoded Plutus {@code Data} arguments. */
  public record DataArguments(List<byte[]> values) {

    public DataArguments {
      Objects.requireNonNull(values, "values");
      List<byte[]> copy = new ArrayList<>(values.size());
      for (byte[] value : values) {
        copy.add(Objects.requireNonNull(value, "argument").clone());
      }
      values = List.copyOf(copy);
    }

    @Override
    public List<byte[]> values() {
      List<byte[]> copy = new ArrayList<>(values.size());
      for (byte[] value : values) {
        copy.add(value.clone());
      }
      return List.copyOf(copy);
    }
  }

  /** The exact copied cost vectors selected for one network slot. */
  public record ExactCostModels(String network, long slot, List<CostVector> vectors) {

    public ExactCostModels {
      Objects.requireNonNull(network, "network");
      Objects.requireNonNull(vectors, "vectors");
      if (slot < 0) {
        throw new IllegalArgumentException("slot must be non-negative");
      }
      vectors = List.copyOf(vectors);
    }
  }

  /**
   * Bounded inputs for locating and reproducing one transaction from immutable chunks.
   *
   * <p>{@code network} may be {@code null} to preserve the legacy RCA tool's default of expressing
   * validity intervals in raw slots. Supplying a network enables that network's slot-to-POSIX
   * conversion.
   */
  public record RcaRequest(
      Path immutableDb,
      byte[] targetTransactionId,
      int firstChunk,
      int lastChunk,
      long maxChunkBytes,
      long maxTransactions,
      String network,
      OptionalInt protocolMajorOverride) {

    public RcaRequest {
      Objects.requireNonNull(immutableDb, "immutableDb");
      targetTransactionId = exactCopy(targetTransactionId, 32, "targetTransactionId");
      requireScanBounds(firstChunk, lastChunk, maxChunkBytes, maxTransactions);
      network = network == null ? null : normalizeNetwork(network);
      Objects.requireNonNull(protocolMajorOverride, "protocolMajorOverride");
      if (protocolMajorOverride.isPresent()
          && (protocolMajorOverride.getAsInt() < 0
              || protocolMajorOverride.getAsInt() > MAX_PROTOCOL_MAJOR)) {
        throw new IllegalArgumentException(
            "protocolMajorOverride must be in [0," + MAX_PROTOCOL_MAJOR + "]");
      }
    }

    /** Source-compatible request using the block header's protocol major version. */
    public RcaRequest(
        Path immutableDb,
        byte[] targetTransactionId,
        int firstChunk,
        int lastChunk,
        long maxChunkBytes,
        long maxTransactions,
        String network) {
      this(
          immutableDb,
          targetTransactionId,
          firstChunk,
          lastChunk,
          maxChunkBytes,
          maxTransactions,
          network,
          OptionalInt.empty());
    }

    @Override
    public byte[] targetTransactionId() {
      return targetTransactionId.clone();
    }
  }

  /** One captured transaction, identified by its exact lowercase transaction-id hex. */
  public record TransactionArtifact(String transactionId, byte[] bytes) {
    public TransactionArtifact {
      transactionId = requireTransactionId(transactionId);
      bytes = nonEmptyCopy(bytes, "bytes");
      if (!transactionId.equals(transactionIdOfArtifact(bytes))) {
        throw new IllegalArgumentException(
            "transactionId does not match the artifact's exact transaction body");
      }
    }

    @Override
    public byte[] bytes() {
      return bytes.clone();
    }
  }

  /** One filesystem-safe, deeply copied binary artifact. */
  public record NamedArtifact(String name, byte[] bytes) {
    public NamedArtifact {
      Objects.requireNonNull(name, "name");
      if (!name.matches("[a-z0-9][a-z0-9._-]{0,255}")) {
        throw new IllegalArgumentException("artifact name is not a safe lowercase filename");
      }
      bytes = nonEmptyCopy(bytes, "bytes");
    }

    @Override
    public byte[] bytes() {
      return bytes.clone();
    }
  }

  /**
   * Defensive byte artifacts and the byte-for-byte legacy analysis text needed to reproduce an RCA
   * directory without importing ledger implementation types.
   */
  public record RcaArtifacts(
      byte[] targetTransaction,
      List<TransactionArtifact> producers,
      List<NamedArtifact> scripts,
      String analysis) {
    public RcaArtifacts {
      Objects.requireNonNull(targetTransaction, "targetTransaction");
      targetTransaction = targetTransaction.clone();
      producers = boundedCopy(producers, "producers");
      scripts = boundedCopy(scripts, "scripts");
      Set<String> producerIds = new LinkedHashSet<>();
      for (TransactionArtifact producer : producers) {
        if (!producerIds.add(producer.transactionId())) {
          throw new IllegalArgumentException("producer transaction ids must be unique");
        }
      }
      Set<String> scriptNames = new LinkedHashSet<>();
      for (NamedArtifact script : scripts) {
        if (!scriptNames.add(script.name())) {
          throw new IllegalArgumentException("named artifact filenames must be unique");
        }
      }
      Objects.requireNonNull(analysis, "analysis");
    }

    /** Source-compatible artifact set for callers that do not retain the legacy report text. */
    public RcaArtifacts(
        byte[] targetTransaction,
        List<TransactionArtifact> producers,
        List<NamedArtifact> scripts) {
      this(targetTransaction, producers, scripts, "");
    }

    @Override
    public byte[] targetTransaction() {
      return targetTransaction.clone();
    }

    private static RcaArtifacts empty(String analysis) {
      return new RcaArtifacts(new byte[0], List.of(), List.of(), analysis);
    }
  }

  /** Bounded inputs for capturing an arbitrary, duplicate-free transaction-id set. */
  public record CaptureRequest(
      Path immutableDb,
      List<byte[]> transactionIds,
      int firstChunk,
      int lastChunk,
      long maxChunkBytes,
      long maxTransactions) {
    public CaptureRequest {
      Objects.requireNonNull(immutableDb, "immutableDb");
      Objects.requireNonNull(transactionIds, "transactionIds");
      if (transactionIds.isEmpty() || transactionIds.size() > MAX_CAPTURE_IDS) {
        throw new IllegalArgumentException(
            "transactionIds cardinality must be in [1," + MAX_CAPTURE_IDS + "]");
      }
      List<byte[]> copied = new ArrayList<>(transactionIds.size());
      Set<String> unique = new LinkedHashSet<>();
      HexFormat hex = HexFormat.of();
      for (byte[] transactionId : transactionIds) {
        byte[] id = exactCopy(transactionId, 32, "transactionId");
        if (!unique.add(hex.formatHex(id))) {
          throw new IllegalArgumentException("transactionIds must not contain duplicates");
        }
        copied.add(id);
      }
      transactionIds = List.copyOf(copied);
      requireScanBounds(firstChunk, lastChunk, maxChunkBytes, maxTransactions);
    }

    @Override
    public List<byte[]> transactionIds() {
      List<byte[]> copied = new ArrayList<>(transactionIds.size());
      for (byte[] transactionId : transactionIds) {
        copied.add(transactionId.clone());
      }
      return List.copyOf(copied);
    }
  }

  /** Ordered outcome of one bounded transaction-capture scan. */
  public record CaptureReport(
      long transactionsScanned,
      List<TransactionArtifact> captured,
      List<String> missingTransactionIds) {
    public CaptureReport {
      if (transactionsScanned < 0) {
        throw new IllegalArgumentException("transactionsScanned must be non-negative");
      }
      Objects.requireNonNull(captured, "captured");
      Objects.requireNonNull(missingTransactionIds, "missingTransactionIds");
      if (captured.size() > MAX_CAPTURE_IDS
          || missingTransactionIds.size() > MAX_CAPTURE_IDS - captured.size()) {
        throw new IllegalArgumentException(
            "captured and missing transaction ids exceed " + MAX_CAPTURE_IDS + " entries");
      }
      captured = boundedCopy(captured, "captured");
      if (transactionsScanned < captured.size()) {
        throw new IllegalArgumentException(
            "transactionsScanned must cover every captured transaction");
      }
      Set<String> capturedIds = new LinkedHashSet<>();
      for (TransactionArtifact artifact : captured) {
        if (!capturedIds.add(artifact.transactionId())) {
          throw new IllegalArgumentException("captured transaction ids must be unique");
        }
      }
      Set<String> missingIds = new LinkedHashSet<>();
      List<String> validatedMissing = new ArrayList<>(missingTransactionIds.size());
      for (String missing : missingTransactionIds) {
        String id = requireTransactionId(missing);
        if (!missingIds.add(id)) {
          throw new IllegalArgumentException("missing transaction ids must be unique");
        }
        if (capturedIds.contains(id)) {
          throw new IllegalArgumentException(
              "captured and missing transaction ids must be disjoint");
        }
        validatedMissing.add(id);
      }
      missingTransactionIds = List.copyOf(validatedMissing);
    }
  }

  /** JDK-only result of an immutable-store phase-2 root-cause analysis. */
  public record RcaReport(
      boolean found,
      boolean complete,
      int targetChunk,
      long slot,
      int protocolMajor,
      String targetTransactionId,
      long transactionsScanned,
      int producerTransactionsFound,
      List<String> missingProducerTransactionIds,
      String analysis,
      RcaArtifacts artifacts) {

    public RcaReport {
      if (targetChunk < -1 || slot < -1 || protocolMajor < -1 || transactionsScanned < 0) {
        throw new IllegalArgumentException("invalid negative RCA result field");
      }
      if (producerTransactionsFound < 0) {
        throw new IllegalArgumentException("producerTransactionsFound must be non-negative");
      }
      if (producerTransactionsFound > transactionsScanned) {
        throw new IllegalArgumentException(
            "producerTransactionsFound cannot exceed transactionsScanned");
      }
      targetTransactionId = requireTransactionId(targetTransactionId);
      Objects.requireNonNull(missingProducerTransactionIds, "missingProducerTransactionIds");
      Objects.requireNonNull(artifacts, "artifacts");
      int retainedProducerCount = artifacts.producers().size();
      if (missingProducerTransactionIds.size() > MAX_ARTIFACTS) {
        throw new IllegalArgumentException(
            "missingProducerTransactionIds exceeds " + MAX_ARTIFACTS + " entries");
      }
      if (retainedProducerCount > MAX_ARTIFACTS - missingProducerTransactionIds.size()) {
        throw new IllegalArgumentException(
            "retained and missing producer artifacts exceed " + MAX_ARTIFACTS + " entries");
      }
      Set<String> missingIds = new LinkedHashSet<>();
      List<String> validatedMissing = new ArrayList<>(missingProducerTransactionIds.size());
      for (String missing : missingProducerTransactionIds) {
        String id = requireTransactionId(missing);
        if (!missingIds.add(id)) {
          throw new IllegalArgumentException("missing producer transaction ids must be unique");
        }
        validatedMissing.add(id);
      }
      missingProducerTransactionIds = List.copyOf(validatedMissing);
      Objects.requireNonNull(analysis, "analysis");
      if (!analysis.equals(artifacts.analysis())) {
        throw new IllegalArgumentException("RCA report and artifact analysis must be identical");
      }
      if (complete && !found) {
        throw new IllegalArgumentException("a complete RCA report must have found the target");
      }
      if (complete && !missingProducerTransactionIds.isEmpty()) {
        throw new IllegalArgumentException("a complete RCA report cannot have missing producers");
      }
      if (!found && producerTransactionsFound != 0) {
        throw new IllegalArgumentException("an absent target cannot have producer transactions");
      }
      if (artifacts.targetTransaction().length != 0 && !found) {
        throw new IllegalArgumentException("target artifacts require a found target");
      }
      if (artifacts.targetTransaction().length != 0
          && !targetTransactionId.equals(transactionIdOfArtifact(artifacts.targetTransaction()))) {
        throw new IllegalArgumentException(
            "targetTransactionId does not match the retained target transaction");
      }
      for (TransactionArtifact producer : artifacts.producers()) {
        if (missingIds.contains(producer.transactionId())) {
          throw new IllegalArgumentException(
              "retained and missing producer transaction ids must be disjoint");
        }
      }
      if ((artifacts.targetTransaction().length != 0 || retainedProducerCount != 0)
          && producerTransactionsFound != retainedProducerCount) {
        throw new IllegalArgumentException(
            "producerTransactionsFound must match retained producer artifacts");
      }
    }

    /** Source-compatible report without byte artifacts. */
    public RcaReport(
        boolean found,
        boolean complete,
        int targetChunk,
        long slot,
        int protocolMajor,
        String targetTransactionId,
        long transactionsScanned,
        int producerTransactionsFound,
        List<String> missingProducerTransactionIds,
        String analysis) {
      this(
          found,
          complete,
          targetChunk,
          slot,
          protocolMajor,
          targetTransactionId,
          transactionsScanned,
          producerTransactionsFound,
          missingProducerTransactionIds,
          analysis,
          RcaArtifacts.empty(analysis));
    }

    /** Total output entries supplied by the retained producer transactions. */
    public long producerOutputsResolved() {
      long outputs = 0;
      for (TransactionArtifact producer : artifacts.producers()) {
        outputs =
            Math.addExact(
                outputs, ConwayTx.decodeTransaction(producer.bytes()).body().outputs().size());
      }
      return outputs;
    }
  }

  /** Whether this distribution carries an exact historical table for {@code network}. */
  public static boolean hasExactCostModels(String network) {
    if (network == null) {
      return false;
    }
    return EpochCostModelTable.isVendored(normalizeNetwork(network));
  }

  /**
   * Select the exact historical cost vectors active at {@code slot}, or empty when the network has
   * no vendored table.
   */
  public static Optional<ExactCostModels> exactCostModels(String network, long slot) {
    Objects.requireNonNull(network, "network");
    if (slot < 0) {
      throw new IllegalArgumentException("slot must be non-negative");
    }
    String normalized = normalizeNetwork(network);
    EpochCostModelTable table = EpochCostModelTable.forNetwork(normalized);
    if (table == null) {
      return Optional.empty();
    }
    CostModels selected = table.forSlot(slot).costModels();
    List<CostVector> vectors = new ArrayList<>(3);
    addVector(selected, CostModels.PLUTUS_V1, Language.PLUTUS_V1, vectors);
    addVector(selected, CostModels.PLUTUS_V2, Language.PLUTUS_V2, vectors);
    addVector(selected, CostModels.PLUTUS_V3, Language.PLUTUS_V3, vectors);
    return Optional.of(new ExactCostModels(normalized, slot, vectors));
  }

  /** Build a V1/V2 minting {@code ScriptContext} from an encoded TxInfo and policy id. */
  public static byte[] mintingContextV1V2(byte[] txInfo, byte[] policyId) {
    Objects.requireNonNull(txInfo, "txInfo");
    Objects.requireNonNull(policyId, "policyId");
    byte[] purpose = ScriptDataBuilderBridge.mintPurpose(policyId.clone());
    return ScriptDataBuilderBridge.scriptContextV1V2(txInfo.clone(), purpose);
  }

  /** Evaluate a V2 mint/certificate script with {@code (redeemer, context)} arguments. */
  public static String evaluateV2(byte[] scriptFlat, byte[] redeemerData, byte[] scriptContext) {
    return ScriptDataBuilderBridge.evalV2TwoArg(
        copy(scriptFlat, "scriptFlat"),
        copy(redeemerData, "redeemerData"),
        copy(scriptContext, "scriptContext"));
  }

  /** Evaluate a V1/V2 spending script with {@code (datum, redeemer, context)} arguments. */
  public static String evaluateV1V2Spend(
      byte[] scriptFlat, byte[] datum, byte[] redeemerData, byte[] scriptContext) {
    return ScriptDataBuilderBridge.evalV2ThreeArg(
        copy(scriptFlat, "scriptFlat"),
        copy(datum, "datum"),
        copy(redeemerData, "redeemerData"),
        copy(scriptContext, "scriptContext"));
  }

  /** Evaluate a one-argument V3 script under the implementation's default cost model. */
  public static String evaluateV3(byte[] scriptFlat, byte[] scriptContext) {
    return ScriptDataBuilderBridge.evalV3OneArg(
        copy(scriptFlat, "scriptFlat"), copy(scriptContext, "scriptContext"));
  }

  /**
   * Evaluate a one-argument V3 script under an explicitly selected deployed cost vector, with the
   * template and semantics variant the enacted {@code protocolMajor} selects (C before van Rossem,
   * E from it on).
   */
  public static String evaluateV3(
      byte[] scriptFlat, byte[] scriptContext, CostVector costVector, int protocolMajor) {
    Objects.requireNonNull(costVector, "costVector");
    requireLanguage(costVector, Language.PLUTUS_V3);
    return ScriptDataBuilderBridge.evalV3OneArgDeployed(
        copy(scriptFlat, "scriptFlat"),
        copy(scriptContext, "scriptContext"),
        costVector.coefficients(),
        protocolMajor);
  }

  /**
   * Evaluate a V1/V2 script under an explicitly selected deployed cost vector and semantics
   * template.
   */
  public static String evaluateV1V2(
      byte[] scriptFlat, CostVector costVector, Semantics semantics, DataArguments arguments) {
    Objects.requireNonNull(costVector, "costVector");
    Objects.requireNonNull(semantics, "semantics");
    Objects.requireNonNull(arguments, "arguments");
    if (costVector.language() == Language.PLUTUS_V3) {
      throw new IllegalArgumentException("V1/V2 evaluation does not accept a PlutusV3 cost vector");
    }
    return ScriptDataBuilderBridge.evalV1V2Deployed(
        copy(scriptFlat, "scriptFlat"),
        costVector.language().id(),
        costVector.coefficients(),
        "VARIANT_" + semantics.name(),
        arguments.values());
  }

  /**
   * Reproduce the from-genesis soak's phase-2 verdict for one captured transaction.
   *
   * <p>The target and producer values are assembled transaction CBOR. The returned immutable report
   * includes every built context, the bean/chain verdict comparison, failed redeemers, and errors.
   */
  public static String evaluateTransaction(
      byte[] targetTransaction,
      List<byte[]> producerTransactions,
      String network,
      long slot,
      int protocolMajor) {
    Objects.requireNonNull(targetTransaction, "targetTransaction");
    Objects.requireNonNull(producerTransactions, "producerTransactions");
    Objects.requireNonNull(network, "network");
    if (slot < 0) {
      throw new IllegalArgumentException("slot must be non-negative");
    }
    if (protocolMajor < 0) {
      throw new IllegalArgumentException("protocolMajor must be non-negative");
    }

    Map<Transaction.Input, UtxoEntry> utxo = new java.util.HashMap<>();
    for (byte[] producerBytes : producerTransactions) {
      ConwayTx.DecodedTransaction producer =
          ConwayTx.decodeTransaction(copy(producerBytes, "producerTransaction"));
      List<Transaction.Output> outputs = producer.body().outputs();
      for (int i = 0; i < outputs.size(); i++) {
        utxo.put(
            new Transaction.Input(producer.body().txId(), i),
            LedgerValidator.entryOf(outputs.get(i)));
      }
    }

    ConwayTx.DecodedTransaction target = ConwayTx.decodeTransaction(targetTransaction.clone());
    Transaction tx = target.body();
    WitnessSet witnesses = target.witnessSet();
    String normalized = normalizeNetwork(network);
    EpochCostModelTable table = EpochCostModelTable.forNetwork(normalized);
    ProtocolParams params = table != null ? table.forSlot(slot) : null;
    SlotTime slotTime = SlotTime.forNetwork(normalized);
    HexFormat hex = HexFormat.of();

    StringBuilder report = new StringBuilder();
    report
        .append("txid=")
        .append(hex.formatHex(tx.txId()))
        .append(" is_valid=")
        .append(target.valid())
        .append(" slot=")
        .append(slot)
        .append(" pv=")
        .append(protocolMajor)
        .append(" redeemers=")
        .append(witnesses.redeemers().size())
        .append('\n');

    TxInputPlan.Resolved resolved =
        new TxInputPlan(
                List.of(TxLevelProjection.TxLevel.of(tx)),
                tx.collateral() == null ? Transaction.Collateral.NONE : tx.collateral())
            .resolve(input -> java.util.Optional.ofNullable(utxo.get(input)));
    if (!resolved.missing().isEmpty()) {
      return report.append("SOAK VERDICT: NOT JUDGED — input state incomplete\n").toString();
    }

    List<WitnessSet.Redeemer> redeemers = witnesses.redeemers();
    for (int i = 0; i < redeemers.size(); i++) {
      WitnessSet.Redeemer redeemer = redeemers.get(i);
      WitnessSet.PlutusScript script =
          Phase2Validator.resolveScriptForRedeemer(redeemer, tx, witnesses, utxo);
      if (script == null) {
        report
            .append("  redeemer[")
            .append(i)
            .append("] tag=")
            .append(redeemer.tag())
            .append(" idx=")
            .append(redeemer.index())
            .append(" — no script\n");
        continue;
      }
      byte[] context =
          ScriptContextBuilder.buildContext(
              script.language(), redeemer, tx, witnesses, utxo, slotTime, protocolMajor);
      report
          .append("  redeemer[")
          .append(i)
          .append("] tag=")
          .append(redeemer.tag())
          .append(" idx=")
          .append(redeemer.index())
          .append(" declared(mem=")
          .append(redeemer.exUnitsMem())
          .append(",cpu=")
          .append(redeemer.exUnitsSteps())
          .append(") ctxhash=")
          .append(contextHashPrefix(context))
          .append('\n')
          .append("    ctx=")
          .append(hex.formatHex(context))
          .append('\n');
    }

    Phase2Validator.Result result =
        Phase2Validator.evaluateScripts(tx, witnesses, params, utxo, slotTime, protocolMajor);
    report
        .append("SOAK VERDICT: bean valid=")
        .append(result.valid())
        .append("  (chain is_valid=")
        .append(target.valid())
        .append(") → ")
        .append(
            result.valid() == target.valid()
                ? "MATCH"
                : (result.valid() ? "DANGEROUS" : "SAFE-DIRECTION"))
        .append('\n')
        .append("failed redeemers: ")
        .append(result.failedRedeemers())
        .append('\n');
    if (!result.errors().isEmpty()) {
      report.append("errors:\n");
      for (String error : result.errors()) {
        report.append("  - ").append(error).append('\n');
      }
    }
    return report.toString();
  }

  /**
   * Capture an arbitrary duplicate-free transaction-id set in request order from an exact numeric
   * chunk range.
   *
   * <p>All transaction visits share one {@code maxTransactions} budget. Chunk paths are derived
   * numerically and read without following symbolic links.
   */
  public static CaptureReport captureTransactions(CaptureRequest request, PrintStream progress)
      throws IOException {
    return captureTransactions(request, progress, false);
  }

  /**
   * Capture an arbitrary duplicate-free transaction-id set in physical immutable scan order.
   *
   * <p>This is additive to {@link #captureTransactions}: callers relying on request-order output
   * retain that behavior, while legacy producer-artifact tooling can preserve the order in which
   * matching transactions appeared on chain.
   */
  public static CaptureReport captureTransactionsInScanOrder(
      CaptureRequest request, PrintStream progress) throws IOException {
    return captureTransactions(request, progress, true);
  }

  private static CaptureReport captureTransactions(
      CaptureRequest request, PrintStream progress, boolean scanOrder) throws IOException {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(progress, "progress");
    HexFormat hex = HexFormat.of();
    List<String> requested = request.transactionIds().stream().map(hex::formatHex).toList();
    Set<String> wanted = new LinkedHashSet<>(requested);
    Map<String, TransactionArtifact> captured = new LinkedHashMap<>();
    TransactionBudget budget = new TransactionBudget(request.maxTransactions());

    outer:
    for (int chunkIndex = request.firstChunk(); chunkIndex <= request.lastChunk(); chunkIndex++) {
      Path chunk = chunkPath(request.immutableDb(), chunkIndex);
      if (chunk == null) {
        continue;
      }
      byte[] bytes = readBoundedChunk(chunk, request.maxChunkBytes());
      for (ImmutableChunk.BlockSlice slice :
          ImmutableChunk.blockSlices(MemorySegment.ofArray(bytes))) {
        int arm = slice.eraTag();
        if (arm < 2) {
          continue;
        }
        ConwayBlockBody body = blockBody(slice.raw(), arm);
        for (ConwayBlockBody.BlockTransaction transaction : body.transactions()) {
          budget.take("capture scan");
          String transactionId = hex.formatHex(transaction.tx().txId());
          if (wanted.contains(transactionId)) {
            captured.putIfAbsent(
                transactionId,
                new TransactionArtifact(transactionId, assembleTransaction(transaction)));
            if (captured.size() == wanted.size()) {
              break outer;
            }
          }
        }
      }
    }

    List<TransactionArtifact> ordered =
        scanOrder
            ? List.copyOf(captured.values())
            : requested.stream().filter(captured::containsKey).map(captured::get).toList();
    List<String> missing = requested.stream().filter(id -> !captured.containsKey(id)).toList();
    progress.printf(
        "captured %d/%d requested transaction(s); scanned %d transaction(s)%n",
        ordered.size(), requested.size(), budget.used());
    return new CaptureReport(budget.used(), ordered, missing);
  }

  /**
   * Locate one transaction in a bounded immutable-chunk range, resolve only its producer
   * transactions, and drive the production phase-2 analysis. Malformed chunks and transactions
   * throw; an absent target or incomplete producer set returns a non-complete report.
   */
  public static RcaReport analyzeImmutable(RcaRequest request, PrintStream progress)
      throws IOException {
    return analyzeImmutable(request, progress, false);
  }

  /**
   * Conway-target-only counterpart retained for the legacy default V2 RCA mode.
   *
   * <p>Producer resolution still scans every Shelley-family era, because a Conway transaction may
   * spend an older output. Lean and probe callers should use {@link #analyzeImmutable}; those modes
   * also accept a target from every Shelley-family era.
   */
  public static RcaReport analyzeImmutableConway(RcaRequest request, PrintStream progress)
      throws IOException {
    return analyzeImmutable(request, progress, true);
  }

  private static RcaReport analyzeImmutable(
      RcaRequest request, PrintStream progress, boolean conwayTargetsOnly) throws IOException {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(progress, "progress");
    HexFormat hex = HexFormat.of();
    String targetHex = hex.formatHex(request.targetTransactionId());
    TransactionBudget budget = new TransactionBudget(request.maxTransactions());
    Target target = null;
    Set<String> wanted = new LinkedHashSet<>();

    outer:
    for (int chunkIndex = request.firstChunk(); chunkIndex <= request.lastChunk(); chunkIndex++) {
      Path chunk = chunkPath(request.immutableDb(), chunkIndex);
      if (chunk == null) {
        continue;
      }
      byte[] bytes = readBoundedChunk(chunk, request.maxChunkBytes());
      for (ImmutableChunk.BlockSlice slice :
          ImmutableChunk.blockSlices(MemorySegment.ofArray(bytes))) {
        int arm = slice.eraTag();
        if (arm < 2 || (conwayTargetsOnly && arm != CONWAY_ARM)) {
          continue;
        }
        byte[] raw = slice.raw().toArray(ValueLayout.JAVA_BYTE);
        SegwitBlock block = SegwitBlock.decode(raw);
        ConwayBlockBody body = blockBody(slice.raw(), arm);
        for (ConwayBlockBody.BlockTransaction transaction : body.transactions()) {
          budget.take("target scan");
          if (java.util.Arrays.equals(transaction.tx().txId(), request.targetTransactionId())) {
            HeaderMeta header = headerMeta(block);
            target = new Target(chunkIndex, transaction, header.slot(), header.protocolMajor());
            addProducerIds(wanted, transaction.tx(), hex);
            progress.printf(
                "found target %s in chunk %d at slot %d; resolving %d producer(s)%n",
                targetHex, chunkIndex, header.slot(), wanted.size());
            break outer;
          }
        }
      }
    }

    if (target == null) {
      String detail =
          "target "
              + targetHex
              + " not found in chunks ["
              + request.firstChunk()
              + ","
              + request.lastChunk()
              + "]";
      progress.println(detail);
      return new RcaReport(
          false,
          false,
          -1,
          -1,
          -1,
          targetHex,
          budget.used(),
          0,
          List.of(),
          detail,
          RcaArtifacts.empty(detail));
    }

    Map<String, byte[]> producers = new LinkedHashMap<>();
    for (int chunkIndex = request.firstChunk();
        chunkIndex <= target.chunkIndex() && producers.size() < wanted.size();
        chunkIndex++) {
      Path chunk = chunkPath(request.immutableDb(), chunkIndex);
      if (chunk == null) {
        continue;
      }
      byte[] bytes = readBoundedChunk(chunk, request.maxChunkBytes());
      for (ImmutableChunk.BlockSlice slice :
          ImmutableChunk.blockSlices(MemorySegment.ofArray(bytes))) {
        int arm = slice.eraTag();
        if (arm < 2) {
          continue;
        }
        ConwayBlockBody body = blockBody(slice.raw(), arm);
        for (ConwayBlockBody.BlockTransaction transaction : body.transactions()) {
          budget.take("producer scan");
          String id = hex.formatHex(transaction.tx().txId());
          if (transaction.valid() && wanted.contains(id)) {
            producers.putIfAbsent(id, assembleTransaction(transaction));
          }
        }
      }
    }
    List<String> missing =
        wanted.stream().filter(id -> !producers.containsKey(id)).sorted().toList();
    byte[] targetTransaction = assembleTransaction(target.transaction());
    int protocolMajor = request.protocolMajorOverride().orElse(target.protocolMajor());
    String legacyAnalysis =
        legacyAnalysis(
            targetTransaction,
            new ArrayList<>(producers.values()),
            wanted,
            request.network(),
            protocolMajor);
    if (!missing.isEmpty()) {
      String detail =
          "target found, but "
              + missing.size()
              + " producer transaction(s) are missing from the bounded range";
      progress.println(detail);
      return new RcaReport(
          true,
          false,
          target.chunkIndex(),
          target.slot(),
          protocolMajor,
          targetHex,
          budget.used(),
          producers.size(),
          missing,
          legacyAnalysis,
          artifacts(targetTransaction, wanted, producers, legacyAnalysis));
    }

    return new RcaReport(
        true,
        true,
        target.chunkIndex(),
        target.slot(),
        protocolMajor,
        targetHex,
        budget.used(),
        producers.size(),
        List.of(),
        legacyAnalysis,
        artifacts(targetTransaction, wanted, producers, legacyAnalysis));
  }

  private static void requireLanguage(CostVector costVector, Language expected) {
    if (costVector.language() != expected) {
      throw new IllegalArgumentException(
          "expected " + expected + " cost vector, got " + costVector.language());
    }
  }

  /** The RCA report's byte-identical 16-hex-character Blake2b-256 context prefix. */
  static String contextHashPrefix(byte[] context) {
    return HexFormat.of().formatHex(Blake2b.hash256(context)).substring(0, 16);
  }

  private static void addVector(
      CostModels models, int languageId, Language language, List<CostVector> output) {
    models.forLanguage(languageId).ifPresent(v -> output.add(new CostVector(language, v)));
  }

  private static String legacyAnalysis(
      byte[] targetTransaction,
      List<byte[]> producerTransactions,
      Set<String> producerIds,
      String network,
      int protocolMajor) {
    Map<Transaction.Input, UtxoEntry> utxo = new java.util.HashMap<>();
    for (byte[] producerBytes : producerTransactions) {
      ConwayTx.DecodedTransaction producer = ConwayTx.decodeTransaction(producerBytes);
      for (int outputIndex = 0; outputIndex < producer.body().outputs().size(); outputIndex++) {
        utxo.put(
            new Transaction.Input(producer.body().txId(), outputIndex),
            LedgerValidator.entryOf(producer.body().outputs().get(outputIndex)));
      }
    }

    ConwayTx.DecodedTransaction decoded = ConwayTx.decodeTransaction(targetTransaction);
    Transaction tx = decoded.body();
    WitnessSet witnesses = decoded.witnessSet();
    HexFormat hex = HexFormat.of();
    StringBuilder report = new StringBuilder();
    report.append("txid=").append(hex.formatHex(tx.txId())).append('\n');
    report.append("is_valid=").append(decoded.valid()).append('\n');
    report.append("protocolMajor=").append(protocolMajor).append('\n');
    report
        .append("v1Scripts=")
        .append(witnesses.plutusV1Scripts().size())
        .append(" v2Scripts=")
        .append(witnesses.plutusV2Scripts().size())
        .append(" v3Scripts=")
        .append(witnesses.plutusV3Scripts().size())
        .append('\n');

    report
        .append("datums(plutusDatums.size=")
        .append(witnesses.plutusDatums().size())
        .append("):\n");
    Map<String, Integer> datumHashCount = new LinkedHashMap<>();
    for (byte[] datum : witnesses.plutusDatums()) {
      datumHashCount.merge(hex.formatHex(Blake2b.hash256(datum)), 1, Integer::sum);
    }
    datumHashCount.forEach(
        (hash, count) ->
            report
                .append("  datumHash=")
                .append(hash)
                .append(" count=")
                .append(count)
                .append('\n'));
    for (byte[] datum : witnesses.plutusDatums()) {
      report.append("  datumCbor=").append(hex.formatHex(datum)).append('\n');
    }

    report.append("\n-- resolved inputs (sorted TxIn order) --\n");
    for (Transaction.Input input : ScriptContextBuilder.sortedInputs(tx.inputs())) {
      UtxoEntry entry = utxo.get(input);
      report
          .append("  in=")
          .append(hex.formatHex(input.txId()))
          .append('#')
          .append(input.index())
          .append(" resolved=")
          .append(entry != null);
      if (entry != null) {
        report
            .append(" coin=")
            .append(entry.coin())
            .append(" payCred=")
            .append(
                entry.paymentCredential() == null
                    ? "null"
                    : (entry.paymentCredential().isScript() ? "script:" : "key:")
                        + hex.formatHex(entry.paymentCredential().hash()))
            .append(" assets=")
            .append(entry.assets() == null ? "null" : "present")
            .append(" datum=")
            .append(
                entry.datum() == null
                    ? "none"
                    : (entry.datum().inline() != null ? "inline" : "hash"))
            .append(" refScript=")
            .append(entry.referenceScriptHash() != null);
      }
      report.append('\n');
    }

    report.append("\n-- reference inputs --\n");
    for (Transaction.Input input : ScriptContextBuilder.sortedInputs(tx.referenceInputs())) {
      UtxoEntry entry = utxo.get(input);
      report
          .append("  refIn=")
          .append(hex.formatHex(input.txId()))
          .append('#')
          .append(input.index())
          .append(" resolved=")
          .append(entry != null);
      if (entry != null) {
        report.append(" refScript=").append(entry.referenceScriptHash() != null);
      }
      report.append('\n');
    }

    report.append("\n-- mint policies (sorted, the Mint RdmrPtr order) --\n");
    List<byte[]> policies = new ArrayList<>();
    for (var assetId : tx.mint().quantities().keySet()) {
      if (policies.stream()
          .noneMatch(policy -> java.util.Arrays.equals(policy, assetId.policyId()))) {
        policies.add(assetId.policyId());
      }
    }
    policies.sort(java.util.Arrays::compareUnsigned);
    for (int index = 0; index < policies.size(); index++) {
      report
          .append("  [")
          .append(index)
          .append("] policy=")
          .append(hex.formatHex(policies.get(index)))
          .append('\n');
    }

    report.append("\n-- redeemers --\n");
    List<WitnessSet.Redeemer> redeemers = witnesses.redeemers();
    for (int index = 0; index < redeemers.size(); index++) {
      WitnessSet.Redeemer redeemer = redeemers.get(index);
      report
          .append("  redeemer[")
          .append(index)
          .append("] tag=")
          .append(redeemer.tag())
          .append(" index=")
          .append(redeemer.index())
          .append(" exUnits=(mem=")
          .append(redeemer.exUnitsMem())
          .append(",steps=")
          .append(redeemer.exUnitsSteps())
          .append(")\n");
    }

    SlotTime slotTime = network == null ? null : SlotTime.forNetwork(network);
    for (int index = 0; index < redeemers.size(); index++) {
      WitnessSet.Redeemer redeemer = redeemers.get(index);
      WitnessSet.PlutusScript.Language language = legacyLanguageOf(witnesses, tx, utxo);
      report
          .append("\n==== redeemer[")
          .append(index)
          .append("] tag=")
          .append(redeemer.tag())
          .append(" lang=")
          .append(language)
          .append(" ====\n");
      if (language == null) {
        report.append("  (no resolvable Plutus script for this redeemer)\n");
        continue;
      }
      try {
        byte[] context =
            ScriptContextBuilder.buildContext(
                language, redeemer, tx, witnesses, utxo, slotTime, protocolMajor);
        report.append("  scriptContext=").append(hex.formatHex(context)).append('\n');
        report
            .append("  redeemerData=")
            .append(redeemer.redeemerCbor() == null ? "" : hex.formatHex(redeemer.redeemerCbor()))
            .append('\n');
        report
            .append("  PRODUCTION EVAL: ")
            .append(
                ScriptDataBuilderBridge.evalRedeemerProduction(
                    language, redeemer, tx, witnesses, utxo, protocolMajor))
            .append('\n');
      } catch (RuntimeException failure) {
        report.append("  BUILD THREW: ").append(failure).append('\n');
      }
    }

    report.append("\n-- witness scripts (all langs, peeled flat) --\n");
    List<WitnessSet.PlutusScript> witnessScripts = new ArrayList<>();
    witnessScripts.addAll(witnesses.plutusV1Scripts());
    witnessScripts.addAll(witnesses.plutusV2Scripts());
    witnessScripts.addAll(witnesses.plutusV3Scripts());
    for (WitnessSet.PlutusScript script : witnessScripts) {
      report
          .append("  lang=")
          .append(script.language())
          .append(" hash=")
          .append(hex.formatHex(script.scriptHash()))
          .append(" flat=")
          .append(hex.formatHex(Phase2Validator.peelToFlat(script.cbor())))
          .append('\n');
    }

    report.append("\n-- reference scripts on resolved inputs/refInputs (peeled flat) --\n");
    List<Transaction.Input> scriptInputs = new ArrayList<>(tx.inputs());
    scriptInputs.addAll(tx.referenceInputs());
    for (Transaction.Input input : scriptInputs) {
      UtxoEntry entry = utxo.get(input);
      if (entry == null || entry.referenceScript() == null) {
        continue;
      }
      WitnessSet.PlutusScript script = entry.referenceScript();
      report
          .append("  in=")
          .append(hex.formatHex(input.txId()))
          .append('#')
          .append(input.index())
          .append(" lang=")
          .append(script.language())
          .append(" hash=")
          .append(hex.formatHex(script.scriptHash()))
          .append(" flat=")
          .append(hex.formatHex(Phase2Validator.peelToFlat(script.cbor())))
          .append('\n');
    }

    report
        .append("\n-- producer txids (for ctxdump producers mode) --\n")
        .append(String.join(",", producerIds))
        .append('\n');
    return report.toString();
  }

  private static WitnessSet.PlutusScript.Language legacyLanguageOf(
      WitnessSet witnesses, Transaction tx, Map<Transaction.Input, UtxoEntry> utxo) {
    if (!witnesses.plutusV3Scripts().isEmpty()) {
      return WitnessSet.PlutusScript.Language.V3;
    }
    if (!witnesses.plutusV2Scripts().isEmpty()) {
      return WitnessSet.PlutusScript.Language.V2;
    }
    if (!witnesses.plutusV1Scripts().isEmpty()) {
      return WitnessSet.PlutusScript.Language.V1;
    }
    List<Transaction.Input> inputs = new ArrayList<>(tx.inputs());
    inputs.addAll(tx.referenceInputs());
    for (Transaction.Input input : inputs) {
      UtxoEntry entry = utxo.get(input);
      if (entry != null && entry.referenceScript() != null) {
        return entry.referenceScript().language();
      }
    }
    return null;
  }

  private static RcaArtifacts artifacts(
      byte[] targetTransaction,
      Set<String> wanted,
      Map<String, byte[]> producers,
      String analysis) {
    List<TransactionArtifact> producerArtifacts = new ArrayList<>(producers.size());
    Map<Transaction.Input, UtxoEntry> utxo = new java.util.HashMap<>();
    for (String transactionId : wanted) {
      byte[] producerBytes = producers.get(transactionId);
      if (producerBytes == null) {
        continue;
      }
      producerArtifacts.add(new TransactionArtifact(transactionId, producerBytes));
      ConwayTx.DecodedTransaction producer = ConwayTx.decodeTransaction(producerBytes);
      for (int outputIndex = 0; outputIndex < producer.body().outputs().size(); outputIndex++) {
        utxo.put(
            new Transaction.Input(producer.body().txId(), outputIndex),
            LedgerValidator.entryOf(producer.body().outputs().get(outputIndex)));
      }
    }

    ConwayTx.DecodedTransaction target = ConwayTx.decodeTransaction(targetTransaction);
    Map<String, NamedArtifact> scripts = new LinkedHashMap<>();
    addWitnessScripts(scripts, target.witnessSet().plutusV1Scripts());
    addWitnessScripts(scripts, target.witnessSet().plutusV2Scripts());
    addWitnessScripts(scripts, target.witnessSet().plutusV3Scripts());
    addReferenceScripts(scripts, target.body().inputs(), utxo);
    addReferenceScripts(scripts, target.body().referenceInputs(), utxo);
    return new RcaArtifacts(
        targetTransaction, producerArtifacts, new ArrayList<>(scripts.values()), analysis);
  }

  private static void addWitnessScripts(
      Map<String, NamedArtifact> output, List<WitnessSet.PlutusScript> scripts) {
    HexFormat hex = HexFormat.of();
    for (WitnessSet.PlutusScript script : scripts) {
      String name = "witscript-" + hex.formatHex(script.scriptHash()) + ".flat";
      output.putIfAbsent(name, new NamedArtifact(name, Phase2Validator.peelToFlat(script.cbor())));
    }
  }

  private static void addReferenceScripts(
      Map<String, NamedArtifact> output,
      List<Transaction.Input> inputs,
      Map<Transaction.Input, UtxoEntry> utxo) {
    HexFormat hex = HexFormat.of();
    for (Transaction.Input input : inputs) {
      UtxoEntry entry = utxo.get(input);
      if (entry == null || entry.referenceScript() == null) {
        continue;
      }
      WitnessSet.PlutusScript script = entry.referenceScript();
      String name = "refscript-" + hex.formatHex(script.scriptHash()) + ".flat";
      output.putIfAbsent(name, new NamedArtifact(name, Phase2Validator.peelToFlat(script.cbor())));
    }
  }

  private static String normalizeNetwork(String network) {
    Objects.requireNonNull(network, "network");
    String normalized = network.trim().toLowerCase(Locale.ROOT);
    if (normalized.isEmpty()) {
      throw new IllegalArgumentException("network must not be blank");
    }
    return normalized;
  }

  private static byte[] copy(byte[] value, String name) {
    return Objects.requireNonNull(value, name).clone();
  }

  private static byte[] nonEmptyCopy(byte[] value, String name) {
    byte[] copied = copy(value, name);
    if (copied.length == 0) {
      throw new IllegalArgumentException(name + " must not be empty");
    }
    return copied;
  }

  private static String requireTransactionId(String transactionId) {
    Objects.requireNonNull(transactionId, "transactionId");
    if (!transactionId.matches("[0-9a-f]{64}")) {
      throw new IllegalArgumentException(
          "transactionId must be exactly 64 lowercase hexadecimal characters");
    }
    return transactionId;
  }

  /**
   * Compute the ledger transaction id from the exact encoded transaction-body item without
   * semantically decoding that body. This is intentionally era-neutral: pre-Conway bodies may
   * contain fields that Conway's strict decoder rejects, while every Shelley-family era defines the
   * id as Blake2b-256 of the original body bytes.
   */
  private static String transactionIdOfArtifact(byte[] transaction) {
    try {
      // The body ends where the node's decoder ends it (WS75). An artifact names no era, and the
      // Conway (9) and Dijkstra (12) decoders frame a RecD record differently. A transaction one
      // of them reads the other refuses, unless both end every part at the same byte, so the
      // extents are those of the version that reads it (WS77).
      byte[] body;
      try {
        body = bodyOfArtifact(transaction, 9);
      } catch (CborException notConwayReading) {
        // A record framing (Refused is a CborException) or a chunked string version 9 refuses.
        body = bodyOfArtifact(transaction, TxPartGrammar.RECORD_FIELDS_INSIDE_VERSION);
      }
      return HexFormat.of().formatHex(Blake2b.hash256(body));
    } catch (RuntimeException malformed) {
      if (malformed instanceof IllegalArgumentException illegalArgument) {
        throw illegalArgument;
      }
      throw new IllegalArgumentException("malformed standalone transaction artifact", malformed);
    }
  }

  /**
   * The body of a standalone transaction {@code [body, witnesses, (is_valid,) auxiliary / null]},
   * every part read at {@code decoderVersion}: a part holding a header-first record does not end at
   * a CBOR item boundary.
   */
  private static byte[] bodyOfArtifact(byte[] transaction, int decoderVersion) {
    CborReader reader = new CborReader(MemorySegment.ofArray(transaction));
    long elements = reader.readArrayHeader();
    if (elements != 3 && elements != 4) {
      throw new IllegalArgumentException(
          "transaction artifact must be a 3- or 4-element standalone transaction");
    }
    byte[] body = TxPartGrammar.readPart(reader, TxPartGrammar.Part.BODY, decoderVersion);
    TxPartGrammar.read(reader, TxPartGrammar.Part.WITNESS_SET, decoderVersion);
    if (elements == 4) {
      reader.skipValue(); // is_valid
    }
    TxPartGrammar.read(reader, TxPartGrammar.Part.AUXILIARY_DATA, decoderVersion); // null: an item
    if (reader.hasRemaining()) {
      throw new IllegalArgumentException("transaction artifact has trailing bytes");
    }
    return body;
  }

  private static <T> List<T> boundedCopy(List<T> values, String name) {
    Objects.requireNonNull(values, name);
    if (values.size() > MAX_ARTIFACTS) {
      throw new IllegalArgumentException(name + " exceeds " + MAX_ARTIFACTS + " entries");
    }
    for (T value : values) {
      Objects.requireNonNull(value, name + " entry");
    }
    return List.copyOf(values);
  }

  private static void requireScanBounds(
      int firstChunk, int lastChunk, long maxChunkBytes, long maxTransactions) {
    if (firstChunk < 0 || lastChunk < firstChunk || lastChunk > MAX_CHUNK_INDEX) {
      throw new IllegalArgumentException("invalid bounded chunk range");
    }
    if ((long) lastChunk - firstChunk + 1 > MAX_CHUNKS_PER_REQUEST) {
      throw new IllegalArgumentException(
          "chunk range exceeds " + MAX_CHUNKS_PER_REQUEST + " numeric chunks");
    }
    if (maxChunkBytes < 1 || maxChunkBytes > MAX_CHUNK_SIZE) {
      throw new IllegalArgumentException("maxChunkBytes must be in [1," + MAX_CHUNK_SIZE + "]");
    }
    if (maxTransactions < 1 || maxTransactions > MAX_TRANSACTION_COUNT) {
      throw new IllegalArgumentException(
          "maxTransactions must be in [1," + MAX_TRANSACTION_COUNT + "]");
    }
  }

  private record HeaderMeta(long slot, int protocolMajor) {}

  private record Target(
      int chunkIndex, ConwayBlockBody.BlockTransaction transaction, long slot, int protocolMajor) {}

  private static Path chunkPath(Path immutableDb, int chunkIndex) {
    if (!Files.isDirectory(immutableDb, LinkOption.NOFOLLOW_LINKS)) {
      return null;
    }
    Path chunk = immutableDb.resolve(String.format(Locale.ROOT, "%05d.chunk", chunkIndex));
    if (!Files.exists(chunk, LinkOption.NOFOLLOW_LINKS)) {
      return null;
    }
    if (!Files.isRegularFile(chunk, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException(
          "chunk is not a regular non-symbolic-link file: " + chunk.getFileName());
    }
    return chunk;
  }

  private static byte[] readBoundedChunk(Path chunk, long maxChunkBytes) throws IOException {
    return BoundedFileReader.read(chunk, maxChunkBytes, "immutable chunk");
  }

  private static final class TransactionBudget {
    private final long maximum;
    private long used;

    TransactionBudget(long maximum) {
      this.maximum = maximum;
    }

    void take(String phase) {
      if (used >= maximum) {
        throw new IllegalArgumentException(phase + " exceeds maxTransactions=" + maximum);
      }
      used++;
    }

    long used() {
      return used;
    }
  }

  /**
   * The body of a segwit block of era arm {@code arm}, its parts read at that era's decoder version
   * (Conway 9, Dijkstra 12), the version the node decodes the block at (WS77).
   */
  private static ConwayBlockBody blockBody(MemorySegment block, int arm) {
    return ConwayBlockBody.decode(
        bodySegments(block), arm < 7, TxPartGrammar.decoderVersionOfBlockArm(arm));
  }

  private static List<byte[]> bodySegments(MemorySegment block) {
    CborReader reader = new CborReader(block);
    if (reader.readArrayHeader() != 2) {
      throw new IllegalArgumentException("chunk block is not a [blockArm, block] pair");
    }
    long arm = reader.readUInt();
    long elements = reader.readArrayHeader();
    if (elements < 1 || elements > 16) {
      throw new IllegalArgumentException("invalid era block segment count: " + elements);
    }
    List<byte[]> segments = new ArrayList<>();
    reader.skipValue(); // the header
    for (long index = 1; index < elements; index++) {
      // each segment ends where the node's decoder ends it (WS75, TxPartGrammar)
      long start = reader.position();
      TxPartGrammar.skipBodySegment(
          reader, (int) Math.min(index - 1, 3), TxPartGrammar.decoderVersionOfBlockArm(arm));
      segments.add(reader.copyBytes(start, reader.position()));
    }
    return segments;
  }

  private static HeaderMeta headerMeta(SegwitBlock block) {
    if (block.blockArm() >= 6) {
      PraosHeader header = PraosHeader.decode(block.header());
      return new HeaderMeta(header.slot(), header.protocolMajor());
    }
    TPraosHeader header = TPraosHeader.decode(block.header());
    return new HeaderMeta(header.slot(), header.protocolMajor());
  }

  private static void addProducerIds(Set<String> ids, Transaction tx, HexFormat hex) {
    for (Transaction.Input input : tx.inputs()) {
      ids.add(hex.formatHex(input.txId()));
    }
    for (Transaction.Input input : tx.referenceInputs()) {
      ids.add(hex.formatHex(input.txId()));
    }
    for (Transaction.Input input : tx.collateral().inputs()) {
      ids.add(hex.formatHex(input.txId()));
    }
  }

  private static byte[] assembleTransaction(ConwayBlockBody.BlockTransaction transaction) {
    CborWriter writer =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(transaction.bodyBytes())
            .writeEncoded(transaction.witnessBytes())
            .writeBool(transaction.valid());
    if (transaction.auxBytes() == null) {
      writer.writeNull();
    } else {
      writer.writeEncoded(transaction.auxBytes());
    }
    return writer.toByteArray();
  }

  private static byte[] exactCopy(byte[] value, int length, String name) {
    Objects.requireNonNull(value, name);
    if (value.length != length) {
      throw new IllegalArgumentException(name + " must be exactly " + length + " bytes");
    }
    return value.clone();
  }
}
