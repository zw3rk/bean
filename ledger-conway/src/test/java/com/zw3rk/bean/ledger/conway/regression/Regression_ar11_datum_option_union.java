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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * BEAN-AR-20260818-11 — {@code datum_option} is a CLOSED two-arm union, and bean treated it as "0
 * means hash, anything else means inline".
 *
 * <p>Upstream at bean's pinned cardano-ledger rev {@code 9edd1c66}
 * ({@code eras/conway/impl/cddl/data/conway.cddl:204}, identical in {@code babbage.cddl:159} and the
 * Dijkstra CDDL):
 *
 * <pre>datum_option = [0, hash32 // 1, data]</pre>
 *
 * <p>So both the arity and the tag domain are normative. A hostile {@code [5, &lt;arbitrary&gt;]}
 * previously decoded as an inline datum, and a 3-element array decoded happily too — bean would
 * admit an output the network rejects, on a field the peer fully controls. That is an
 * accept-vs-reject divergence, not leniency.
 */
final class Regression_ar11_datum_option_union {

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A standalone tx whose single output carries the given raw {@code datum_option} encoding. */
  private static byte[] txWithDatumOption(byte[] datumOption) {
    byte[] output =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeEncoded(datumOption)
            .toByteArray();
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(fill(32, 0x0A))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(output)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /** {@code [tag, <32-byte string>]} — well-formed CBOR whatever the tag is. */
  private static byte[] datumOptionWithTag(long tag) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(tag)
        .writeBytes(fill(32, 0x77))
        .toByteArray();
  }

  @Test
  void anOutOfDomainTagIsRejectedInsteadOfBecomingAnInlineDatum() {
    // The finding's own example. Before the fix this decoded as an inline datum carrying the
    // arbitrary payload, so the output was admitted rather than refused.
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txWithDatumOption(datumOptionWithTag(5))),
        "datum_option tag 5 is outside the union and must fail to decode");
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txWithDatumOption(datumOptionWithTag(2))),
        "tag 2 is adjacent to the union but still outside it");
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txWithDatumOption(datumOptionWithTag(Long.MAX_VALUE))),
        "a huge tag must not narrow into an accepted one");
  }

  @Test
  void aWrongArityDatumOptionIsRejected() {
    byte[] threeElements =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(0)
            .writeBytes(fill(32, 0x77))
            .writeUInt(1)
            .toByteArray();
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txWithDatumOption(threeElements)),
        "the union has exactly two elements; a third must be refused, not ignored");

    byte[] oneElement = new CborWriter().writeArrayHeader(1).writeUInt(0).toByteArray();
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txWithDatumOption(oneElement)),
        "a truncated datum_option must be refused");
  }

  @Test
  void bothLegitimateArmsStillDecode() {
    // The over-rejection direction: this fix must not narrow what the network accepts.
    assertDoesNotThrow(
        () -> ConwayTx.decodeTransaction(txWithDatumOption(datumOptionWithTag(0))),
        "[0, hash32] is the datum-hash arm and must still decode");

    byte[] inline =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeTag(24)
            .writeBytes(new CborWriter().writeUInt(42).toByteArray())
            .toByteArray();
    assertDoesNotThrow(
        () -> ConwayTx.decodeTransaction(txWithDatumOption(inline)),
        "[1, #6.24(bytes .cbor plutus_data)] is the inline arm and must still decode");
  }
}
