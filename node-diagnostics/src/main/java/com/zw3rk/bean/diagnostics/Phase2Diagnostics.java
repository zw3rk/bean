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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.TPraosHeader;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.diagnostics.internal.BoundedFileReader;
import com.zw3rk.bean.diagnostics.internal.phase2.EpochCostModelTable;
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
import java.util.Set;

/**
 * Stable, JDK-only phase-2 diagnostic operations for offline RCA tools.
 *
 * <p>Network selection, epoch lookup, file handling, and enforcement policy belong to the calling
 * application. This facade accepts the already-selected script bytes, data arguments, and deployed
 * cost vector, then delegates to the same ledger/UPLC implementation used by the node.
 */
public final class Phase2Diagnostics {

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

  /** Bounded inputs for locating and reproducing one transaction from immutable chunks. */
  public record RcaRequest(
      Path immutableDb,
      byte[] targetTransactionId,
      int firstChunk,
      int lastChunk,
      long maxChunkBytes,
      long maxTransactions,
      String network) {

    private static final int MAX_CHUNK_INDEX = 10_000_000;
    private static final int MAX_CHUNKS_PER_REQUEST = 100_000;
    private static final long MAX_CHUNK_SIZE = 1024L * 1024L * 1024L;
    private static final long MAX_TRANSACTION_COUNT = 1_000_000_000L;

    public RcaRequest {
      Objects.requireNonNull(immutableDb, "immutableDb");
      targetTransactionId = exactCopy(targetTransactionId, 32, "targetTransactionId");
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
      network = normalizeNetwork(network);
    }

    @Override
    public byte[] targetTransactionId() {
      return targetTransactionId.clone();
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
      String analysis) {

    public RcaReport {
      if (targetChunk < -1 || slot < -1 || protocolMajor < -1 || transactionsScanned < 0) {
        throw new IllegalArgumentException("invalid negative RCA result field");
      }
      if (producerTransactionsFound < 0) {
        throw new IllegalArgumentException("producerTransactionsFound must be non-negative");
      }
      Objects.requireNonNull(targetTransactionId, "targetTransactionId");
      missingProducerTransactionIds = List.copyOf(missingProducerTransactionIds);
      Objects.requireNonNull(analysis, "analysis");
      if (complete && !found) {
        throw new IllegalArgumentException("a complete RCA report must have found the target");
      }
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

  /** Evaluate a one-argument V3 script under an explicitly selected deployed cost vector. */
  public static String evaluateV3(byte[] scriptFlat, byte[] scriptContext, CostVector costVector) {
    Objects.requireNonNull(costVector, "costVector");
    requireLanguage(costVector, Language.PLUTUS_V3);
    return ScriptDataBuilderBridge.evalV3OneArgDeployed(
        copy(scriptFlat, "scriptFlat"),
        copy(scriptContext, "scriptContext"),
        costVector.coefficients());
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
   * Locate one transaction in a bounded immutable-chunk range, resolve only its producer
   * transactions, and drive the production phase-2 analysis. Malformed chunks and transactions
   * throw; an absent target or incomplete producer set returns a non-complete report.
   */
  public static RcaReport analyzeImmutable(RcaRequest request, PrintStream progress)
      throws IOException {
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
        if (arm < 2) {
          continue;
        }
        byte[] raw = slice.raw().toArray(ValueLayout.JAVA_BYTE);
        SegwitBlock block = SegwitBlock.decode(raw);
        ConwayBlockBody body = ConwayBlockBody.decode(bodySegments(slice.raw()), arm < 7);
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
          false, false, -1, -1, -1, targetHex, budget.used(), 0, List.of(), detail);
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
        ConwayBlockBody body = ConwayBlockBody.decode(bodySegments(slice.raw()), arm < 7);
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
          target.protocolMajor(),
          targetHex,
          budget.used(),
          producers.size(),
          missing,
          detail);
    }

    String analysis =
        evaluateTransaction(
            assembleTransaction(target.transaction()),
            new ArrayList<>(producers.values()),
            request.network(),
            target.slot(),
            target.protocolMajor());
    return new RcaReport(
        true,
        true,
        target.chunkIndex(),
        target.slot(),
        target.protocolMajor(),
        targetHex,
        budget.used(),
        producers.size(),
        List.of(),
        analysis);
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

  private static String normalizeNetwork(String network) {
    String normalized = network.trim().toLowerCase(Locale.ROOT);
    if (normalized.isEmpty()) {
      throw new IllegalArgumentException("network must not be blank");
    }
    return normalized;
  }

  private static byte[] copy(byte[] value, String name) {
    return Objects.requireNonNull(value, name).clone();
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

  private static List<byte[]> bodySegments(MemorySegment block) {
    CborReader reader = new CborReader(block);
    if (reader.readArrayHeader() != 2) {
      throw new IllegalArgumentException("chunk block is not a [blockArm, block] pair");
    }
    reader.readUInt();
    long elements = reader.readArrayHeader();
    if (elements < 1 || elements > 16) {
      throw new IllegalArgumentException("invalid era block segment count: " + elements);
    }
    List<byte[]> segments = new ArrayList<>();
    for (long index = 0; index < elements; index++) {
      MemorySegment item = reader.readRawItem();
      if (index >= 1) {
        segments.add(item.toArray(ValueLayout.JAVA_BYTE));
      }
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
