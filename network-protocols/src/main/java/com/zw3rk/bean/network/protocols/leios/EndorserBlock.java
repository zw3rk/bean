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
package com.zw3rk.bean.network.protocols.leios;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * CIP-0164 Appendix B {@code endorser_block = [ transaction_references : omap<hash32,uint16> ]}.
 *
 * <p>The map is emitted in the caller-supplied order. Duplicate transaction hashes are rejected so
 * the Java value preserves the CDDL omap uniqueness rule.
 */
public record EndorserBlock(List<TxRef> references, byte[] rawCbor) {

  public record TxRef(byte[] txHash, long txSize) {
    public TxRef {
      txHash = LeiosCbor.requireHash32(txHash, "txHash");
      LeiosCbor.requireUInt16(txSize, "txSize");
    }

    @Override
    public byte[] txHash() {
      return txHash.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof TxRef that
          && txSize == that.txSize
          && Arrays.equals(txHash, that.txHash);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(txSize) + Arrays.hashCode(txHash);
    }
  }

  public EndorserBlock(List<TxRef> references) {
    this(references, null);
  }

  public EndorserBlock {
    references = List.copyOf(references);
    Set<String> seen = new HashSet<>();
    HexFormat hex = HexFormat.of();
    for (TxRef ref : references) {
      if (!seen.add(hex.formatHex(ref.txHash()))) {
        throw new IllegalArgumentException("duplicate endorser-block tx reference");
      }
    }
    rawCbor = rawCbor == null ? null : rawCbor.clone();
  }

  @Override
  public byte[] rawCbor() {
    return rawCbor == null ? null : rawCbor.clone();
  }

  public int referenceCount() {
    return references.size();
  }

  public long totalTxBytes() {
    long sum = 0;
    for (TxRef ref : references) {
      sum += ref.txSize();
    }
    return sum;
  }

  public byte[] id() {
    return Blake2b.hash256(encode());
  }

  public byte[] encode() {
    if (rawCbor != null) {
      return rawCbor.clone();
    }
    return encodeCanonical();
  }

  public byte[] encodeCanonical() {
    CborWriter w = new CborWriter();
    encode(w);
    return w.toByteArray();
  }

  public void encode(CborWriter w) {
    w.writeArrayHeader(1).writeMapHeader(references.size());
    for (TxRef ref : references) {
      w.writeBytes(ref.txHash());
      w.writeUInt(ref.txSize());
    }
  }

  public static EndorserBlock decode(byte[] bytes) {
    return decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  public static EndorserBlock decode(CborReader r) {
    long start = r.position();
    long arity = r.readArrayHeader();
    LeiosCbor.requireArity(arity, 1, "endorser_block");
    long pairs = r.readMapHeader();
    if (pairs < 0) {
      throw new CborException("indefinite-length endorser_block map is not supported");
    }
    if (pairs > LeiosCbor.MAX_LIST_ITEMS) {
      throw new ProtocolException("endorser_block map too large: " + pairs);
    }
    List<TxRef> refs = new ArrayList<>((int) pairs);
    for (long i = 0; i < pairs; i++) {
      byte[] hash = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
      long size = r.readUInt();
      refs.add(new TxRef(hash, size));
    }
    return new EndorserBlock(refs, r.copyBytes(start, r.position()));
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof EndorserBlock that && references.equals(that.references);
  }

  @Override
  public int hashCode() {
    return references.hashCode();
  }
}
