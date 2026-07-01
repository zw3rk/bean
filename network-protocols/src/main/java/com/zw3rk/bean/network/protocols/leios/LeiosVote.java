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

/**
 * CIP-0164 Appendix B {@code leios_vote = [ slot_no, endorser_block_hash, voter_id, signature ]}.
 */
public record LeiosVote(long slot, byte[] endorserBlockHash, long voterId, byte[] voteSignature) {

  public LeiosVote {
    if (slot < 0) {
      throw new IllegalArgumentException("slot must be non-negative: " + slot);
    }
    if (voterId < 0) {
      throw new IllegalArgumentException("voterId must be non-negative: " + voterId);
    }
    endorserBlockHash = LeiosCbor.requireHash32(endorserBlockHash, "endorserBlockHash");
    voteSignature = LeiosCbor.requireSignature(voteSignature, "voteSignature");
  }

  @Override
  public byte[] endorserBlockHash() {
    return endorserBlockHash.clone();
  }

  @Override
  public byte[] voteSignature() {
    return voteSignature.clone();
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
        .writeUInt(voterId)
        .writeBytes(voteSignature);
  }

  public static LeiosVote decode(byte[] bytes) {
    return decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  public static LeiosVote decode(CborReader r) {
    long arity = r.readArrayHeader();
    LeiosCbor.requireArity(arity, 4, "leios_vote");
    return new LeiosVote(
        r.readUInt(),
        r.readByteString().toArray(ValueLayout.JAVA_BYTE),
        r.readUInt(),
        r.readByteString().toArray(ValueLayout.JAVA_BYTE));
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof LeiosVote that
        && slot == that.slot
        && voterId == that.voterId
        && Arrays.equals(endorserBlockHash, that.endorserBlockHash)
        && Arrays.equals(voteSignature, that.voteSignature);
  }

  @Override
  public int hashCode() {
    int h = Long.hashCode(slot);
    h = 31 * h + Arrays.hashCode(endorserBlockHash);
    h = 31 * h + Long.hashCode(voterId);
    return 31 * h + Arrays.hashCode(voteSignature);
  }
}
