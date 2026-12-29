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
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.StrictBlockVectorCheck;
import com.zw3rk.bean.ledger.conway.StrictTxArityCheck;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable, supported projection of Conway transactions for owner-external read and tooling
 * consumers.
 *
 * <p>The ledger's validation model deliberately remains private to the node owner. This facade
 * exposes only stable value data needed by wallets and transaction tooling: transaction identity,
 * ordered inputs and outputs, complete output values, fees, phase-2 validity, and the exact CBOR
 * components needed to reconstruct or retain a standalone transaction. Every array is copied at
 * construction and access, and every collection is unmodifiable.
 */
public final class LedgerTransactionProjection {

  private static final Comparator<Asset> ASSET_ORDER =
      (left, right) -> {
        int policy = Arrays.compareUnsigned(left.policyId(), right.policyId());
        return policy != 0 ? policy : Arrays.compareUnsigned(left.assetName(), right.assetName());
      };

  private LedgerTransactionProjection() {}

  /**
   * Project the transactions from a Conway block body's four parallel segments.
   *
   * <p>The returned list preserves the transaction-body vector's order. Vector cardinality and
   * index ranges are checked before decoding, and each segment must contain exactly one complete
   * CBOR item.
   *
   * @param bodySegments transaction bodies, witness sets, auxiliary-data map, and invalid indices
   * @return an immutable transaction list in block order
   * @throws RuntimeException if any segment is malformed, truncated, or structurally inconsistent
   */
  public static List<TransactionView> fromBlockSegments(List<byte[]> bodySegments) {
    return fromBlockSegments(bodySegments, TxEnvelope.CONWAY_DECODER_VERSION);
  }

  /**
   * As {@link #fromBlockSegments(List)}, the segments framed at {@code decoderVersion} ({@link
   * TxEnvelope#decoderVersionFor(int)} of the block's protocol major: 9 for Conway, 12 for
   * Dijkstra). A segregated Dijkstra block's transactions may carry fields the Conway framing
   * refuses (the pool-registration {@code leios_key} slot); reading them at 9 refused such a
   * block here even though the block decoder at 12 admitted it.
   */
  public static List<TransactionView> fromBlockSegments(
      List<byte[]> bodySegments, int decoderVersion) {
    Objects.requireNonNull(bodySegments, "bodySegments");
    if (bodySegments.size() != 4) {
      throw new IllegalArgumentException(
          "a Conway block body requires exactly four segments, got " + bodySegments.size());
    }

    List<byte[]> snapshot = new ArrayList<>(bodySegments.size());
    for (int i = 0; i < bodySegments.size(); i++) {
      byte[] segment =
          Objects.requireNonNull(bodySegments.get(i), "bodySegments[" + i + "]").clone();
      requireSingleSegment(segment, i, "bodySegments[" + i + "]", decoderVersion);
      snapshot.add(segment);
    }
    snapshot = List.copyOf(snapshot);

    StrictBlockVectorCheck.inspect(snapshot, decoderVersion);
    List<TransactionView> projected =
        ConwayBlockBody.decode(snapshot, false, decoderVersion).transactions().stream()
            .map(LedgerTransactionProjection::projectBlockTransaction)
            .toList();
    return List.copyOf(projected);
  }

  /**
   * Project one exact standalone transaction envelope.
   *
   * <p>Only the four-element Conway envelope is supported. Exact definite arity, complete input
   * consumption, and the transaction decoder all fail closed before a projection is returned.
   * {@link TransactionView#standaloneCbor()} retains the caller's exact envelope bytes.
   *
   * @param standaloneCbor exact standalone transaction CBOR
   * @return its immutable projection
   * @throws RuntimeException if the envelope or any transaction component is malformed
   */
  public static TransactionView fromStandalone(byte[] standaloneCbor) {
    byte[] snapshot = Objects.requireNonNull(standaloneCbor, "standaloneCbor").clone();
    // WS82: this entry is strictly Conway (the arity check below admits only the four-element
    // form), so the envelope is read at the Conway decoder version (9) throughout — not the
    // era-neutral version (12) ConwayTx#decodeTransaction(byte[]) and StrictTxArityCheck's default
    // use, which wrongly refuses a Conway body or witness set framed header-first (WS75).
    StrictTxArityCheck.inspect(snapshot, TxEnvelope.CONWAY_DECODER_VERSION);
    long arity = new CborReader(MemorySegment.ofArray(snapshot)).readArrayHeader();
    if (arity != 4) {
      throw new IllegalArgumentException(
          "a Conway standalone transaction requires exactly four elements, got " + arity);
    }
    ConwayTx.DecodedTransaction decoded = ConwayTx.decodeConwayTransaction(snapshot);
    return project(
        decoded.body(),
        decoded.rawBody(),
        decoded.rawWitnessSet(),
        decoded.rawAuxiliaryData(),
        decoded.valid(),
        snapshot);
  }

  /**
   * Project one exact Conway or Dijkstra standalone transaction envelope.
   *
   * <p>Conway's envelope is {@code [body, witnesses, is_valid, auxiliary/null]}; Dijkstra removes
   * the phase-2 validity field and is {@code [body, witnesses, auxiliary/null]}. This method
   * accepts exactly those definite three- and four-element forms, consumes the complete input, and
   * preserves the exact caller bytes. A three-element Dijkstra transaction is projected as
   * phase-2-valid because that era has no top-level {@code is_valid} field. Call {@link
   * #fromStandalone(byte[])} when a consumer specifically requires the four-element Conway form.
   *
   * @param standaloneCbor exact standalone transaction CBOR
   * @return its immutable, era-neutral value projection
   * @throws RuntimeException if the envelope is malformed, incomplete, trailing, or not arity 3/4
   */
  public static TransactionView fromEraNeutralStandalone(byte[] standaloneCbor) {
    byte[] snapshot = Objects.requireNonNull(standaloneCbor, "standaloneCbor").clone();
    StrictTxArityCheck.inspect(snapshot);
    ConwayTx.DecodedTransaction decoded = ConwayTx.decodeTransaction(snapshot);
    return project(
        decoded.body(),
        decoded.rawBody(),
        decoded.rawWitnessSet(),
        decoded.rawAuxiliaryData(),
        decoded.valid(),
        snapshot);
  }

  /**
   * Project one exact transaction body when the block source has already separated the envelope
   * components.
   *
   * <p>The provider uses this for Shelley-through-Conway historical replay. The body is decoded
   * under the caller's explicit wire format, while the synthetic empty witness set and absent
   * auxiliary data merely complete the neutral {@link Components} value; the original body bytes
   * and transaction identity remain exact.
   */
  public static TransactionView fromBody(
      byte[] bodyCbor, boolean phase2Valid, LedgerStateEventProjection.BodyFormat bodyFormat) {
    return fromBody(bodyCbor, phase2Valid, bodyFormat, TxEnvelope.CONWAY_DECODER_VERSION);
  }

  /**
   * As {@link #fromBody(byte[], boolean, LedgerStateEventProjection.BodyFormat)}, the body framed
   * at {@code decoderVersion} ({@link TxEnvelope#decoderVersionFor(int)} of the block's protocol
   * major). The typed re-read stays the lenient one {@link #fromBody} documents; only the
   * framing judgement follows the version, so a Dijkstra body carrying the pool-registration
   * {@code leios_key} slot is refused at 9 and read at 12.
   */
  public static TransactionView fromBody(
      byte[] bodyCbor,
      boolean phase2Valid,
      LedgerStateEventProjection.BodyFormat bodyFormat,
      int decoderVersion) {
    byte[] snapshot = Objects.requireNonNull(bodyCbor, "bodyCbor").clone();
    Objects.requireNonNull(bodyFormat, "bodyFormat");
    Transaction decoded =
        ConwayTx.decodeBody(
            snapshot, bodyFormat == LedgerStateEventProjection.BodyFormat.PRE_CONWAY);
    return projectSnapshot(decoded, snapshot, phase2Valid, decoderVersion);
  }

  /**
   * Project an already-decoded transaction body without decoding it again. The provider uses this
   * for block replay where the body was just decoded; the callers that only hold the raw bytes keep
   * using {@link #fromBody}. The body is framed at the Conway decoder version (9).
   */
  static TransactionView fromDecodedBody(
      Transaction decoded, byte[] bodyCbor, boolean phase2Valid) {
    return fromDecodedBody(decoded, bodyCbor, phase2Valid, TxEnvelope.CONWAY_DECODER_VERSION);
  }

  /**
   * As {@link #fromDecodedBody(Transaction, byte[], boolean)}, the body framed at {@code
   * decoderVersion} — the version of the block the body came from, so a Dijkstra block's
   * {@code leios_key} slot is read, not refused at the Conway framing.
   */
  static TransactionView fromDecodedBody(
      Transaction decoded, byte[] bodyCbor, boolean phase2Valid, int decoderVersion) {
    Objects.requireNonNull(decoded, "decoded");
    byte[] snapshot = Objects.requireNonNull(bodyCbor, "bodyCbor").clone();
    return projectSnapshot(decoded, snapshot, phase2Valid, decoderVersion);
  }

  private static TransactionView projectSnapshot(
      Transaction decoded, byte[] snapshot, boolean phase2Valid, int decoderVersion) {
    requireSinglePart(snapshot, TxPartGrammar.Part.BODY, "bodyCbor", decoderVersion);
    byte[] witnesses = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] standalone = standalone(snapshot, witnesses, phase2Valid, null);
    return project(decoded, snapshot, witnesses, null, phase2Valid, standalone);
  }

  static TransactionView projectBlockTransaction(ConwayBlockBody.BlockTransaction transaction) {
    Objects.requireNonNull(transaction, "transaction");
    if (!transaction.decoded()) {
      // This projection is a FAIL-CLOSED boundary: its contract is an exact view of a decoded
      // transaction, and there is no honest exact view of one the decoder refused. The block-body
      // decoders now CONTAIN such a transaction so chain adoption cannot wedge on it (see
      // ConwayBlockBody#pair), which is a follow-path posture — it must not silently become an
      // empty projection here. Rethrow the decoder's own refusal, so this API behaves exactly as it
      // did before containment existed.
      throw transaction.decodeFailure();
    }
    byte[] standalone =
        standalone(
            transaction.bodyBytes(),
            transaction.witnessBytes(),
            transaction.valid(),
            transaction.auxBytes());
    return project(
        transaction.tx(),
        transaction.bodyBytes(),
        transaction.witnessBytes(),
        transaction.auxBytes(),
        transaction.valid(),
        standalone);
  }

  private static TransactionView project(
      Transaction transaction,
      byte[] bodyCbor,
      byte[] witnessSetCbor,
      byte[] auxiliaryDataCbor,
      boolean phase2Valid,
      byte[] standaloneCbor) {
    List<Input> inputs =
        transaction.inputs().stream().map(input -> new Input(input.txId(), input.index())).toList();
    List<Input> referenceInputs =
        transaction.referenceInputs().stream()
            .map(input -> new Input(input.txId(), input.index()))
            .toList();
    List<Output> outputs =
        transaction.outputs().stream().map(LedgerTransactionProjection::projectOutput).toList();
    return new TransactionView(
        transaction.txId(),
        inputs,
        referenceInputs,
        outputs,
        transaction.fee(),
        phase2Valid,
        new Components(bodyCbor, witnessSetCbor, auxiliaryDataCbor),
        standaloneCbor);
  }

  private static Output projectOutput(Transaction.Output output) {
    var quantities = output.value().multiAsset().quantities();
    // The common shapes skip the stream and the sort entirely: ada-only outputs carry no assets,
    // and a single asset is trivially ordered. Only genuinely multi-asset outputs pay the
    // TimSort + comparator pass — same order as before for every size.
    List<Asset> assets;
    if (quantities.isEmpty()) {
      assets = List.of();
    } else if (quantities.size() == 1) {
      assets = List.of(projectAsset(quantities.entrySet().iterator().next()));
    } else {
      assets =
          quantities.entrySet().stream()
              .map(LedgerTransactionProjection::projectAsset)
              .sorted(ASSET_ORDER)
              .toList();
    }
    return new Output(output.address(), new Value(output.value().coin(), assets));
  }

  private static Asset projectAsset(Map.Entry<AssetId, BigInteger> entry) {
    return new Asset(entry.getKey().policyId(), entry.getKey().assetName(), entry.getValue());
  }

  private static byte[] standalone(
      byte[] bodyCbor, byte[] witnessSetCbor, boolean phase2Valid, byte[] auxiliaryDataCbor) {
    // Pre-sized from the parts: one allocation, no regrowth on the per-transaction hot path.
    // The bytes are identical to the old growing writer — only the buffer starts at full size.
    long estimate =
        16L
            + bodyCbor.length
            + witnessSetCbor.length
            + (auxiliaryDataCbor == null ? 1L : (long) auxiliaryDataCbor.length);
    CborWriter writer =
        new CborWriter((int) Math.min(Integer.MAX_VALUE - 8, estimate))
            .writeArrayHeader(4)
            .writeEncoded(bodyCbor)
            .writeEncoded(witnessSetCbor)
            .writeBool(phase2Valid);
    if (auxiliaryDataCbor == null) {
      writer.writeNull();
    } else {
      writer.writeEncoded(auxiliaryDataCbor);
    }
    return writer.toByteArray();
  }

  /**
   * Segment {@code index} of a Conway block body is exactly one segment as the node's decoder at
   * {@code decoderVersion} frames it — not one structural item once a transaction part holds a
   * header-first record (WS75, TxPartGrammar).
   */
  private static void requireSingleSegment(
      byte[] bytes, int index, String label, int decoderVersion) {
    CborReader reader = new CborReader(MemorySegment.ofArray(bytes));
    TxPartGrammar.skipBodySegment(reader, Math.min(index, 3), decoderVersion);
    if (reader.hasRemaining()) {
      throw new IllegalArgumentException(label + " has trailing bytes");
    }
  }

  /** As {@link #requireSingleSegment}, for one transaction part at {@code decoderVersion}. */
  private static void requireSinglePart(
      byte[] bytes, TxPartGrammar.Part part, String label, int decoderVersion) {
    CborReader reader = new CborReader(MemorySegment.ofArray(bytes));
    TxPartGrammar.read(reader, part, decoderVersion);
    if (reader.hasRemaining()) {
      throw new IllegalArgumentException(label + " has trailing bytes");
    }
  }

  /**
   * One projected transaction. Inputs and outputs preserve wire order; components and the
   * standalone envelope preserve their exact CBOR bytes.
   */
  public record TransactionView(
      byte[] txId,
      List<Input> inputs,
      List<Input> referenceInputs,
      List<Output> outputs,
      long fee,
      boolean phase2Valid,
      Components components,
      byte[] standaloneCbor) {

    /** Snapshot all mutable inputs. */
    public TransactionView {
      txId = Objects.requireNonNull(txId, "txId").clone();
      inputs = List.copyOf(Objects.requireNonNull(inputs, "inputs"));
      referenceInputs = List.copyOf(Objects.requireNonNull(referenceInputs, "referenceInputs"));
      outputs = List.copyOf(Objects.requireNonNull(outputs, "outputs"));
      components = Objects.requireNonNull(components, "components");
      standaloneCbor = Objects.requireNonNull(standaloneCbor, "standaloneCbor").clone();
    }

    /** Compatibility constructor for value-only callers that have no reference inputs. */
    public TransactionView(
        byte[] txId,
        List<Input> inputs,
        List<Output> outputs,
        long fee,
        boolean phase2Valid,
        Components components,
        byte[] standaloneCbor) {
      this(txId, inputs, List.of(), outputs, fee, phase2Valid, components, standaloneCbor);
    }

    @Override
    public byte[] txId() {
      return txId.clone();
    }

    @Override
    public byte[] standaloneCbor() {
      return standaloneCbor.clone();
    }
  }

  /** A transaction input in body order. */
  public record Input(byte[] txId, long index) {

    /** Snapshot the transaction id. */
    public Input {
      txId = Objects.requireNonNull(txId, "txId").clone();
    }

    @Override
    public byte[] txId() {
      return txId.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Input input
          && index == input.index
          && Arrays.equals(txId, input.txId);
    }

    @Override
    public int hashCode() {
      return 31 * Arrays.hashCode(txId) + Long.hashCode(index);
    }
  }

  /** One transaction output in body order. */
  public record Output(byte[] address, Value value) {

    /** Snapshot the address. */
    public Output {
      address = Objects.requireNonNull(address, "address").clone();
      value = Objects.requireNonNull(value, "value");
    }

    @Override
    public byte[] address() {
      return address.clone();
    }
  }

  /** A complete output value: lovelace plus every native-asset quantity. */
  public record Value(long lovelace, List<Asset> assets) {

    /** Snapshot the asset vector. */
    public Value {
      if (lovelace < 0) {
        throw new IllegalArgumentException("lovelace must be non-negative");
      }
      assets = List.copyOf(Objects.requireNonNull(assets, "assets"));
    }
  }

  /** One native asset and its arbitrary-precision quantity. */
  public record Asset(byte[] policyId, byte[] assetName, BigInteger quantity) {

    /** Snapshot both byte-string identifiers. */
    public Asset {
      policyId = Objects.requireNonNull(policyId, "policyId").clone();
      assetName = Objects.requireNonNull(assetName, "assetName").clone();
      quantity = Objects.requireNonNull(quantity, "quantity");
    }

    @Override
    public byte[] policyId() {
      return policyId.clone();
    }

    @Override
    public byte[] assetName() {
      return assetName.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Asset asset
          && Arrays.equals(policyId, asset.policyId)
          && Arrays.equals(assetName, asset.assetName)
          && quantity.equals(asset.quantity);
    }

    @Override
    public int hashCode() {
      int result = Arrays.hashCode(policyId);
      result = 31 * result + Arrays.hashCode(assetName);
      return 31 * result + quantity.hashCode();
    }
  }

  /** Exact CBOR components of a transaction envelope. */
  public record Components(byte[] bodyCbor, byte[] witnessSetCbor, byte[] auxiliaryDataCbor) {

    /** Snapshot every component; auxiliary data remains {@code null} when absent. */
    public Components {
      bodyCbor = Objects.requireNonNull(bodyCbor, "bodyCbor").clone();
      witnessSetCbor = Objects.requireNonNull(witnessSetCbor, "witnessSetCbor").clone();
      auxiliaryDataCbor = auxiliaryDataCbor == null ? null : auxiliaryDataCbor.clone();
    }

    @Override
    public byte[] bodyCbor() {
      return bodyCbor.clone();
    }

    @Override
    public byte[] witnessSetCbor() {
      return witnessSetCbor.clone();
    }

    @Override
    public byte[] auxiliaryDataCbor() {
      return auxiliaryDataCbor == null ? null : auxiliaryDataCbor.clone();
    }

    /**
     * Whether the transaction carries an auxiliary-data component rather than CBOR {@code null}.
     */
    public boolean hasAuxiliaryData() {
      return auxiliaryDataCbor != null;
    }
  }
}
