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

import java.util.Arrays;
import java.util.HexFormat;

/**
 * A <b>normalized</b> committee-vote index record — the demo wire ({@code DemoLeiosNotify.Vote}) is
 * gone by the time the index sees it ({@link LeiosWireAdapter}), so a future CIP-wire swap touches
 * only the adapter (plan §1, §7).
 *
 * <p>Votes are deduped by {@code (ebHash, voterId)} — re-delivery of the same vote is expected on
 * the demo wire (the relay seeds late subscribers with everything it holds) and must be idempotent.
 *
 * <p><b>{@code sigValidShape}.</b> A full BLS12-381 G1 on-curve / prime-order check would require
 * the {@code Bls12381} downcall, which lives in {@code crypto-ffi-sodium} — <b>not</b> a {@code
 * bean-index} dependency (only {@code crypto} is, and it has no BLS). Adding that module would pull
 * native access into a leaf indexer and break the dep/native-access gates (plan §7). So
 * {@code sigValidShape} is the cheap <b>structural</b> check only: a prototype BLS G1 signature is
 * a 48-byte compressed point, so {@code sigValidShape == (signature.length == 48)}. The real
 * on-curve check is <b>deferred</b> to avoid a new dependency; when {@code crypto} grows a pure-JVM
 * G1 uncompress (or the CIP-wire moves the vote off BLS), tighten this here without touching the
 * index.
 */
public record VoteRecord(
    byte[] ebHash, int voterId, long slot, byte[] signature, boolean sigValidShape) {

  /** A prototype BLS12-381 G1 signature is a 48-byte compressed point. */
  public static final int BLS_G1_COMPRESSED_LEN = 48;

  /** Defensively copies the hash + signature (CLAUDE.md byte[]-copy rule). */
  public VoteRecord {
    ebHash = ebHash.clone();
    signature = signature.clone();
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] ebHash() {
    return ebHash;
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] signature() {
    return signature;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof VoteRecord v
        && v.voterId == voterId
        && v.slot == slot
        && v.sigValidShape == sigValidShape
        && Arrays.equals(v.ebHash, ebHash)
        && Arrays.equals(v.signature, signature);
  }

  @Override
  public int hashCode() {
    int h = voterId;
    h = 31 * h + Long.hashCode(slot);
    h = 31 * h + Boolean.hashCode(sigValidShape);
    h = 31 * h + Arrays.hashCode(ebHash);
    return 31 * h + Arrays.hashCode(signature);
  }

  @Override
  public String toString() {
    return "VoteRecord(eb="
        + HexFormat.of().formatHex(ebHash)
        + ", voterId="
        + voterId
        + ", slot="
        + slot
        + ", sigValidShape="
        + sigValidShape
        + ")";
  }
}
