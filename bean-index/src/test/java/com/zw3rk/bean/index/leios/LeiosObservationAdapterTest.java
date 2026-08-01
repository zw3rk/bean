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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.api.LeiosObservationSession;
import java.nio.ByteBuffer;
import java.util.OptionalInt;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

final class LeiosObservationAdapterTest {

  @Test
  void convertsNeutralEndorserBlockAndVoteObservations() {
    byte[] ebHash = filled(32, 0x33);
    byte[] firstTx = filled(32, 0x11);
    byte[] secondTx = filled(32, 0x22);
    byte[] ebCbor = endorserBlock(firstTx, 123L, secondTx, 456L);
    LeiosObservationSession.Observation eb =
        observation(
            LeiosObservationSession.Kind.ENDORSER_BLOCK, OptionalLong.of(42L), ebHash, ebCbor);

    LeiosEb indexedEb = LeiosWireAdapter.toEb(eb);
    LeiosEbTxRefs refs = LeiosWireAdapter.toEbTxRefs(eb);

    assertArrayEquals(ebHash, indexedEb.ebHash());
    assertEquals(42L, indexedEb.slot());
    assertEquals(2, indexedEb.txRefCount());
    assertEquals(579L, indexedEb.totalTxBytes());
    assertArrayEquals(ebCbor, indexedEb.rawBytes());
    assertEquals(2, refs.size());
    assertArrayEquals(firstTx, refs.txHashes().get(0));
    assertArrayEquals(secondTx, refs.txHashes().get(1));

    byte[] signature = filled(48, 0x55);
    byte[] voteCbor = persistentVote(7, ebHash, signature);
    LeiosVote indexedVote =
        LeiosWireAdapter.toVote(
            observation(LeiosObservationSession.Kind.VOTE, OptionalLong.empty(), ebHash, voteCbor));

    assertArrayEquals(ebHash, indexedVote.ebHash());
    assertArrayEquals(ByteBuffer.allocate(Long.BYTES).putLong(7L).array(), indexedVote.voter());
    assertEquals(0L, indexedVote.slot());
    assertArrayEquals(signature, indexedVote.signature());
    assertArrayEquals(voteCbor, indexedVote.rawBytes());
  }

  @Test
  void followerIndexesOnlyNeutralObservations() {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    LeiosEbFollower follower = new LeiosEbFollower(index, "localhost", 1, 2L, 1_000L);
    byte[] ebHash = filled(32, 0x33);
    byte[] ebCbor = endorserBlock(filled(32, 0x11), 123L, filled(32, 0x22), 456L);

    follower.acceptObservation(
        observation(
            LeiosObservationSession.Kind.ENDORSER_BLOCK, OptionalLong.of(42L), ebHash, ebCbor));
    follower.acceptObservation(
        observation(
            LeiosObservationSession.Kind.VOTE,
            OptionalLong.empty(),
            ebHash,
            persistentVote(7, ebHash, filled(48, 0x55))));

    assertEquals(42L, index.ebByHash(ebHash).orElseThrow().slot());
    assertEquals(2, index.ebTxRefs(ebHash).orElseThrow().size());
    assertEquals(2, index.decodeRate(ebHash).orElseThrow().decodedTxs());
    assertEquals(1, index.votesByEb(ebHash).size());
  }

  @Test
  void followerPreservesPartialFetchCountsFromNeutralObservations() {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    LeiosEbFollower follower = new LeiosEbFollower(index, "localhost", 1, 2L, 1_000L);
    byte[] ebHash = filled(32, 0x33);
    byte[] ebCbor = endorserBlock(filled(32, 0x11), 123L, filled(32, 0x22), 456L);

    follower.acceptObservation(
        observation(
            LeiosObservationSession.Kind.ENDORSER_BLOCK,
            OptionalLong.of(42L),
            ebHash,
            OptionalInt.of(1),
            ebCbor));

    assertEquals(1, index.decodeRate(ebHash).orElseThrow().decodedTxs());
    assertEquals(2, index.decodeRate(ebHash).orElseThrow().totalTxs());
  }

  private static LeiosObservationSession.Observation observation(
      LeiosObservationSession.Kind kind, OptionalLong slot, byte[] objectId, byte[] payload) {
    return observation(
        kind,
        slot,
        objectId,
        kind == LeiosObservationSession.Kind.ENDORSER_BLOCK
            ? OptionalInt.of(2)
            : OptionalInt.empty(),
        payload);
  }

  private static LeiosObservationSession.Observation observation(
      LeiosObservationSession.Kind kind,
      OptionalLong slot,
      byte[] objectId,
      OptionalInt fetchedTransactionCount,
      byte[] payload) {
    return new LeiosObservationSession.Observation(
        LeiosObservationSession.EXPERIMENTAL_VERSION,
        kind,
        slot,
        objectId,
        LeiosObservationSession.Encoding.CANONICAL_REENCODED,
        fetchedTransactionCount,
        payload);
  }

  private static byte[] endorserBlock(
      byte[] firstHash, long firstSize, byte[] secondHash, long secondSize) {
    CborWriter writer = new CborWriter();
    writer.writeMapHeader(2);
    writer.writeBytes(firstHash);
    writer.writeUInt(firstSize);
    writer.writeBytes(secondHash);
    writer.writeUInt(secondSize);
    return writer.toByteArray();
  }

  private static byte[] persistentVote(int voter, byte[] ebHash, byte[] signature) {
    CborWriter writer = new CborWriter();
    writer.writeArrayHeader(5);
    writer.writeUInt(0);
    writer.writeBytes(filled(8, 0x44));
    writer.writeUInt(voter);
    writer.writeBytes(ebHash);
    writer.writeBytes(signature);
    return writer.toByteArray();
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    java.util.Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
