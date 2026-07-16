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
package com.zw3rk.bean.crypto;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

/**
 * The shared base of the <b>ContentIdentity</b> value types ({@link Hash28}, {@link Hash32}, {@link
 * BytesKey}, {@link TxId}, {@link BlockId}). It wraps an immutable {@code byte[]} as a safe,
 * content-addressed value: the array is <em>defensively copied on the way in</em> and <em>never
 * exposed by reference</em> (only {@link #toBytes()} / {@link #copyInto} / {@link #byteAt} — all
 * copies or single reads). {@code hashCode} is content-based and cached once at construction (the
 * whole point — the 2026-07-15 review's IMM-01/E2 finding: {@code byte[]}-keyed maps using
 * reference equality, and mutable arrays that silently corrupt a live map key).
 *
 * <p><b>Why a class, not a {@code record}:</b> a record cannot hold the cached-hash field, and a
 * {@code byte[]} record component defaults to identity {@code equals}/{@code hashCode} — exactly
 * the bug. This mirrors {@code storage.HashKey}, but with the <em>safety</em> tradeoff instead of
 * the <em>performance</em> one: {@code HashKey} borrows its array (zero-copy on a hot lookup path);
 * these types clone it (so a caller can never mutate a live key or read the backing store).
 *
 * <p><b>Type-exact equality:</b> {@link #equals} requires {@code getClass()} to match, so two
 * distinct identity types that happen to carry the same 32 bytes (a {@link Hash32}, a {@link TxId}
 * and a {@link BlockId}) are <em>never</em> equal — a {@link BlockId} cannot be silently used where
 * a {@link TxId} is expected as a map key. The class is a {@code sealed} package-private
 * implementation detail; consumers use the concrete public subtypes.
 */
abstract sealed class ContentBytes permits Hash28, Hash32, BytesKey, TxId, BlockId {

  private static final HexFormat HEX = HexFormat.of();

  /** Immutable content. Cloned at construction; never handed out by reference. */
  private final byte[] bytes;

  /** {@link Arrays#hashCode} computed once — the caching contract (never recomputed per lookup). */
  private final int cachedHash;

  /**
   * Fixed-length construction (the hash types): validate the length, then defensively copy.
   *
   * @param input the source bytes (borrowed only for the copy — the caller may mutate it
   *     afterwards)
   * @param exactLength the required length in bytes
   * @param typeName the concrete type name, for a precise validation message
   */
  ContentBytes(byte[] input, int exactLength, String typeName) {
    Objects.requireNonNull(input, () -> typeName + " bytes must not be null");
    if (input.length != exactLength) {
      throw new IllegalArgumentException(
          typeName + " requires exactly " + exactLength + " bytes, got " + input.length);
    }
    this.bytes = input.clone();
    this.cachedHash = Arrays.hashCode(this.bytes);
  }

  /**
   * Any-length construction ({@link BytesKey}): defensively copy, no length constraint.
   *
   * @param input the source bytes (borrowed only for the copy)
   * @param typeName the concrete type name, for the null message
   */
  ContentBytes(byte[] input, String typeName) {
    Objects.requireNonNull(input, () -> typeName + " bytes must not be null");
    this.bytes = input.clone();
    this.cachedHash = Arrays.hashCode(this.bytes);
  }

  /** The content length in bytes. */
  public final int length() {
    return bytes.length;
  }

  /** The byte at {@code index} (a single read — never exposes the backing array). */
  public final byte byteAt(int index) {
    return bytes[index];
  }

  /**
   * A fresh copy of the content. A new array is allocated on every call, so a caller can never
   * mutate the backing store.
   */
  public final byte[] toBytes() {
    return bytes.clone();
  }

  /**
   * Copy the content into {@code dst} at {@code offset} (a bulk read for zero-allocation consumers,
   * e.g. writing a key into an mmap'd buffer). Bounds are enforced by {@link System#arraycopy}.
   */
  public final void copyInto(byte[] dst, int offset) {
    System.arraycopy(bytes, 0, dst, offset, bytes.length);
  }

  /** The lowercase hex of the content — for logs, diagnostics and hex round-tripping. */
  public final String toHex() {
    return HEX.formatHex(bytes);
  }

  /** Content-based, cached — the whole reason this is a class and not a {@code byte[]} record. */
  @Override
  public final int hashCode() {
    return cachedHash;
  }

  /** Type-exact content equality: distinct identity types are never equal (see the class doc). */
  @Override
  public final boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (o == null || getClass() != o.getClass()) {
      return false;
    }
    return Arrays.equals(bytes, ((ContentBytes) o).bytes);
  }

  /** e.g. {@code TxId(bddd…2319)} — the concrete type name plus the content hex. */
  @Override
  public final String toString() {
    return getClass().getSimpleName() + "(" + toHex() + ")";
  }
}
