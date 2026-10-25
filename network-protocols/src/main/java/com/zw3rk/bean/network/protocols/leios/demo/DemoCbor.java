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
package com.zw3rk.bean.network.protocols.leios.demo;

/**
 * A small <b>lenient</b> CBOR reader for the Leios testnet "demo" wire. The testnet's Haskell node
 * (cborg) encodes integers with <b>fixed-width</b> tokens — {@code encodeWord16}/{@code Word32}
 * always emit the 2-/4-byte form even for small values — which bean's strict, canonical-only {@link
 * com.zw3rk.bean.cbor.CborReader} (correctly) rejects for the on-chain hashing path. The Leios
 * mini-protocol messages are <em>not</em> hashed, so here we deliberately accept any integer width.
 *
 * <p>Encoding back to the testnet uses bean's canonical {@code CborWriter} (cborg's decoders accept
 * canonical input), so this reader exists only for the receive side. Minimal surface: the major
 * types the demo messages use (uint, byte string, definite array/map, bool). PIN-AT-BUILD — the
 * demo wire is a prototype (see {@code lode/research/leios/testnet-wire.md}).
 */
public final class DemoCbor {

  private final byte[] b;
  private int pos;

  public DemoCbor(byte[] bytes) {
    this.b = bytes;
  }

  public DemoCbor(byte[] bytes, int offset) {
    this.b = bytes;
    this.pos = offset;
  }

  public int position() {
    return pos;
  }

  /**
   * A copy of the underlying bytes in {@code [from, to)} — used to preserve verbatim hash inputs.
   */
  public byte[] slice(int from, int to) {
    return java.util.Arrays.copyOfRange(b, from, to);
  }

  /**
   * The CBOR major type of the next item, <b>without</b> consuming it — the one-token lookahead a
   * message whose payload shape changed across testnet respins needs to tell the shapes apart (see
   * {@code DemoLeiosNotify}'s announcement key).
   */
  public int peekMajor() {
    return (b[pos] & 0xFF) >>> 5;
  }

  /** Read a CBOR tag head (major 6), returning the tag number; the tagged item follows. */
  public long readTag() {
    int major = (b[pos] & 0xFF) >>> 5;
    if (major != 6) {
      throw new IllegalStateException("expected tag (major 6) but found major " + major);
    }
    return readArg();
  }

  /** Read an unsigned integer (major 0), accepting any (even non-canonical) width. */
  public long readUInt() {
    int major = (b[pos] & 0xFF) >>> 5;
    if (major != 0) {
      throw new IllegalStateException("expected uint (major 0) but found major " + major);
    }
    return readArg();
  }

  /** Read a definite-length array header; returns the element count. */
  public long readArrayLen() {
    return readContainer(4);
  }

  /** Read a definite-length map header; returns the pair count. */
  public long readMapLen() {
    return readContainer(5);
  }

  /**
   * Skip a definite-length byte string without copying it — for payloads consumed only to advance
   * past them.
   */
  public void skipBytes() {
    int major = (b[pos] & 0xFF) >>> 5;
    if (major != 2) {
      throw new IllegalStateException("expected byte string (major 2) but found major " + major);
    }
    long n = readArg();
    int len = Math.toIntExact(n);
    if (len < 0) {
      throw new IllegalStateException("negative byte string length " + len);
    }
    java.util.Objects.checkFromIndexSize(pos, len, b.length);
    pos += len;
  }

  /** Read a definite-length byte string. */
  public byte[] readBytes() {
    int major = (b[pos] & 0xFF) >>> 5;
    if (major != 2) {
      throw new IllegalStateException("expected byte string (major 2) but found major " + major);
    }
    long n = readArg();
    int len = Math.toIntExact(n);
    byte[] out = new byte[len];
    System.arraycopy(b, pos, out, 0, len);
    pos += len;
    return out;
  }

  /** Read a boolean (CBOR simple false/true). */
  public boolean readBool() {
    int v = b[pos++] & 0xFF;
    return switch (v) {
      case 0xF4 -> false;
      case 0xF5 -> true;
      default ->
          throw new IllegalStateException("expected bool but found 0x" + Integer.toHexString(v));
    };
  }

  /** Consume a break marker (0xFF) if next; used to terminate an indefinite-length container. */
  public boolean tryBreak() {
    if (pos < b.length && (b[pos] & 0xFF) == 0xFF) {
      pos++;
      return true;
    }
    return false;
  }

  private long readContainer(int expectedMajor) {
    int initial = b[pos] & 0xFF;
    int major = initial >>> 5;
    if (major != expectedMajor) {
      throw new IllegalStateException(
          "expected major " + expectedMajor + " but found major " + major);
    }
    if ((initial & 0x1F) == 31) { // indefinite-length container
      pos++;
      return -1;
    }
    return readArg();
  }

  /** Read the head's argument (additional info), any width — no canonical-form check. */
  private long readArg() {
    int initial = b[pos++] & 0xFF;
    int ai = initial & 0x1F;
    if (ai < 24) {
      return ai;
    }
    return switch (ai) {
      case 24 -> b[pos++] & 0xFFL;
      case 25 -> readBE(2);
      case 26 -> readBE(4);
      case 27 -> readBE(8);
      default -> throw new IllegalStateException("unsupported additional info " + ai);
    };
  }

  private long readBE(int n) {
    long v = 0;
    for (int i = 0; i < n; i++) {
      v = (v << 8) | (b[pos++] & 0xFFL);
    }
    return v;
  }
}
