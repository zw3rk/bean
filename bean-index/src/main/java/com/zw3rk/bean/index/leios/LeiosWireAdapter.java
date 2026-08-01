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
package com.zw3rk.bean.index.leios;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.api.LeiosObservationSession;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/** Converts neutral Leios observations into bean-index's normalized storage records. */
public final class LeiosWireAdapter {

  private static final int MAX_TRANSACTION_REFERENCES = 65_536;

  private LeiosWireAdapter() {}

  public static LeiosEb toEb(LeiosObservationSession.Observation observation) {
    LeiosObservationSession.Observation value =
        requireKind(observation, LeiosObservationSession.Kind.ENDORSER_BLOCK);
    long slot = value.slot().orElseThrow(() -> new IllegalArgumentException("EB slot is absent"));
    EbProjection eb = decodeEb(value.payloadCbor());
    return new LeiosEb(
        value.objectId(),
        slot,
        slot,
        eb.txHashes().size(),
        eb.totalTxBytes(),
        value.payloadCbor());
  }

  public static LeiosEbTxRefs toEbTxRefs(LeiosObservationSession.Observation observation) {
    LeiosObservationSession.Observation value =
        requireKind(observation, LeiosObservationSession.Kind.ENDORSER_BLOCK);
    return new LeiosEbTxRefs(value.objectId(), decodeEb(value.payloadCbor()).txHashes());
  }

  public static LeiosVote toVote(LeiosObservationSession.Observation observation) {
    LeiosObservationSession.Observation value =
        requireKind(observation, LeiosObservationSession.Kind.VOTE);
    VoteProjection vote = decodeVote(value.payloadCbor());
    if (!Arrays.equals(value.objectId(), vote.ebHash())) {
      throw new IllegalArgumentException("vote object id does not match its encoded EB hash");
    }
    return new LeiosVote(
        value.objectId(),
        vote.voter(),
        value.slot().orElse(0L),
        vote.signature(),
        value.payloadCbor());
  }

  public static byte[] voterKey(long voterId) {
    if (voterId < 0) {
      throw new IllegalArgumentException("voterId must be non-negative: " + voterId);
    }
    return ByteBuffer.allocate(Long.BYTES).putLong(voterId).array();
  }

  public static LeiosDecodeRate toDecodeRate(byte[] ebHash, int decodedTxs, int totalTxs) {
    return new LeiosDecodeRate(ebHash, decodedTxs, totalTxs);
  }

  private static EbProjection decodeEb(byte[] payload) {
    CborReader reader = reader(payload);
    long count = reader.readMapHeader();
    if (count < 0 || count > MAX_TRANSACTION_REFERENCES) {
      throw new IllegalArgumentException(
          "EB transaction reference count must be definite and at most "
              + MAX_TRANSACTION_REFERENCES);
    }
    List<byte[]> hashes = new ArrayList<>(Math.toIntExact(count));
    long totalBytes = 0;
    for (long index = 0; index < count; index++) {
      hashes.add(exactBytes(reader, 32, "transaction hash"));
      totalBytes = Math.addExact(totalBytes, reader.readUInt());
    }
    requireComplete(reader);
    return new EbProjection(hashes, totalBytes);
  }

  private static VoteProjection decodeVote(byte[] payload) {
    CborReader reader = reader(payload);
    long elements = reader.readArrayHeader();
    long tag = reader.readUInt();
    VoteProjection vote;
    if (tag == 0) {
      if (elements != 5) {
        throw new IllegalArgumentException("persistent vote must have five elements");
      }
      exactBytes(reader, 8, "election id");
      long voterId = reader.readUInt();
      if (voterId > 0xFFFFL) {
        throw new IllegalArgumentException("persistent voter id must be a word16");
      }
      vote =
          new VoteProjection(
              voterKey(voterId),
              exactBytes(reader, 32, "endorser block hash"),
              exactBytes(reader, 48, "vote signature"));
    } else if (tag == 1) {
      if (elements != 6) {
        throw new IllegalArgumentException("non-persistent vote must have six elements");
      }
      exactBytes(reader, 8, "election id");
      byte[] poolId = exactBytes(reader, 28, "pool id");
      exactBytes(reader, 48, "eligibility signature");
      vote =
          new VoteProjection(
              poolId,
              exactBytes(reader, 32, "endorser block hash"),
              exactBytes(reader, 48, "vote signature"));
    } else {
      throw new IllegalArgumentException("unknown Leios vote variant " + tag);
    }
    requireComplete(reader);
    return vote;
  }

  private static CborReader reader(byte[] payload) {
    Objects.requireNonNull(payload, "payload");
    if (payload.length == 0) {
      throw new IllegalArgumentException("payload is empty");
    }
    return new CborReader(MemorySegment.ofArray(payload));
  }

  private static byte[] exactBytes(CborReader reader, int size, String description) {
    byte[] bytes = reader.readByteString().toArray(ValueLayout.JAVA_BYTE);
    if (bytes.length != size) {
      throw new IllegalArgumentException(description + " must be " + size + " bytes");
    }
    return bytes;
  }

  private static void requireComplete(CborReader reader) {
    if (reader.hasRemaining()) {
      throw new IllegalArgumentException("trailing bytes after Leios observation payload");
    }
  }

  private static LeiosObservationSession.Observation requireKind(
      LeiosObservationSession.Observation observation, LeiosObservationSession.Kind expected) {
    LeiosObservationSession.Observation value =
        Objects.requireNonNull(observation, "observation");
    if (value.kind() != expected) {
      throw new IllegalArgumentException(
          "expected " + expected + " observation, found " + value.kind());
    }
    return value;
  }

  private record EbProjection(List<byte[]> txHashes, long totalTxBytes) {
    private EbProjection {
      txHashes = List.copyOf(txHashes);
    }
  }

  private record VoteProjection(byte[] voter, byte[] ebHash, byte[] signature) {}
}
