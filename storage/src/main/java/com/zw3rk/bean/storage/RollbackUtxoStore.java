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
package com.zw3rk.bean.storage;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Namespace for the chain-point, output-reference, and failure types shared by the durable UTxO
 * storage engine.
 *
 * <p>This class no longer holds an executable facade: the rollback-aware provider it used to
 * implement has no production callers. Its nested records, enums, and exceptions remain
 * load-bearing and are referenced throughout the storage engine (notably {@link
 * RollbackUtxoStoreSupport}) as {@code RollbackUtxoStore.<Nested>}.
 */
public final class RollbackUtxoStore {

  private RollbackUtxoStore() {}

  /** Stable chain identity persisted by the provider (for example a genesis/configuration hash). */
  public record ChainIdentity(byte[] identifier) {
    public ChainIdentity {
      identifier = fixedBytes(identifier, 32, "identifier");
    }

    @Override
    public byte[] identifier() {
      return identifier.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof ChainIdentity identity
          && Arrays.equals(identifier, identity.identifier);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(identifier);
    }
  }

  /** Explicit origin or an exact slot-and-hash chain point. */
  public sealed interface ChainPoint permits Origin, Point {}

  /** Explicit chain origin. */
  public enum Origin implements ChainPoint {
    INSTANCE
  }

  /** Exact non-origin chain point. Hash bytes are owned. */
  public record Point(long slot, byte[] hash) implements ChainPoint {
    public Point {
      if (slot < 0) {
        throw new IllegalArgumentException("slot must be non-negative");
      }
      hash = fixedBytes(hash, 32, "hash");
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Point point && slot == point.slot && Arrays.equals(hash, point.hash);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(slot) + Arrays.hashCode(hash);
    }
  }

  /** Hard bounds for external snapshot sorting and staging. */
  public record BootstrapLimits(
      long maximumOutputs,
      int maximumChunkOutputs,
      int maximumMergeFanIn,
      long maximumTemporaryBytes) {
    public BootstrapLimits {
      if (maximumOutputs < 0) {
        throw new IllegalArgumentException("maximumOutputs must be non-negative");
      }
      if (maximumChunkOutputs < 1) {
        throw new IllegalArgumentException("maximumChunkOutputs must be positive");
      }
      if (maximumMergeFanIn < 2) {
        throw new IllegalArgumentException("maximumMergeFanIn must be at least two");
      }
      if (maximumTemporaryBytes < 1) {
        throw new IllegalArgumentException("maximumTemporaryBytes must be positive");
      }
    }
  }

  /** A transaction output reference. Transaction-id bytes are owned. */
  public record OutputRef(byte[] transactionId, long index) {
    public OutputRef {
      transactionId = fixedBytes(transactionId, 32, "transactionId");
      if (index < 0) {
        throw new IllegalArgumentException("index must be non-negative");
      }
    }

    @Override
    public byte[] transactionId() {
      return transactionId.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof OutputRef reference
          && index == reference.index
          && Arrays.equals(transactionId, reference.transactionId);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(index) + Arrays.hashCode(transactionId);
    }
  }

  /** One output created by a block, retaining verbatim owned TxOut CBOR. */
  public record CreatedOutput(OutputRef reference, byte[] txOutCbor) {
    public CreatedOutput {
      Objects.requireNonNull(reference, "reference");
      txOutCbor = copyBytes(txOutCbor, "txOutCbor");
    }

    @Override
    public byte[] txOutCbor() {
      return txOutCbor.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof CreatedOutput output
          && reference.equals(output.reference)
          && Arrays.equals(txOutCbor, output.txOutCbor);
    }

    @Override
    public int hashCode() {
      return 31 * reference.hashCode() + Arrays.hashCode(txOutCbor);
    }
  }

  /** The complete, predecessor-linked UTxO delta for one followed block. */
  public record BlockChanges(
      Point point,
      ChainPoint predecessor,
      List<OutputRef> spentOutputs,
      List<CreatedOutput> createdOutputs) {
    public BlockChanges {
      Objects.requireNonNull(point, "point");
      Objects.requireNonNull(predecessor, "predecessor");
      spentOutputs = immutableElements(spentOutputs, "spentOutputs");
      createdOutputs = immutableElements(createdOutputs, "createdOutputs");
    }
  }

  private static <T> List<T> immutableElements(List<T> values, String label) {
    Objects.requireNonNull(values, label);
    for (T value : values) {
      Objects.requireNonNull(value, label + " element");
    }
    return List.copyOf(values);
  }

  private static byte[] fixedBytes(byte[] bytes, int expected, String label) {
    byte[] copy = copyBytes(bytes, label);
    if (copy.length != expected) {
      throw new IllegalArgumentException(
          label + " must be " + expected + " bytes, got " + copy.length);
    }
    return copy;
  }

  private static byte[] copyBytes(byte[] bytes, String label) {
    return Objects.requireNonNull(bytes, label).clone();
  }

  /** The selected create/open mode does not match the filesystem root. */
  public static final class InvalidStoreRootException extends IllegalArgumentException {
    public InvalidStoreRootException(String message) {
      super(message);
    }
  }

  /** Snapshot input or a configured bootstrap bound is invalid. */
  public static final class InvalidBootstrapException extends IllegalArgumentException {
    public InvalidBootstrapException(String message) {
      super(message);
    }

    public InvalidBootstrapException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** A replaced staging inode made automatic cleanup unsafe. */
  public static final class UnsafeCleanupException extends IllegalStateException {
    public UnsafeCleanupException(String message) {
      super(message);
    }

    public UnsafeCleanupException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** On-disk state is missing required metadata or violates a provider invariant. */
  public static final class CorruptStoreException extends IllegalStateException {
    public CorruptStoreException(String message) {
      super(message);
    }

    public CorruptStoreException(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
