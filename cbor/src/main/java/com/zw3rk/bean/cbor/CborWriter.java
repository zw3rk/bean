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
package com.zw3rk.bean.cbor;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * A CBOR encoder that writes every data-item head in the canonical shortest form (RFC 8949 §4.2.1),
 * which is what Cardano's hashes depend on. It does <em>not</em> reorder or de-duplicate map keys —
 * a streaming writer cannot, since the caller supplies the pairs after the header. Callers that
 * need canonical map encoding must therefore write keys in canonical (ascending) order themselves
 * (as the Conway codecs do); this class guarantees only canonical <em>heads</em>.
 *
 * <p>The writer accumulates into a growable byte array; {@link #toByteArray()} snapshots the
 * result. Methods are fluent so encoders can be written linearly.
 *
 * <p>A writer made by {@link #streaming} instead hands its buffer to an {@link OutputStream}
 * whenever it fills, so an arbitrarily large document is produced in constant memory (plus the
 * largest single item written). The bytes are identical to the buffered form.
 */
public final class CborWriter {

  private byte[] buf;
  private int len;

  /** Where a full buffer is flushed to; {@code null} for the accumulating form. */
  private final OutputStream sink;

  public CborWriter() {
    this(64);
  }

  public CborWriter(int initialCapacity) {
    buf = new byte[Math.max(16, initialCapacity)];
    sink = null;
  }

  private CborWriter(OutputStream sink, int bufferBytes) {
    buf = new byte[Math.max(16, bufferBytes)];
    this.sink = Objects.requireNonNull(sink, "sink");
  }

  /**
   * A writer that flushes to {@code sink} each time its {@code bufferBytes} buffer fills (it grows
   * only to hold one item larger than that). Call {@link #flush()} after the last item. {@link
   * #toByteArray()} and {@link #writeTo(CborWriter)} are not available on it. An I/O failure
   * surfaces as an {@link UncheckedIOException}.
   */
  public static CborWriter streaming(OutputStream sink, int bufferBytes) {
    return new CborWriter(sink, bufferBytes);
  }

  /** Hand every buffered byte to the sink of a {@link #streaming} writer; a no-op otherwise. */
  public void flush() {
    if (sink == null) {
      return;
    }
    try {
      sink.write(buf, 0, len);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    len = 0;
  }

  /** Write an unsigned integer (major type 0) in canonical shortest form. */
  public CborWriter writeUInt(long value) {
    writeTypeAndArgument(0, value);
    return this;
  }

  /** Write a signed integer: non-negative as major 0, negative as major 1. */
  public CborWriter writeInt(long value) {
    if (value >= 0) {
      writeTypeAndArgument(0, value);
    } else {
      writeTypeAndArgument(1, -1L - value);
    }
    return this;
  }

  /**
   * Write an arbitrary-precision integer in the canonical form used by cborg / cardano-binary's
   * {@code encodeInteger}: values in {@code [0, 2^64-1]} as a major-type-0 uint, values in {@code
   * [-2^64, -1]} as a major-type-1 nint, and anything beyond {@code ±2^64} as a bignum — tag 2
   * (positive) or tag 3 (negative) wrapping the minimal big-endian magnitude byte string. This
   * matches how Cardano serializes {@code Integer} (e.g. native-asset quantities), so the bytes are
   * identical to the reference encoder.
   */
  public CborWriter writeInteger(BigInteger value) {
    if (value.signum() >= 0) {
      if (value.bitLength() <= 64) { // fits in an unsigned 64-bit argument
        writeTypeAndArgument(0, value.longValue());
      } else {
        writeTag(2);
        writeBytes(unsignedBigEndian(value));
      }
    } else {
      // A value in [-2^63, -1] needs no BigInteger arithmetic: -1 - value fits a signed long.
      if (value.bitLength() <= 63) {
        writeTypeAndArgument(1, -1L - value.longValue());
      } else {
        BigInteger m = value.negate().subtract(BigInteger.ONE); // -1 - value = |value| - 1, >= 0
        if (m.bitLength() <= 64) {
          writeTypeAndArgument(1, m.longValue());
        } else {
          writeTag(3);
          writeBytes(unsignedBigEndian(m));
        }
      }
    }
    return this;
  }

  /**
   * The minimal big-endian magnitude of a non-negative {@link BigInteger} (no sign/leading byte).
   */
  private static byte[] unsignedBigEndian(BigInteger n) {
    byte[] twos = n.toByteArray(); // big-endian two's complement; for n>0 may carry a leading 0x00
    int start = 0;
    while (start < twos.length - 1 && twos[start] == 0) {
      start++;
    }
    return start == 0 ? twos : Arrays.copyOfRange(twos, start, twos.length);
  }

  /** Write a byte string (major type 2). */
  /**
   * Write only a byte-string head (major type 2) for {@code length} payload bytes, in canonical
   * shortest form — for a caller that emits the payload itself (e.g. a streamed section whose
   * bytes are staged elsewhere). Pairs with {@link #writeBytes(byte[])}: {@code
   * writeByteStringHeader(b.length)} followed by the raw {@code b} encodes exactly {@code
   * writeBytes(b)}.
   */
  public CborWriter writeByteStringHeader(long length) {
    writeTypeAndArgument(2, length);
    return this;
  }

  public CborWriter writeBytes(byte[] bytes) {
    writeTypeAndArgument(2, bytes.length);
    writeRaw(bytes);
    return this;
  }

  /** Write a byte string (major type 2) from a memory segment (copied straight into the buffer). */
  public CborWriter writeBytes(MemorySegment segment) {
    int n;
    try {
      n = Math.toIntExact(segment.byteSize());
    } catch (ArithmeticException e) {
      throw new CborException("byte string segment too large");
    }
    writeTypeAndArgument(2, n);
    ensure(n);
    MemorySegment.copy(segment, ValueLayout.JAVA_BYTE, 0, buf, len, n); // no intermediate array
    len += n;
    return this;
  }

  /** Write a UTF-8 text string (major type 3). */
  public CborWriter writeText(String text) {
    byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
    writeTypeAndArgument(3, utf8.length);
    writeRaw(utf8);
    return this;
  }

  /** Write a definite-length array header (major type 4). */
  public CborWriter writeArrayHeader(long length) {
    writeTypeAndArgument(4, length);
    return this;
  }

  /** Begin an indefinite-length array; terminate with {@link #writeBreak()}. */
  public CborWriter beginIndefiniteArray() {
    put((byte) 0x9F);
    return this;
  }

  /** Write a definite-length map header (major type 5). */
  public CborWriter writeMapHeader(long pairs) {
    writeTypeAndArgument(5, pairs);
    return this;
  }

  /** Begin an indefinite-length map; terminate with {@link #writeBreak()}. */
  public CborWriter beginIndefiniteMap() {
    put((byte) 0xBF);
    return this;
  }

  /** Write the break marker (0xFF) terminating an indefinite-length item. */
  public CborWriter writeBreak() {
    put((byte) 0xFF);
    return this;
  }

  /** Write a tag (major type 6). */
  public CborWriter writeTag(long tag) {
    writeTypeAndArgument(6, tag);
    return this;
  }

  /** Write a boolean simple value. */
  public CborWriter writeBool(boolean value) {
    put((byte) (value ? 0xF5 : 0xF4));
    return this;
  }

  /** Write the null simple value. */
  public CborWriter writeNull() {
    put((byte) 0xF6);
    return this;
  }

  /**
   * Write a 32-bit float (major type 7, {@code 0xFA} + 4 big-endian bytes). This is cborg's
   * {@code encodeFloat} exactly (cborg 0.2.10.0 {@code Codec.CBOR.Encoding}: {@code encodeFloat
   * = Encoding . TkFloat32} — always 32-bit, never shortest-form), hence what cardano-ledger's
   * {@code EncCBOR Float} (e.g. {@code LogWeight} in {@code NonMyopic} likelihoods) emits.
   */
  public CborWriter writeFloat(float value) {
    put((byte) 0xFA);
    putInt(Float.floatToIntBits(value));
    return this;
  }

  /**
   * Embed pre-encoded CBOR as a tag-24 byte string (CBOR-in-CBOR). The bytes are stored verbatim so
   * a consumer can hash them exactly.
   */
  public CborWriter writeCborInCbor(byte[] innerCbor) {
    writeTag(24);
    writeBytes(innerCbor);
    return this;
  }

  /** Append pre-encoded CBOR verbatim (e.g. to embed a header as a bare item). */
  public CborWriter writeEncoded(byte[] rawCbor) {
    writeRaw(rawCbor);
    return this;
  }

  /**
   * Append this writer's buffered bytes to {@code destination} without copying through an
   * intermediate array (shared-pair splicing). Returns the destination.
   */
  public CborWriter writeTo(CborWriter destination) {
    Objects.requireNonNull(destination, "destination");
    requireBuffered();
    destination.requireBuffered();
    destination.ensure(len);
    System.arraycopy(buf, 0, destination.buf, destination.len, len);
    destination.len += len;
    return destination;
  }

  /**
   * Write a hex string as a CBOR byte string, decoding the digits directly into the buffer. The
   * whole string is validated up front so invalid hex never leaves a partial byte-string header
   * behind.
   */
  public CborWriter writeHexBytes(String hex) {
    Objects.requireNonNull(hex, "hex");
    if ((hex.length() & 1) != 0) {
      throw new IllegalArgumentException("Odd-length hex string");
    }
    for (int i = 0, n = hex.length(); i < n; i++) {
      if (hexNibble(hex.charAt(i)) < 0) {
        throw new IllegalArgumentException("Invalid hex digit at index " + i);
      }
    }
    int byteLen = hex.length() >>> 1;
    writeTypeAndArgument(2, byteLen);
    ensure(byteLen);
    for (int i = 0, n = hex.length(); i < n; i += 2) {
      buf[len++] = (byte) ((hexNibble(hex.charAt(i)) << 4) | hexNibble(hex.charAt(i + 1)));
    }
    return this;
  }

  private static int hexNibble(char c) {
    if (c >= '0' && c <= '9') {
      return c - '0';
    }
    if (c >= 'a' && c <= 'f') {
      return c - 'a' + 10;
    }
    if (c >= 'A' && c <= 'F') {
      return c - 'A' + 10;
    }
    return -1;
  }

  /**
   * Encode a CBOR data-item head: the 3-bit major type in the high bits of the initial byte,
   * followed by its argument in the canonical shortest form. The argument is treated as an unsigned
   * 64-bit value (so {@code -1L} encodes as 2^64-1). Shared by every major type.
   */
  private void writeTypeAndArgument(int major, long arg) {
    int hi = major << 5;
    if (Long.compareUnsigned(arg, 24L) < 0) {
      put((byte) (hi | (int) arg));
    } else if (Long.compareUnsigned(arg, 0xFFL) <= 0) {
      put((byte) (hi | 24));
      put((byte) arg);
    } else if (Long.compareUnsigned(arg, 0xFFFFL) <= 0) {
      put((byte) (hi | 25));
      putShort((short) arg);
    } else if (Long.compareUnsigned(arg, 0xFFFFFFFFL) <= 0) {
      put((byte) (hi | 26));
      putInt((int) arg);
    } else {
      put((byte) (hi | 27));
      putLong(arg);
    }
  }

  /** Snapshot the encoded bytes. */
  public byte[] toByteArray() {
    requireBuffered();
    return Arrays.copyOf(buf, len);
  }

  /** Number of bytes written so far (for a {@link #streaming} writer: still buffered). */
  public int size() {
    return len;
  }

  // ----- internal growable-buffer primitives (big-endian) -----

  private void writeRaw(byte[] bytes) {
    ensure(bytes.length);
    System.arraycopy(bytes, 0, buf, len, bytes.length);
    len += bytes.length;
  }

  /**
   * The largest array the JVM allocates: a few header words below {@code Integer.MAX_VALUE}, which
   * HotSpot refuses with "Requested array size exceeds VM limit" (an {@code OutOfMemoryError}, not
   * a {@code CborException}).
   */
  static final int MAX_BUFFER = Integer.MAX_VALUE - 8;

  private void requireBuffered() {
    if (sink != null) {
      throw new IllegalStateException("a streaming CborWriter keeps no whole document");
    }
  }

  private void ensure(int n) {
    long required = (long) len + n; // widen so the comparison cannot overflow int
    if (sink != null && required > buf.length) {
      flush(); // everything buffered is final: nothing is ever patched after the fact
      required = n;
    }
    if (required > buf.length) {
      buf = Arrays.copyOf(buf, grownCapacity(buf.length, required));
    }
  }

  /**
   * The capacity to grow a buffer of {@code current} bytes to so it holds {@code required}:
   * double it, but never past {@link #MAX_BUFFER}. Doubling a buffer past 1 GiB used to ask for
   * {@code Integer.MAX_VALUE} bytes, which the JVM cannot allocate, so a payload between 1 and 2
   * GiB failed although it fit (a mainnet accounting checkpoint section, GL11).
   *
   * @throws CborException when {@code required} exceeds {@link #MAX_BUFFER}
   */
  static int grownCapacity(int current, long required) {
    if (required > MAX_BUFFER) {
      throw new CborException("CBOR buffer would exceed " + MAX_BUFFER + " bytes");
    }
    return (int) Math.min(MAX_BUFFER, Math.max(required, (long) current * 2));
  }

  private void put(byte b) {
    ensure(1);
    buf[len++] = b;
  }

  private void putShort(short v) {
    ensure(2);
    buf[len++] = (byte) (v >>> 8);
    buf[len++] = (byte) v;
  }

  private void putInt(int v) {
    ensure(4);
    buf[len++] = (byte) (v >>> 24);
    buf[len++] = (byte) (v >>> 16);
    buf[len++] = (byte) (v >>> 8);
    buf[len++] = (byte) v;
  }

  private void putLong(long v) {
    ensure(8);
    for (int shift = 56; shift >= 0; shift -= 8) {
      buf[len++] = (byte) (v >>> shift);
    }
  }
}
