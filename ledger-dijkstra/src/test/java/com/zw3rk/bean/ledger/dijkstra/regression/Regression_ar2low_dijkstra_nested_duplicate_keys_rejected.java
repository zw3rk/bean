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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.dijkstra.AccountBalanceIntervals;
import com.zw3rk.bean.ledger.dijkstra.DijkstraGuards;
import com.zw3rk.bean.ledger.dijkstra.RequiredTopLevelGuards;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Adversarial-review 2026-08-18, Low ("byron/dijkstra: duplicate-key strictness still inconsistent
 * (guards set, nested maps 24/26)") — the A-HIGH-10 rule was applied to the <b>top-level</b> body
 * key map and to body key 25, but not inside three of the Dijkstra-owned values.
 *
 * <p>All three are distinctness-bearing upstream at cardano-ledger
 * {@code 9edd1c664054803348e5f9edfa13529e4e844284}, and a repeat is a decode <b>failure</b> there,
 * never a silent collapse or last-wins:
 *
 * <ul>
 *   <li><b>14 {@code guards}</b> — {@code guards = nonempty_set<addr_keyhash> /
 *       nonempty_oset<credential>}; {@code decodeGuards … decodeOSet decodeElement}
 *       ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs}:1371-1387) and
 *       {@code decodeOSet = decodeSetLikeEnforceNoDuplicates …}
 *       ({@code libs/cardano-data/src/Data/OSet/Strict.hs}:109-110);
 *   <li><b>24 {@code required_top_level_guards}</b> — {@code decodeMap decCBOR
 *       (decodeNullStrictMaybe decCBOR)} ({@code …/Dijkstra/TxBody.hs}:424-431);
 *   <li><b>26 {@code account_balance_intervals}</b> — a {@code Map} with a derived {@code DecCBOR}
 *       ({@code …/Dijkstra/Scripts.hs}:654-658).
 * </ul>
 *
 * <p>and {@code decodeMap} at decoder version ≥ 9 (Dijkstra decodes at 12) is
 * {@code decodeMapLikeEnforceNoDuplicates}
 * ({@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs}:784-799).
 *
 * <p>Accepting such a body left bean deciding — and, on the Leios EB gate, folding — a transaction
 * the network discards at decode, while bean's own txid still covered the original bytes. Key 25
 * ({@code direct_deposits}) already had the rule; these three now match it.
 *
 * <p><b>Teeth:</b> remove any one of the three {@code seen.add(...)} guards and the matching
 * negative below stops failing.
 */
final class Regression_ar2low_dijkstra_nested_duplicate_keys_rejected {

  private static final byte[] HASH_A = filled(28, 0xA1);
  private static final byte[] HASH_B = filled(28, 0xB2);

  // ---- (-) key 14 guards: a repeated element ---------------------------------

  @Test
  void duplicateBareKeyHashGuardIsRejected() {
    byte[] guards =
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(2)
            .writeBytes(HASH_A)
            .writeBytes(HASH_A)
            .toByteArray();

    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> DijkstraGuards.decode(guards));
    assertTrue(
        e.getMessage().contains("duplicate") && e.getMessage().contains("14"),
        "the rejection must name the offence and the key: " + e.getMessage());
  }

  @Test
  void duplicateCredentialShapedGuardIsRejected() {
    byte[] guards =
        new CborWriter()
            .writeArrayHeader(2)
            .writeEncoded(credential(0, HASH_A))
            .writeEncoded(credential(0, HASH_A))
            .toByteArray();

    assertThrows(IllegalStateException.class, () -> DijkstraGuards.decode(guards));
  }

  @Test
  void distinctGuardsStillDecode() {
    byte[] guards =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(credential(0, HASH_A))
            .writeEncoded(credential(1, HASH_A)) // same hash, different credential type
            .writeEncoded(credential(0, HASH_B))
            .toByteArray();

    assertEquals(3, DijkstraGuards.decode(guards).credentials().size());
  }

  // ---- (-) key 14 guards: the two CDDL alternatives must not be mixed --------
  // Upstream latches the shape on the FIRST element and then applies that one element decoder to
  // the whole set (decodeGuards, TxBody.hs:1371-1387: the STRef is written only while Nothing,
  // after which it is `Just True -> decCBOR` or `Just False -> KeyHashObj <$> decCBOR`). So a set
  // that switches shape mid-way fails upstream on the first element of the other shape, whereas
  // bean decided per element and accepted it.

  @Test
  void guardsMixingBareKeyHashThenCredentialArrayIsRejected() {
    byte[] guards =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(HASH_A) // first element fixes the set as nonempty_set<addr_keyhash>
            .writeEncoded(credential(0, HASH_B))
            .toByteArray();

    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> DijkstraGuards.decode(guards));
    assertTrue(
        e.getMessage().contains("14") && e.getMessage().contains("mixes"),
        "the rejection must name the offence and the key: " + e.getMessage());
  }

  @Test
  void guardsMixingCredentialArrayThenBareKeyHashIsRejected() {
    // The other direction: upstream's `Just True -> decCBOR` expects an array and fails on a bare
    // byte string just as surely.
    byte[] guards =
        new CborWriter()
            .writeArrayHeader(2)
            .writeEncoded(credential(0, HASH_A)) // fixes the set as nonempty_oset<credential>
            .writeBytes(HASH_B)
            .toByteArray();

    assertThrows(IllegalStateException.class, () -> DijkstraGuards.decode(guards));
  }

  @Test
  void aHomogeneousBareKeyHashGuardSetStillDecodes() {
    // The over-rejection control: latching the shape must not break the bare alternative, which is
    // a perfectly valid guards encoding on its own.
    byte[] guards =
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(2)
            .writeBytes(HASH_A)
            .writeBytes(HASH_B)
            .toByteArray();

    assertEquals(2, DijkstraGuards.decode(guards).credentials().size());
  }

  // ---- (-) key 24 required_top_level_guards: a repeated credential key -------

  @Test
  void duplicateRequiredTopLevelGuardKeyIsRejected() {
    byte[] value =
        new CborWriter()
            .writeMapHeader(2)
            .writeEncoded(credential(0, HASH_A))
            .writeNull()
            .writeEncoded(credential(0, HASH_A))
            .writeNull()
            .toByteArray();

    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> RequiredTopLevelGuards.decode(value));
    assertTrue(
        e.getMessage().contains("duplicate") && e.getMessage().contains("24"),
        "the rejection must name the offence and the key: " + e.getMessage());
  }

  @Test
  void distinctRequiredTopLevelGuardKeysStillDecode() {
    byte[] value =
        new CborWriter()
            .writeMapHeader(2)
            .writeEncoded(credential(0, HASH_A))
            .writeNull()
            .writeEncoded(credential(1, HASH_B))
            .writeNull()
            .toByteArray();

    assertEquals(2, RequiredTopLevelGuards.decode(value).entries().size());
  }

  // ---- (-) key 26 account_balance_intervals: a repeated credential key -------

  @Test
  void duplicateAccountBalanceIntervalKeyIsRejected() {
    byte[] value =
        new CborWriter()
            .writeMapHeader(2)
            .writeEncoded(credential(0, HASH_A))
            .writeEncoded(interval(1_000))
            .writeEncoded(credential(0, HASH_A))
            .writeEncoded(interval(2_000))
            .toByteArray();

    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> AccountBalanceIntervals.decode(value));
    assertTrue(
        e.getMessage().contains("duplicate") && e.getMessage().contains("26"),
        "the rejection must name the offence and the key: " + e.getMessage());
  }

  @Test
  void distinctAccountBalanceIntervalKeysStillDecode() {
    byte[] value =
        new CborWriter()
            .writeMapHeader(2)
            .writeEncoded(credential(0, HASH_A))
            .writeEncoded(interval(1_000))
            .writeEncoded(credential(0, HASH_B))
            .writeEncoded(interval(2_000))
            .toByteArray();

    assertEquals(2, AccountBalanceIntervals.decode(value).entries().size());
  }

  // ---- fixtures --------------------------------------------------------------

  /** {@code credential = [0, addr_keyhash] / [1, script_hash]}. */
  private static byte[] credential(int type, byte[] hash) {
    return new CborWriter().writeArrayHeader(2).writeUInt(type).writeBytes(hash).toByteArray();
  }

  /** {@code account_balance_interval = [inclusive_lower_bound, nil]}. */
  private static byte[] interval(long lower) {
    return new CborWriter().writeArrayHeader(2).writeUInt(lower).writeNull().toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
