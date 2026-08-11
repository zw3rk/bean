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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * A Conway block's transactions, re-paired from the four parallel body segments ({@code
 * transaction_bodies}, {@code transaction_witness_sets}, {@code auxiliary_data_set}, {@code
 * invalid_transactions}). Each {@link BlockTransaction} keeps the raw component bytes so the
 * standalone transaction (and thus its fee size) can be reconstructed exactly.
 */
public record ConwayBlockBody(List<BlockTransaction> transactions) {

  /**
   * Heap-safe decoded-item ceiling from pinned pre-freeze upstream {@code maxTxsPerEb} at {@code
   * ouroboros-consensus@e013c2003613af1bf675350572fa0b6752ae56ea}.
   */
  static final int MAX_NON_SEGREGATED_TRANSACTIONS = 13_888;

  /** One transaction within a block, with its raw parts and validity flag. */
  public record BlockTransaction(
      Transaction tx,
      byte[] bodyBytes,
      WitnessSet witnessSet,
      byte[] witnessBytes,
      byte[] auxBytes, // null when the transaction has no auxiliary data
      boolean valid)
      implements LedgerIndexingProjection.ProjectableTransaction {

    /** Adapt this provider-owned decoded value to the supported owner-neutral indexing boundary. */
    @Override
    public LedgerIndexingProjection.IndexingView indexingView() {
      return LedgerIndexingProjection.fromDecodedTransaction(this);
    }

    /**
     * The serialized size both min-fee and {@code maxTxSize} are charged against. The ledger
     * computes it via {@code toCBORForSizeComputation} (Alonzo {@code Tx.hs}):
     *
     * <pre>{@code encodeListLen 3 <> encCBOR body <> encCBOR wits
     *                         <> encodeNullStrictMaybe encCBOR auxData}</pre>
     *
     * — a <b>fixed 3-element</b> {@code [body, wits, aux/null]}. Note this <b>excludes {@code
     * is_valid}</b> (it is not part of the size encoding) and <b>always</b> carries the auxiliary
     * slot, as CBOR {@code null} ({@code 0xf6}) when the transaction has no auxiliary data.
     * Reconstructed byte-exactly from the original component bytes.
     *
     * <p>For a tx without aux the trailing {@code null} byte is exactly the byte we previously
     * (wrongly) spent on {@code is_valid}, so the two forms coincide; for a tx with aux the old
     * form was 1 byte too large (the stray {@code is_valid} byte), which over-charged min-fee by
     * {@code minFeeA} lovelace — a false-reject (regression {@code
     * Regression_min_fee_size_excludes_is_valid}).
     */
    public long size() {
      CborWriter w =
          new CborWriter().writeArrayHeader(3).writeEncoded(bodyBytes).writeEncoded(witnessBytes);
      if (auxBytes != null) {
        w.writeEncoded(auxBytes);
      } else {
        w.writeNull();
      }
      return w.size();
    }
  }

  private static final byte[] EMPTY_WITNESS_SET_BYTES =
      new CborWriter().writeMapHeader(0).toByteArray();

  /**
   * Adapt one historical, value-only transaction into the raw block shape used by retained
   * from-genesis indexing.
   *
   * <p>This is a transitional provider-owned bridge for Byron, whose transactions have only inputs
   * and ADA-only outputs. It is deliberately hosted on the existing raw block-body seam, not the
   * supported projection API. The original transaction id remains authoritative because there is no
   * equivalent Conway body encoding from which to recompute it.
   *
   * @throws IllegalArgumentException if an id is not 32 bytes, an input index or lovelace amount is
   *     negative, or an output carries native assets
   */
  public static BlockTransaction valueOnlyHistoricalTransaction(
      byte[] transactionId,
      List<LedgerTransactionProjection.Input> inputs,
      List<LedgerTransactionProjection.Output> outputs) {
    byte[] checkedTransactionId = requireHash32(transactionId, "transactionId");
    Objects.requireNonNull(inputs, "inputs");
    Objects.requireNonNull(outputs, "outputs");

    List<Transaction.Input> rawInputs = new ArrayList<>(inputs.size());
    for (int i = 0; i < inputs.size(); i++) {
      LedgerTransactionProjection.Input input =
          Objects.requireNonNull(inputs.get(i), "inputs[" + i + "]");
      byte[] inputTransactionId = requireHash32(input.txId(), "inputs[" + i + "].txId");
      if (input.index() < 0) {
        throw new IllegalArgumentException("inputs[" + i + "].index must be non-negative");
      }
      rawInputs.add(new Transaction.Input(inputTransactionId, input.index()));
    }

    List<Transaction.Output> rawOutputs = new ArrayList<>(outputs.size());
    for (int i = 0; i < outputs.size(); i++) {
      LedgerTransactionProjection.Output output =
          Objects.requireNonNull(outputs.get(i), "outputs[" + i + "]");
      byte[] address = Objects.requireNonNull(output.address(), "outputs[" + i + "].address");
      LedgerTransactionProjection.Value value =
          Objects.requireNonNull(output.value(), "outputs[" + i + "].value");
      if (value.lovelace() < 0) {
        throw new IllegalArgumentException("outputs[" + i + "].lovelace must be non-negative");
      }
      if (!value.assets().isEmpty()) {
        throw new IllegalArgumentException("outputs[" + i + "] must be ADA-only");
      }
      rawOutputs.add(new Transaction.Output(address, Transaction.Value.ada(value.lovelace())));
    }

    Transaction transaction =
        new Transaction(checkedTransactionId, List.copyOf(rawInputs), List.copyOf(rawOutputs), 0L);
    byte[] bodyBytes = new byte[0];
    byte[] witnessBytes = EMPTY_WITNESS_SET_BYTES.clone();
    WitnessSet witnessSet = ConwayTx.decodeWitnessSet(witnessBytes);
    return new BlockTransaction(transaction, bodyBytes, witnessSet, witnessBytes, null, true);
  }

  private static byte[] requireHash32(byte[] value, String label) {
    byte[] snapshot = Objects.requireNonNull(value, label).clone();
    if (snapshot.length != 32) {
      throw new IllegalArgumentException(label + " must be 32 bytes, got " + snapshot.length);
    }
    return snapshot;
  }

  /** Decode the four body segments into paired, validity-tagged transactions. */
  public static ConwayBlockBody decode(List<byte[]> segments) {
    return decode(segments, false);
  }

  /**
   * Decode the segregated-witness body segments, {@code preConway} selecting the value domain (see
   * {@link ConwayTx#decodeBody(byte[], boolean)}). The earlier segwit eras differ from Conway in
   * two structural ways this handles: <b>Shelley/Allegra/Mary have only THREE segments</b> (no
   * {@code invalid_transactions} — no phase-2, every tx is valid), Alonzo/Babbage/Conway have four;
   * and pre-Conway tx bodies carry shapes Conway's strict decoder rejects (0-quantity assets,
   * duplicate set inputs, the {@code update} field), which {@code preConway=true} accepts. The
   * witness-set and auxiliary-data decoders are era-stable (proven across all six segwit eras), so
   * they are reused verbatim. This is the all-era block-body decode {@code bean-index}'s
   * from-genesis fold uses and the node's replay shares — one decoder set.
   */
  public static ConwayBlockBody decode(List<byte[]> segments, boolean preConway) {
    List<byte[]> bodies = ConwayTx.rawItems(segments.get(0));
    List<byte[]> witnessBytes = ConwayTx.rawItems(segments.get(1));
    Map<Integer, byte[]> auxByIndex =
        segments.size() > 2 ? ConwayTx.decodeAuxiliaryDataSet(segments.get(2)) : Map.of();
    Set<Integer> invalid =
        segments.size() > 3 ? ConwayTx.decodeInvalidTransactions(segments.get(3)) : Set.of();

    List<BlockTransaction> transactions = new ArrayList<>(bodies.size());
    for (int i = 0; i < bodies.size(); i++) {
      Transaction tx = ConwayTx.decodeBody(bodies.get(i), preConway);
      byte[] rawWitness = i < witnessBytes.size() ? witnessBytes.get(i) : EMPTY_WITNESS_SET_BYTES;
      WitnessSet witnessSet = ConwayTx.decodeWitnessSet(rawWitness);
      transactions.add(
          new BlockTransaction(
              tx, bodies.get(i), witnessSet, rawWitness, auxByIndex.get(i), !invalid.contains(i)));
    }
    return new ConwayBlockBody(transactions);
  }

  /** CBOR {@code null} ({@code 0xf6}) — a {@code StrictMaybe} that is absent. */
  private static final byte CBOR_NULL = (byte) 0xF6;

  /**
   * Decode a Dijkstra-era <b>non-segregated</b> {@code block_body} (CIP-176) into the same
   * validity-tagged transactions this record models. Unlike the Alonzo→Conway segregated form (four
   * parallel witness arrays), a non-segregated body keeps each transaction's parts together:
   *
   * <pre>
   *   block_body  = [ invalid_transactions/nil, [*transaction], leios_certificate/nil,
   *                   peras_certificate/nil ]
   *   transaction = [ transaction_body, transaction_witness_set, auxiliary_data/nil ]
   * </pre>
   *
   * The two trailing certificate slots carry no transactions and are ignored here (they are bound
   * by the header's {@code block_body_hash}, not by the ledger tx application). This is the
   * tx-decode counterpart to the non-segregated body-hash in {@code BlockView#computedBodyHash()}
   * (task #184): once the fork-boundary block verifies, the follow sinks must decode its (currently
   * empty, but potentially populated) transactions rather than crash on the missing segregated
   * segments.
   */
  public static ConwayBlockBody decodeNonSegregated(byte[] blockBody) {
    CborReader r = new CborReader(MemorySegment.ofArray(blockBody));
    r.readArrayHeader(); // [invalid_transactions/nil, transactions, leios_cert/nil, peras_cert/nil]

    byte[] invalidRaw = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    Set<Integer> invalid =
        isNull(invalidRaw) ? Set.of() : ConwayTx.decodeInvalidTransactions(invalidRaw);

    // The transactions element — and each transaction — may be a CBOR indefinite-length array
    // (0x9F … 0xFF), in which case readArrayHeader returns -1. The empty HF-boundary block (#184)
    // used a definite `[]` (fine), but a POPULATED live Dijkstra block uses the indefinite form,
    // which made `new ArrayList<>(-1)` throw `Illegal Capacity: -1` and the count-bounded loop skip
    // every tx — wedging the follow at slot 571184 / block 28356. Drive both loops off
    // tryReadBreak()
    // when the length is indefinite.
    long txCount = r.readArrayHeader(); // [*transaction]; -1 ⇒ indefinite-length
    boolean txIndefinite = txCount < 0;
    if (!txIndefinite && txCount > MAX_NON_SEGREGATED_TRANSACTIONS) {
      throw new IllegalStateException(
          "Dijkstra transaction count "
              + txCount
              + " exceeds the decoded-item limit "
              + MAX_NON_SEGREGATED_TRANSACTIONS);
    }
    if (!txIndefinite && txCount > blockBody.length / 3L) {
      // Even the smallest shape this loop can consume needs three bytes: a transaction array head,
      // one body item, and one witness item. Reject an impossible declared count before narrowing
      // it to int or using it as an ArrayList capacity.
      throw new IllegalStateException(
          "Dijkstra transaction count "
              + txCount
              + " exceeds the encoded block-body limit "
              + (blockBody.length / 3L));
    }
    List<BlockTransaction> transactions =
        new ArrayList<>(txIndefinite ? 8 : (int) txCount);
    for (int i = 0; txIndefinite ? !r.tryReadBreak() : i < txCount; i++) {
      if (i >= MAX_NON_SEGREGATED_TRANSACTIONS) {
        throw new IllegalStateException(
            "Dijkstra transaction count exceeds the decoded-item limit "
                + MAX_NON_SEGREGATED_TRANSACTIONS);
      }
      long parts =
          r.readArrayHeader(); // [transaction_body, transaction_witness_set, aux/nil]; -1 ⇒
      // indefinite
      boolean partsIndefinite = parts < 0;
      byte[] bodyBytes = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
      byte[] witnessBytes = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
      byte[] auxBytes = null;
      for (long p = 2; partsIndefinite ? !r.tryReadBreak() : p < parts; p++) {
        byte[] item = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
        if (p == 2 && !isNull(item)) {
          auxBytes = item; // auxiliary_data (present); a nil aux slot stays null
        }
      }
      Transaction tx = ConwayTx.decodeBody(bodyBytes);
      WitnessSet witnessSet = ConwayTx.decodeWitnessSet(witnessBytes);
      transactions.add(
          new BlockTransaction(
              tx, bodyBytes, witnessSet, witnessBytes, auxBytes, !invalid.contains(i)));
    }
    return new ConwayBlockBody(transactions);
  }

  private static boolean isNull(byte[] rawItem) {
    return rawItem.length == 1 && rawItem[0] == CBOR_NULL;
  }
}
