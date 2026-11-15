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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Redeemer wire rules from cardano-ledger {@code a8202cd7f3}, {@code Alonzo/TxWits.hs:552-583}.
 *
 * <p>Protocol version 12 rejects the legacy list. Protocol version 9 and above rejects an empty
 * redeemer map and an empty redeemer list. Below version 12 the list stays legal (#156). The
 * mempool ({@link Mempool#admit}) is the N2C and TxSubmission admission path; it gets the refusal
 * from the decoder it already runs. The block path does not re-parse witness bytes. A PV 12 list
 * is refused by {@link ConwayTx#decodeTransaction(byte[], int)} and by the Dijkstra decoders.
 */
final class Regression_pv12_redeemer_encoding {

  @Test
  void mempoolOnADijkstraTipRejectsListRedeemers() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.setDijkstraTip(() -> true);
    Mempool.Result result = mempool.admit(standalone(listRedeemers()));
    Mempool.Rejected rejected = assertInstanceOf(Mempool.Rejected.class, result);
    assertTrue(
        rejected.reason().contains("List encoding of redeemers not supported starting with PV 12"),
        rejected.reason());
  }

  @Test
  void mempoolBelowPv12StillAcceptsTheListEncoding() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.setProtocolMajor(11);
    Mempool.Result result = mempool.admit(standalone(listRedeemers()));
    String reason = result instanceof Mempool.Rejected rejected ? rejected.reason() : "";
    assertFalse(
        reason.contains("List encoding of redeemers not supported"),
        "PV11 must not refuse the list form: " + reason);
  }

  @Test
  void mempoolAtPv9RejectsAnEmptyRedeemerMap() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.setProtocolMajor(9);
    Mempool.Result result = mempool.admit(standalone(emptyRedeemerMap()));
    Mempool.Rejected rejected = assertInstanceOf(Mempool.Rejected.class, result);
    assertTrue(
        rejected.reason().contains("Expected redeemers map to be non-empty"), rejected.reason());
  }

  @Test
  void mempoolAtPv9RejectsAnEmptyRedeemerList() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.setProtocolMajor(9);
    Mempool.Result result = mempool.admit(standalone(emptyRedeemerList()));
    Mempool.Rejected rejected = assertInstanceOf(Mempool.Rejected.class, result);
    assertTrue(
        rejected.reason().contains("Empty list found, expected non-empty"), rejected.reason());
  }

  @Test
  void mempoolBelowPv9AllowsAnEmptyRedeemerList() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.setProtocolMajor(8);
    Mempool.Result result = mempool.admit(standalone(emptyRedeemerList()));
    String reason = result instanceof Mempool.Rejected rejected ? rejected.reason() : "";
    assertFalse(reason.contains("Empty list found"), reason);
    assertFalse(reason.contains("non-empty"), reason);
  }

  @Test
  void blockPathAtPv12RejectsListRedeemers() {
    // The block path used to re-parse witness bytes after decode. That seam is gone: placeholder
    // bytes beside a built WitnessSet are not a witness map, and catching a CBOR failure there
    // fails open. The PV 12 list rule is the decoder admission runs at major 12.
    IllegalStateException rejected =
        assertThrows(
            IllegalStateException.class,
            () -> ConwayTx.decodeTransaction(standalone(listRedeemers()), 12));
    assertTrue(
        rejected
            .getMessage()
            .contains("List encoding of redeemers not supported starting with PV 12"),
        rejected.getMessage());
  }

  private static byte[] standalone(byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(body())
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  private static byte[] body() {
    byte[] input = filled(32, 0x11);
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(input)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(1_000_000)
        .writeUInt(2)
        .writeUInt(170_000)
        .toByteArray();
  }

  private static byte[] listRedeemers() {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(5)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(1)
        .toByteArray();
  }

  private static byte[] emptyRedeemerMap() {
    return new CborWriter().writeMapHeader(1).writeUInt(5).writeMapHeader(0).toByteArray();
  }

  private static byte[] emptyRedeemerList() {
    return new CborWriter().writeMapHeader(1).writeUInt(5).writeArrayHeader(0).toByteArray();
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
