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

import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosBlockNotify;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Converts current Leios wire values into bean-index's normalized storage records.
 *
 * <p>This is the only boundary where {@code network-protocols} Leios values should enter the
 * indexer. Storage code keeps raw CBOR bytes for traceability, but does not depend on wire classes.
 */
public final class LeiosWireAdapter {

  private LeiosWireAdapter() {}

  public static LeiosEb toEb(LeiosAnnounce.BlockAnnouncement announcement, EndorserBlock eb) {
    Objects.requireNonNull(announcement, "announcement");
    return toEb(announcement.slot(), announcement.ebHash(), eb);
  }

  public static LeiosEb toEb(LeiosBlockNotify.BlockOffer offer, EndorserBlock eb) {
    Objects.requireNonNull(offer, "offer");
    return toEb(offer.slot(), offer.ebHash(), eb);
  }

  public static LeiosEb toEb(LeiosBlockNotify.BlockTxsOffer offer, EndorserBlock eb) {
    Objects.requireNonNull(offer, "offer");
    // BlockTxsOffer carries no slot in the CIP wire; use 0 (forward-graft #164).
    return toEb(0L, offer.ebHash(), eb);
  }

  public static LeiosEb toEb(long observedSlot, byte[] expectedEbHash, EndorserBlock eb) {
    byte[] expected = LeiosBytes.copyHash32(expectedEbHash, "expectedEbHash");
    EndorserBlock block = Objects.requireNonNull(eb, "eb");
    byte[] actual = block.id();
    if (!Arrays.equals(expected, actual)) {
      throw new IllegalArgumentException(
          "endorser-block hash mismatch: expected "
              + LeiosBytes.hex(expected)
              + " but decoded "
              + LeiosBytes.hex(actual));
    }
    return new LeiosEb(
        expected,
        observedSlot,
        observedSlot,
        block.referenceCount(),
        block.totalTxBytes(),
        block.encode());
  }

  public static LeiosEbTxRefs toEbTxRefs(EndorserBlock eb) {
    EndorserBlock block = Objects.requireNonNull(eb, "eb");
    return toEbTxRefs(block.id(), block);
  }

  public static LeiosEbTxRefs toEbTxRefs(byte[] ebHash, EndorserBlock eb) {
    EndorserBlock block = Objects.requireNonNull(eb, "eb");
    List<byte[]> txHashes = new ArrayList<>(block.references().size());
    for (EndorserBlock.TxRef ref : block.references()) {
      txHashes.add(ref.txHash());
    }
    return new LeiosEbTxRefs(ebHash, txHashes);
  }

  public static LeiosVote toVote(
      com.zw3rk.bean.network.protocols.leios.LeiosVote vote) {
    Objects.requireNonNull(vote, "vote");
    // Forward-graft note (#164): the CIP wire LeiosVote is a sealed interface (Persistent /
    // NonPersistent) that carries no observed slot and identifies the voter per-variant. Until the
    // live demo-wire follow is wired onto this index, map the voter key per-variant and use slot 0
    // (this CIP off-chain follower is not the live path — the demo wire is; see
    // lode/research/leios/leios-index-design-synthesis.md).
    byte[] voter =
        switch (vote) {
          case com.zw3rk.bean.network.protocols.leios.LeiosVote.Persistent p ->
              voterKey(p.persistentVoterId());
          case com.zw3rk.bean.network.protocols.leios.LeiosVote.NonPersistent n -> n.poolId();
        };
    return new LeiosVote(vote.ebHash(), voter, 0L, vote.voteSignature(), vote.encode());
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
}
