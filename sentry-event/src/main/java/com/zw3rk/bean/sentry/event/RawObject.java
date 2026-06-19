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
package com.zw3rk.bean.sentry.event;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.HexFormat;

/**
 * A raw binary artifact captured off the wire — a transaction or block's CBOR — stored once by
 * content hash and referenced from events by {@link #key()} (lode/plan/bean-sentry-design.md §6,
 * §13). The edge spools these verbatim; the central object store dedups by content address.
 *
 * <p><b>Note:</b> {@link #sha256()} and {@link #bytes()} return the internal arrays by reference
 * (defensively copied on construction); callers must not mutate them.
 */
public record RawObject(Kind kind, byte[] sha256, byte[] bytes) {

  /** The kind of artifact, which selects the object-store prefix. */
  public enum Kind {
    TX,
    BLOCK,
    HEADER
  }

  public RawObject {
    sha256 = sha256.clone();
    bytes = bytes.clone();
  }

  /** Content-addressed object key, e.g. {@code tx/<sha256-hex>.cbor}. */
  public String key() {
    return kind.name().toLowerCase() + "/" + HexFormat.of().formatHex(sha256) + ".cbor";
  }

  /** A {@code local-spool://}-scheme reference for an artifact not yet uploaded. */
  public String localRef() {
    return "local-spool://" + key();
  }

  /** Encode as CBOR {@code [kindOrdinal, sha256, bytes]} — the on-spool form for the raw queue. */
  public byte[] toCbor() {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(kind.ordinal())
        .writeBytes(sha256)
        .writeBytes(bytes)
        .toByteArray();
  }

  /** Decode the {@link #toCbor()} form. */
  public static RawObject fromCbor(byte[] cbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    if (r.readArrayHeader() != 3) {
      throw new IllegalArgumentException("RawObject: expected a 3-element array");
    }
    Kind kind = Kind.values()[(int) r.readUInt()];
    byte[] sha = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    byte[] bytes = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    return new RawObject(kind, sha, bytes);
  }
}
