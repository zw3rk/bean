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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;

/** CIP-0164 Appendix B {@code leios_certificate}. */
public record LeiosCertificate(
    long slot, byte[] endorserBlockHash, byte[] signers, byte[] aggregatedSignature) {

  public LeiosCertificate {
    if (slot < 0) {
      throw new IllegalArgumentException("slot must be non-negative: " + slot);
    }
    endorserBlockHash = LeiosCbor.requireHash32(endorserBlockHash, "endorserBlockHash");
    signers = LeiosCbor.copyBytes(signers, "signers");
    aggregatedSignature = LeiosCbor.requireSignature(aggregatedSignature, "aggregatedSignature");
  }

  @Override
  public byte[] endorserBlockHash() {
    return endorserBlockHash.clone();
  }

  @Override
  public byte[] signers() {
    return signers.clone();
  }

  @Override
  public byte[] aggregatedSignature() {
    return aggregatedSignature.clone();
  }

  public byte[] encode() {
    CborWriter w = new CborWriter();
    encode(w);
    return w.toByteArray();
  }

  public void encode(CborWriter w) {
    w.writeArrayHeader(4)
        .writeUInt(slot)
        .writeBytes(endorserBlockHash)
        .writeBytes(signers)
        .writeBytes(aggregatedSignature);
  }

  public static LeiosCertificate decode(byte[] bytes) {
    return decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  public static LeiosCertificate decode(CborReader r) {
    long arity = r.readArrayHeader();
    LeiosCbor.requireArity(arity, 4, "leios_certificate");
    return new LeiosCertificate(
        r.readUInt(),
        r.readByteString().toArray(ValueLayout.JAVA_BYTE),
        r.readByteString().toArray(ValueLayout.JAVA_BYTE),
        r.readByteString().toArray(ValueLayout.JAVA_BYTE));
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof LeiosCertificate that
        && slot == that.slot
        && Arrays.equals(endorserBlockHash, that.endorserBlockHash)
        && Arrays.equals(signers, that.signers)
        && Arrays.equals(aggregatedSignature, that.aggregatedSignature);
  }

  @Override
  public int hashCode() {
    int h = Long.hashCode(slot);
    h = 31 * h + Arrays.hashCode(endorserBlockHash);
    h = 31 * h + Arrays.hashCode(signers);
    return 31 * h + Arrays.hashCode(aggregatedSignature);
  }
}
