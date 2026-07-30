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
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.IncrementalStake;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.Map;

/** Private framing and semantic validation for the accounting provider's opaque checkpoint. */
final class LedgerAccountingCheckpointCodec {

  private static final String MAGIC = "bean-ledger-accounting-provider";
  private static final int VERSION = 3;
  private static final int LEGACY_VERSION = 2;
  private static final int WRAPPER_ARITY = 4;

  private LedgerAccountingCheckpointCodec() {}

  static byte[] wrap(byte[] payload) {
    byte[] owned = payload.clone();
    return new CborWriter()
        .writeArrayHeader(WRAPPER_ARITY)
        .writeText(MAGIC)
        .writeUInt(VERSION)
        .writeBytes(owned)
        .writeBytes(sha256(owned))
        .toByteArray();
  }

  static Decoded unwrap(byte[] checkpoint) {
    byte[] input = checkpoint.clone();
    CborReader reader = new CborReader(MemorySegment.ofArray(input));
    requireArray(reader, WRAPPER_ARITY, "accounting provider checkpoint");
    String magic = reader.readTextString();
    if (!MAGIC.equals(magic)) {
      throw new IllegalStateException("unsupported accounting provider checkpoint magic: " + magic);
    }
    int version = Math.toIntExact(reader.readUInt());
    if (version != VERSION && version != LEGACY_VERSION) {
      throw new IllegalStateException(
          "unsupported accounting provider checkpoint version: " + version);
    }
    byte[] payload = bytes(reader.readByteString());
    byte[] claimedHash = bytes(reader.readByteString());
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
  }

  static byte[] sha256(byte[] value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value);
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }

  private static byte[] bytes(MemorySegment segment) {
    return segment.toArray(ValueLayout.JAVA_BYTE);
  }

  private static void requireArray(CborReader reader, long expected, String label) {
    long actual = reader.readArrayHeader();
    if (actual != expected) {
      throw new IllegalStateException(label + " expected " + expected + " fields, got " + actual);
    }
  }

  private static void requireConsumed(CborReader reader, String label) {
    if (reader.hasRemaining()) {
      throw new IllegalStateException(label + " has trailing data");
    }
  }
}
