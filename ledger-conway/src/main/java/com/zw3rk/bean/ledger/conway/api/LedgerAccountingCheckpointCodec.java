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
package com.zw3rk.bean.ledger.conway.api;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.IncrementalStake;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.lang.foreign.MemorySegment;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.Map;

/** Private framing and semantic validation for the accounting provider's opaque checkpoint. */
final class LedgerAccountingCheckpointCodec {

  private static final String MAGIC = "bean-ledger-accounting-provider";

  /**
   * Format 4 adds the reward pulser of a fold from genesis ({@code LedgerAccountingRewardPulser}),
   * T3.
   */
  private static final int VERSION = 4;

  private static final int LEGACY_VERSION = 2;

  /** The format without the reward pulser: refused by {@link #unwrap}. */
  private static final int FORMAT_WITHOUT_REWARD_PULSER = 3;

  private static final int WRAPPER_ARITY = 4;

  private LedgerAccountingCheckpointCodec() {}

  static byte[] wrap(byte[] payload) {
    // No defensive copy: writeBytes copies into the writer and sha256 only reads, so the payload
    // is never retained — the clone only added a full pass over the bytes.
    return new CborWriter((int) Math.min(Integer.MAX_VALUE, (long) payload.length + 128))
        .writeArrayHeader(WRAPPER_ARITY)
        .writeText(MAGIC)
        .writeUInt(VERSION)
        .writeBytes(payload)
        .writeBytes(sha256(payload))
        .toByteArray();
  }

  static Decoded unwrap(byte[] checkpoint) {
    // No defensive copy: the reader only reads, and the extracted payload and hash are copied out
    // by CborSegments.bytes — the clone only added a full pass over the bytes.
    CborReader reader = new CborReader(MemorySegment.ofArray(checkpoint));
    requireArray(reader, WRAPPER_ARITY, "accounting provider checkpoint");
    String magic = reader.readTextString();
    if (!MAGIC.equals(magic)) {
      throw new IllegalStateException("unsupported accounting provider checkpoint magic: " + magic);
    }
    int version = Math.toIntExact(reader.readUInt());
    if (version == FORMAT_WITHOUT_REWARD_PULSER) {
      // T3: written by a fold that computed every reward update by the rules of protocol major 7
      // and later. A fold from genesis behind it may already have paid rewards of the epochs
      // before major 7 that the chain never paid, and it holds neither the protocol major of the
      // epoch its next update rewards nor the registrations that update's pulser read.
      throw new IllegalStateException(
          "accounting provider checkpoint format 3 is not resumed from: it holds neither the"
              + " protocol version of the epoch its next reward update rewards nor the stake"
              + " credentials registered when that update's pulser started, and a fold from"
              + " genesis that wrote it computed the rewards of the epochs before protocol"
              + " version 7 by the later rules; a refold follows: seed the provider again from a"
              + " ledger snapshot or from genesis and fold the blocks since");
    }
    if (version != VERSION && version != LEGACY_VERSION) {
      throw new IllegalStateException(
          "unsupported accounting provider checkpoint version: " + version);
    }
    byte[] payload = CborSegments.bytes(reader.readByteString());
    byte[] claimedHash = CborSegments.bytes(reader.readByteString());
    requireConsumed(reader, "accounting provider checkpoint");
    if (!MessageDigest.isEqual(claimedHash, sha256(payload))) {
      throw new IllegalStateException("accounting provider checkpoint payload hash mismatch");
    }
    return new Decoded(version, payload);
  }

  record Decoded(int version, byte[] payload) {

    Decoded {
      payload = payload.clone();
    }

    @Override
    public byte[] payload() {
      return payload.clone();
    }
  }

  static void validateFrontier(
      LedgerAccountingProvider.Frontier frontier, byte[] lastBlockFingerprint) {
    if (frontier.atOrigin() && lastBlockFingerprint != null) {
      throw new IllegalStateException(
          "checkpoint origin frontier cannot carry a block fingerprint");
    }
    if (lastBlockFingerprint != null && lastBlockFingerprint.length != 32) {
      throw new IllegalStateException("checkpoint block fingerprint must be 32 bytes");
    }
  }

  static void validateLiveStake(
      Map<Credential, Long> byCredential,
      Map<Transaction.Input, IncrementalStake.StakeRef> index,
      Map<Transaction.Input, Long> liveOutputCoins) {
    validateLiveStake(byCredential, index, Map.of(), Map.of(), liveOutputCoins);
  }

  static void validateLiveStake(
      Map<Credential, Long> byCredential,
      Map<Transaction.Input, IncrementalStake.StakeRef> index,
      Map<Addresses.StakePointer, Long> byPointer,
      Map<Transaction.Input, IncrementalStake.PointerStakeRef> pointerIndex,
      Map<Transaction.Input, Long> liveOutputCoins) {
    Map<Credential, Long> derived = new HashMap<>();
    for (Map.Entry<Transaction.Input, IncrementalStake.StakeRef> entry : index.entrySet()) {
      IncrementalStake.StakeRef ref = entry.getValue();
      if (ref.coin() < 0) {
        throw new IllegalStateException("checkpoint live-stake index contains a negative coin");
      }
      Long outputCoin = liveOutputCoins.get(entry.getKey());
      if (outputCoin == null || outputCoin.longValue() != ref.coin()) {
        throw new IllegalStateException(
            "checkpoint live-stake input is missing or differs in the all-output coin index");
      }
      derived.merge(ref.credential(), ref.coin(), Math::addExact);
    }
    if (liveOutputCoins.values().stream().anyMatch(coin -> coin < 0)) {
      throw new IllegalStateException("checkpoint live-output index contains a negative coin");
    }
    derived.entrySet().removeIf(entry -> entry.getValue() == 0);
    Map<Credential, Long> normalized = new HashMap<>();
    byCredential.forEach(
        (credential, amount) -> {
          if (amount < 0) {
            throw new IllegalStateException(
                "checkpoint live-stake aggregate contains a negative coin");
          }
          if (amount != 0) {
            normalized.put(credential, amount);
          }
        });
    if (!normalized.equals(derived)) {
      throw new IllegalStateException(
          "checkpoint live-stake aggregate does not match its per-output index");
    }
    for (Map.Entry<Transaction.Input, IncrementalStake.PointerStakeRef> entry :
        pointerIndex.entrySet()) {
      if (index.containsKey(entry.getKey())) {
        throw new IllegalStateException(
            "checkpoint live-stake input appears in both credential and pointer indices");
      }
      IncrementalStake.PointerStakeRef ref = entry.getValue();
      if (ref.coin() < 0) {
        throw new IllegalStateException(
            "checkpoint live-stake pointer index contains a negative coin");
      }
      Long outputCoin = liveOutputCoins.get(entry.getKey());
      if (outputCoin == null || outputCoin.longValue() != ref.coin()) {
        throw new IllegalStateException(
            "checkpoint live-stake pointer input is missing or differs in the all-output coin"
                + " index");
      }
    }
    Map<Addresses.StakePointer, Long> derivedPointers = new HashMap<>();
    for (IncrementalStake.PointerStakeRef ref : pointerIndex.values()) {
      derivedPointers.merge(ref.pointer(), ref.coin(), Math::addExact);
    }
    derivedPointers.entrySet().removeIf(entry -> entry.getValue() == 0);
    Map<Addresses.StakePointer, Long> normalizedPointers = new HashMap<>();
    byPointer.forEach(
        (pointer, amount) -> {
          if (amount < 0) {
            throw new IllegalStateException(
                "checkpoint live-stake pointer aggregate contains a negative coin");
          }
          if (amount != 0) {
            normalizedPointers.put(pointer, amount);
          }
        });
    if (!normalizedPointers.equals(derivedPointers)) {
      throw new IllegalStateException(
          "checkpoint pointer live-stake aggregate does not match its per-output index");
    }
  }

  static byte[] sha256(byte[] value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value);
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }

  private static void requireArray(CborReader reader, long expected, String label) {
    LedgerAccountingProvider.requireArray(reader, expected, label);
  }

  private static void requireConsumed(CborReader reader, String label) {
    LedgerAccountingProvider.requireConsumed(reader, label);
  }
}
