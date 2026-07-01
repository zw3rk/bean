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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.IndexPoint;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

final class LeiosRecordsTest {

  @Test
  void ebDefensivelyCopiesAndComparesBySlotThenHash() {
    byte[] lowHash = filled(32, 0x01);
    byte[] highHash = filled(32, 0x02);
    byte[] raw = {0x11, 0x22};

    LeiosEb eb = new LeiosEb(lowHash, 100, 99, 1, 2, raw);
    lowHash[0] = (byte) 0xff;
    raw[0] = (byte) 0xee;

    assertArrayEquals(filled(32, 0x01), eb.ebHash(), "hash copied in");
    assertArrayEquals(new byte[] {0x11, 0x22}, eb.rawBytes(), "raw bytes copied in");

    byte[] returned = eb.ebHash();
    returned[0] = (byte) 0xaa;
    assertArrayEquals(filled(32, 0x01), eb.ebHash(), "hash copied out");

    assertTrue(eb.compareTo(new LeiosEb(highHash, 100, 99, 1, 2, new byte[0])) < 0);
    assertTrue(eb.compareTo(new LeiosEb(filled(32, 0x00), 101, 99, 1, 2, new byte[0])) < 0);
  }

  @Test
  void txRefsDefensivelyCopiesNestedHashes() {
    byte[] ebHash = filled(32, 0x10);
    byte[] txHash = filled(32, 0x20);
    LeiosEbTxRefs refs = new LeiosEbTxRefs(ebHash, List.of(txHash));

    ebHash[0] = (byte) 0xff;
    txHash[0] = (byte) 0xee;
    assertArrayEquals(filled(32, 0x10), refs.ebHash());
    assertArrayEquals(filled(32, 0x20), refs.txHashes().get(0));

    byte[] returned = refs.txHashes().get(0);
    returned[0] = (byte) 0xaa;
    assertArrayEquals(filled(32, 0x20), refs.txHashes().get(0));
    assertEquals(new LeiosEbTxRefs(filled(32, 0x10), List.of(filled(32, 0x20))), refs);
  }

  @Test
  void voteDefensivelyCopiesAndComparesStably() {
    byte[] ebHash = filled(32, 0x30);
    byte[] voter = {0x01, 0x02};
    byte[] signature = {0x03, 0x04};
    byte[] raw = {0x05, 0x06};
    LeiosVote vote = new LeiosVote(ebHash, voter, 12, signature, raw);

    voter[0] = (byte) 0xff;
    signature[0] = (byte) 0xee;
    raw[0] = (byte) 0xdd;
    assertArrayEquals(new byte[] {0x01, 0x02}, vote.voter());
    assertArrayEquals(new byte[] {0x03, 0x04}, vote.signature());
    assertArrayEquals(new byte[] {0x05, 0x06}, vote.rawBytes());
    assertEquals(
        new LeiosVote(
            filled(32, 0x30),
            new byte[] {0x01, 0x02},
            12,
            new byte[] {0x03, 0x04},
            new byte[] {0x05, 0x06}),
        vote);
    assertTrue(
        vote.compareTo(
                new LeiosVote(
                    filled(32, 0x30), new byte[] {0x01, 0x03}, 12, new byte[0], new byte[0]))
            < 0);
  }

  @Test
  void rbCertCopiesOptionalRawBytesAndHasValueEquality() {
    byte[] blockHash = filled(32, 0x40);
    byte[] cert = {0x01, 0x02};
    byte[] peras = {0x03};
    LeiosRbCert rb =
        new LeiosRbCert(new IndexPoint(99, blockHash), 7, Optional.of(cert), Optional.of(peras));

    cert[0] = (byte) 0xff;
    peras[0] = (byte) 0xee;
    assertArrayEquals(new byte[] {0x01, 0x02}, rb.leiosCertRaw().orElseThrow());
    assertArrayEquals(new byte[] {0x03}, rb.perasCertRaw().orElseThrow());

    byte[] returned = rb.leiosCertRaw().orElseThrow();
    returned[0] = (byte) 0xaa;
    assertArrayEquals(new byte[] {0x01, 0x02}, rb.leiosCertRaw().orElseThrow());
    assertEquals(
        new LeiosRbCert(
            new IndexPoint(99, filled(32, 0x40)),
            7,
            Optional.of(new byte[] {0x01, 0x02}),
            Optional.of(new byte[] {0x03})),
        rb);
  }

  @Test
  void validatesRecordInputs() {
    assertThrows(
        IllegalArgumentException.class, () -> new LeiosEb(new byte[31], 0, 0, 0, 0, new byte[0]));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosEb(filled(32, 0x01), -1, 0, 0, 0, new byte[0]));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosEbTxRefs(filled(32, 0x01), List.of(new byte[31])));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosVote(filled(32, 0x01), new byte[0], 0, new byte[0], new byte[0]));
    assertThrows(IllegalArgumentException.class, () -> new LeiosDecodeRate(filled(32, 0x01), 2, 1));
    assertThrows(IllegalArgumentException.class, () -> IndexViewId.speculative(""));
    assertThrows(
        IllegalArgumentException.class,
        () -> new IndexViewId(IndexViewId.Kind.CANONICAL, "candidate"));
  }

  private static byte[] filled(int len, int value) {
    byte[] out = new byte[len];
    java.util.Arrays.fill(out, (byte) value);
    return out;
  }
}
