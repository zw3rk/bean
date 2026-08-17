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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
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
 * A-MED-15 — a Dijkstra {@code credential} must be decoded with its arity and its type tag
 * enforced.
 *
 * <p>The pinned CDDL admits exactly two shapes:
 *
 * <pre>
 *   credential = [0, addr_keyhash] / [1, script_hash]
 * </pre>
 *
 * The three Dijkstra credential decoders ({@code DijkstraGuards}, {@code AccountBalanceIntervals},
 * {@code RequiredTopLevelGuards}) read {@code readArrayHeader()} and <b>discarded the arity</b>, then
 * built {@code new Credential(type == 1, hash)} — so:
 *
 * <ul>
 *   <li>{@code [2, <28-byte hash>]} is malformed upstream (the {@code credential} {@code DecCBOR}
 *       rejects tag 2) yet bean decoded it as a <em>key-hash</em>; a matching signature then made
 *       bean validate a transaction the network rejects;
 *   <li>{@code [0, hash, junk]} left the reader mid-item, desynchronising every element after it (and
 *       {@code DijkstraGuards.decode} never required the raw item to be fully consumed).
 * </ul>
 *
 * <p><b>Teeth:</b> relax any of the three decoders back to a discarded arity or a {@code type == 1}
 * test and the corresponding negative below stops failing.
 */
final class Regression_dijkstra_credential_arity_and_type_tag {

  private static final byte[] HASH = filled(28, 0x5A);

  // ---- guards (body key 14) --------------------------------------------------

  @Test
  void guardsRejectCredentialTypeTwo() {
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class, () -> DijkstraGuards.decode(guards(credential(2, HASH))));
    assertTrue(
        e.getMessage().contains("credential"),
        "the rejection must name the credential, was: " + e.getMessage());
  }

  @Test
  void guardsRejectThreeElementCredential() {
    assertThrows(
        IllegalStateException.class,
        () -> DijkstraGuards.decode(guards(credentialWithJunk(0, HASH))),
        "a 3-element credential desynchronises the reader and must be rejected");
  }

  @Test
  void guardsRejectTrailingBytesAfterTheSet() {
    byte[] valid = guards(credential(0, HASH));
    byte[] trailing = Arrays.copyOf(valid, valid.length + 1);
    trailing[valid.length] = 0x01; // a stray uint after the guards item
    assertThrows(
        IllegalStateException.class,
        () -> DijkstraGuards.decode(trailing),
        "the guards raw item must be fully consumed");
  }

  @Test
  void guardsAcceptBothPinnedCredentialTags() {
    DijkstraGuards keyHash = DijkstraGuards.decode(guards(credential(0, HASH)));
    assertEquals(1, keyHash.keyHashes().size(), "[0, addr_keyhash] is a key-hash guard");
    assertEquals(0, keyHash.scriptHashes().size());

    DijkstraGuards script = DijkstraGuards.decode(guards(credential(1, HASH)));
    assertEquals(1, script.scriptHashes().size(), "[1, script_hash] is a guarding-script need");
    assertEquals(0, script.keyHashes().size());

    // The bare addr_keyhash wire shape (nonempty_set<addr_keyhash>) is unaffected.
    byte[] bare = new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(HASH).toByteArray();
    assertEquals(1, DijkstraGuards.decode(bare).keyHashes().size());
  }

  // ---- account_balance_intervals (body key 26) -------------------------------

  @Test
  void accountBalanceIntervalsRejectCredentialTypeTwo() {
    assertThrows(
        IllegalStateException.class,
        () -> AccountBalanceIntervals.decode(intervals(credential(2, HASH))));
  }

  @Test
  void accountBalanceIntervalsRejectThreeElementCredential() {
    assertThrows(
        IllegalStateException.class,
        () -> AccountBalanceIntervals.decode(intervals(credentialWithJunk(0, HASH))));
  }

  @Test
  void accountBalanceIntervalsAcceptBothPinnedCredentialTags() {
    assertDoesNotThrow(() -> AccountBalanceIntervals.decode(intervals(credential(0, HASH))));
    assertDoesNotThrow(() -> AccountBalanceIntervals.decode(intervals(credential(1, HASH))));
    assertEquals(
        1,
        AccountBalanceIntervals.decode(intervals(credential(1, HASH))).entries().size(),
        "a script-hash credential keys one interval entry");
  }

  // ---- required_top_level_guards (sub-tx body key 24) ------------------------

  @Test
  void requiredTopLevelGuardsRejectCredentialTypeTwo() {
    assertThrows(
        IllegalStateException.class,
        () -> RequiredTopLevelGuards.decode(guardDatums(credential(2, HASH))));
  }

  @Test
  void requiredTopLevelGuardsRejectThreeElementCredential() {
    assertThrows(
        IllegalStateException.class,
        () -> RequiredTopLevelGuards.decode(guardDatums(credentialWithJunk(0, HASH))));
  }

  @Test
  void requiredTopLevelGuardsAcceptBothPinnedCredentialTags() {
    RequiredTopLevelGuards keyHash =
        RequiredTopLevelGuards.decode(guardDatums(credential(0, HASH)));
    assertEquals(1, keyHash.entries().size());
    assertEquals(
        0,
        keyHash.malformedKeyHashGuardDatums().size(),
        "a key-hash credential with a nil datum is well-formed");

    RequiredTopLevelGuards script = RequiredTopLevelGuards.decode(guardDatums(credential(1, HASH)));
    assertTrue(
        script.entries().get(0).credential().isScript(), "[1, script_hash] is a script cred");
  }

  // ---- fixtures --------------------------------------------------------------

  /** credential = [type, hash]. */
  private static byte[] credential(int type, byte[] hash) {
    return new CborWriter().writeArrayHeader(2).writeUInt(type).writeBytes(hash).toByteArray();
  }

  /** A 3-element pseudo-credential [type, hash, junk] — not in the CDDL. */
  private static byte[] credentialWithJunk(int type, byte[] hash) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(type)
        .writeBytes(hash)
        .writeUInt(7)
        .toByteArray();
  }

  /** guards = nonempty_oset&lt;credential&gt; with the one given credential. */
  private static byte[] guards(byte[] credential) {
    return new CborWriter()
        .writeTag(258)
        .writeArrayHeader(1)
        .writeEncoded(credential)
        .toByteArray();
  }

  /** account_balance_intervals = {credential =&gt; [lower, nil]}. */
  private static byte[] intervals(byte[] credential) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeEncoded(credential)
        .writeArrayHeader(2)
        .writeUInt(1_000_000)
        .writeNull()
        .toByteArray();
  }

  /** required_top_level_guards = {credential =&gt; nil}. */
  private static byte[] guardDatums(byte[] credential) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeEncoded(credential)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
