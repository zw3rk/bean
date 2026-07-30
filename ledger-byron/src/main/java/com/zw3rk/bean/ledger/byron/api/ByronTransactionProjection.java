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
package com.zw3rk.bean.ledger.byron.api;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.byron.ByronTx;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;
import java.util.Objects;

/**
 * Immutable, owner-neutral projection of the UTxO-bearing values in Byron transactions.
 *
 * <p>The facade accepts one exact era-tagged Byron block, either directly or in the tag-24
 * CBOR-in-CBOR envelope used by the live block-fetch path. It exposes only transaction identities,
 * ordered input references, and ordered address-and-coin outputs. Byron validation, witnesses, and
 * implementation codecs remain private to the node owner. Every array is copied at construction and
 * access, and every returned collection is unmodifiable.
 */
public final class ByronTransactionProjection {

  private ByronTransactionProjection() {}

  /**
   * Project every transaction from one exact era-tagged Byron block.
   *
   * <p>A Byron EBB (arm 0) returns an empty list. A main block (arm 1) returns its transactions in
   * wire order, retaining the wire order of each transaction's inputs and outputs. The optional
   * outer tag-24 envelope is unwrapped without re-encoding its inner block bytes.
   *
   * @param blockBytes exact raw or tag-24-wrapped era-tagged Byron block bytes
   * @return an immutable transaction list in wire order
   * @throws RuntimeException if the input is null, truncated, trailing, malformed, or not a Byron
   *     block
   */
  public static List<TransactionView> fromBlock(byte[] blockBytes) {
    byte[] snapshot = Objects.requireNonNull(blockBytes, "blockBytes").clone();
    CborReader outer = new CborReader(MemorySegment.ofArray(snapshot));
    byte[] raw;
    if (outer.peekMajorType() == 6) {
      raw = bytes(outer.readCborInCbor());
      if (outer.hasRemaining()) {
        throw new IllegalArgumentException("tag-24 Byron block has trailing bytes");
      }
    } else {
      raw = snapshot;
    }

    requireSingleCborItem(raw);
    CborReader block = new CborReader(MemorySegment.ofArray(raw));
    long arity = block.readArrayHeader();
    if (arity != 2) {
      throw new IllegalArgumentException(
          "an era-tagged Byron block requires exactly two elements, got " + arity);
    }
    long arm = block.readUInt();
    if (arm == 0) {
      return List.of();
    }
    if (arm != 1) {
      throw new IllegalArgumentException("not a Byron block arm: " + Long.toUnsignedString(arm));
    }

    return ByronTx.decodeBlockTxs(raw).stream().map(ByronTransactionProjection::project).toList();
  }

  private static TransactionView project(ByronTx transaction) {
    List<InputReference> inputs =
        transaction.inputs().stream()
            .map(input -> new InputReference(input.txId(), input.index()))
            .toList();
    List<Output> outputs =
        transaction.outputs().stream()
            .map(output -> new Output(output.address(), output.coin()))
            .toList();
    return new TransactionView(transaction.txId(), inputs, outputs);
  }

  private static void requireSingleCborItem(byte[] raw) {
    CborReader reader = new CborReader(MemorySegment.ofArray(raw));
    reader.readRawItem();
    if (reader.hasRemaining()) {
      throw new IllegalArgumentException("era-tagged Byron block has trailing bytes");
    }
  }

  private static byte[] bytes(MemorySegment segment) {
    return segment.toArray(ValueLayout.JAVA_BYTE);
  }

  /** One projected transaction with input and output vectors in wire order. */
  public record TransactionView(byte[] txId, List<InputReference> inputs, List<Output> outputs) {

    /** Snapshot every mutable constructor argument. */
    public TransactionView {
      txId = Objects.requireNonNull(txId, "txId").clone();
      inputs = List.copyOf(Objects.requireNonNull(inputs, "inputs"));
      outputs = List.copyOf(Objects.requireNonNull(outputs, "outputs"));
    }

    @Override
    public byte[] txId() {
      return txId.clone();
    }
  }

  /** A spent output reference. */
  public record InputReference(byte[] txId, long index) {

    /** Snapshot the referenced transaction identity. */
    public InputReference {
      txId = Objects.requireNonNull(txId, "txId").clone();
    }

    @Override
    public byte[] txId() {
      return txId.clone();
    }
  }

  /** A produced Byron bootstrap address and its lovelace amount. */
  public record Output(byte[] address, long coin) {

    /** Snapshot the verbatim Byron address bytes. */
    public Output {
      address = Objects.requireNonNull(address, "address").clone();
    }

    @Override
    public byte[] address() {
      return address.clone();
    }
  }
}
