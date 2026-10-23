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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.dijkstra.DijkstraGuards;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTransaction;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * DJK20-1 — an empty {@code guards} set (body key 14) must decode to an empty guard credential
 * list, not throw.
 *
 * <p>Upstream {@code Cardano/Ledger/Dijkstra/TxBody.hs:399-401} decodes body key 14 via {@code
 * decodeGuards} ({@code decodeOSet} -&gt; {@code decodeSetLikeEnforceNoDuplicates}) without {@code
 * failOnNull} ({@code conformance/catalogue/15-cddl-vs-code.md} {@code CDL-06}, {@code
 * MUST-INHERIT}, test vector {@code a40080018002000e80} = {@code {0: [], 1: [], 2: 0, 14: []}}).
 * Bean threw {@code IllegalStateException("guards (body key 14) must be a non-empty set")}, so any
 * Dijkstra transaction carrying {@code 14: []} that entered {@code DijkstraTxAdmission} (mempool)
 * or {@code DijkstraTxLevels.requireEraDecodes} was rejected instead of decoded.
 *
 * <p><b>Teeth:</b> restore the {@code credentials.isEmpty()} throw in {@code DijkstraGuards.decode}
 * and the positives below stop passing.
 */
final class Regression_djk20_1_empty_guards_set_accepted_per_cdl06 {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] HASH = filled(28, 0x5A);

  // ---- (+) empty wire shapes decode to an empty guard list -------------------

  @Test
  void emptyDefiniteArrayDecodesToEmptyGuards() {
    DijkstraGuards guards = DijkstraGuards.decode(new byte[] {(byte) 0x80});
    assertTrue(guards.credentials().isEmpty(), "0x80 must decode to no guard credentials");
    assertTrue(guards.keyHashes().isEmpty());
    assertTrue(guards.scriptHashes().isEmpty());
  }

  @Test
  void emptyTaggedArrayDecodesToEmptyGuards() {
    DijkstraGuards guards =
        DijkstraGuards.decode(new byte[] {(byte) 0xd9, 0x01, 0x02, (byte) 0x80});
    assertTrue(guards.credentials().isEmpty(), "d90102 80 must decode to no guard credentials");
    assertTrue(guards.keyHashes().isEmpty());
    assertTrue(guards.scriptHashes().isEmpty());
  }

  @Test
  void emptyIndefiniteArrayDecodesToEmptyGuards() {
    DijkstraGuards guards = DijkstraGuards.decode(new byte[] {(byte) 0x9f, (byte) 0xff});
    assertTrue(guards.credentials().isEmpty(), "9fff must decode to no guard credentials");
    assertTrue(guards.keyHashes().isEmpty());
    assertTrue(guards.scriptHashes().isEmpty());
  }

  // ---- (+) the CDL-06 vector decodes end to end -------------------------------

  @Test
  void cdl06VectorDecodesWithEmptyGuards() {
    byte[] rawBody = HEX.parseHex("a40080018002000e80"); // {0: [], 1: [], 2: 0, 14: []}
    DijkstraTransaction body = DijkstraTx.decodeBody(rawBody);
    DijkstraGuards guards =
        body.guardsDecoded().orElseThrow(() -> new AssertionError("key 14 must be present"));
    assertTrue(guards.credentials().isEmpty(), "CDL-06 guards must decode to an empty list");
  }

  @Test
  void cdl06VectorPassesRequireEraDecodes() {
    byte[] rawBody = HEX.parseHex("a40080018002000e80"); // {0: [], 1: [], 2: 0, 14: []}
    assertDoesNotThrow(
        () ->
            DijkstraTxLevels.INSTANCE.requireEraDecodes(
                rawBody, new byte[] {(byte) 0xa0}, new IllegalStateException("conway refusal")));
  }

  // ---- (-) malformed guards are still rejected --------------------------------

  @Test
  void non258TagIsStillRejected() {
    assertThrows(
        IllegalStateException.class,
        () -> DijkstraGuards.decode(new byte[] {(byte) 0xd9, 0x01, 0x03, (byte) 0x80}),
        "a non-258 set tag must still be rejected");
  }

  @Test
  void trailingBytesAfterEmptyArrayAreStillRejected() {
    assertThrows(
        IllegalStateException.class,
        () -> DijkstraGuards.decode(new byte[] {(byte) 0x80, (byte) 0x00}),
        "the guards raw item must still be fully consumed");
  }

  @Test
  void duplicateGuardCredentialsAreStillRejected() {
    byte[] credential =
        new CborWriter().writeArrayHeader(2).writeUInt(0).writeBytes(HASH).toByteArray();
    byte[] guards =
        new CborWriter()
            .writeArrayHeader(2)
            .writeEncoded(credential)
            .writeEncoded(credential)
            .toByteArray();
    assertThrows(
        IllegalStateException.class,
        () -> DijkstraGuards.decode(guards),
        "a repeated guard credential is a set violation and must still be rejected");
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
