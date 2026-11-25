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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.node.localclient.DebugEpochStateEncoder.FuturePoolRowView;
import com.zw3rk.bean.node.localclient.DebugEpochStateEncoder.PoolRowView;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * DEBUG-EPOCHSTATE (tag 8): {@code PState = [vrfKeyHashes, stakePools, futureStakePoolParams,
 * retiring]} (cardano-ledger {@code a8202cd7f3} {@code State/CertState.hs:253-256}). The pool rows
 * are the 11-field record, the future rows the flat 9-field params at Conway (10 with BLS at
 * Dijkstra); keys sort unsigned.
 */
class DebugEpochStatePStateTest {

  private static final HexFormat HEX = HexFormat.of();

  private static String fill28(int b) {
    return String.format("%02x", b).repeat(28);
  }

  private static String fill32(int b) {
    return String.format("%02x", b).repeat(32);
  }

  private static byte[] h28(int b) {
    return HEX.parseHex(fill28(b));
  }

  private static byte[] h32(int b) {
    return HEX.parseHex(fill32(b));
  }

  private static PoolRowView row(int pool, int delegator) {
    return new PoolRowView(
        h32(0x11),
        null,
        1000L,
        340_000_000L,
        1L,
        50L,
        Credential.keyHash(h28(pool)),
        List.of(Credential.keyHash(h28(0x33))),
        HEX.parseHex("80"),
        null,
        500L,
        List.of(Credential.keyHash(h28(delegator))));
  }

  @Test
  void pstateIsFourFieldsWithSharedVrfCounted() {
    byte[] pool1 = h28(0x22);
    byte[] pool2 = h28(0x23);
    String vrfCounts = "a1" + "5820" + fill32(0x11) + "02";
    String row1 =
        "8b"
            + "5820"
            + fill32(0x11)
            + "80"
            + "1903e8"
            + "1a1443fd00"
            + "d81e82011832"
            + "8200"
            + "581c"
            + fill28(0x22)
            + "d90102"
            + "81"
            + "581c"
            + fill28(0x33)
            + "80"
            + "80"
            + "1901f4"
            + "d90102"
            + "81"
            + "8200"
            + "581c"
            + fill28(0x44);
    String row2 =
        "8b"
            + "5820"
            + fill32(0x11)
            + "80"
            + "1903e8"
            + "1a1443fd00"
            + "d81e82011832"
            + "8200"
            + "581c"
            + fill28(0x23)
            + "d90102"
            + "81"
            + "581c"
            + fill28(0x33)
            + "80"
            + "80"
            + "1901f4"
            + "d90102"
            + "81"
            + "8200"
            + "581c"
            + fill28(0x45);
    String future =
        "a1"
            + "581c"
            + fill28(0x55)
            + "89"
            + "581c"
            + fill28(0x55)
            + "5820"
            + fill32(0x66)
            + "1907d0"
            + "1a1443fd00"
            + "d81e82011832"
            + "581d"
            + "e1"
            + fill28(0x55)
            + "d90102"
            + "81"
            + "581c"
            + fill28(0x77)
            + "80"
            + "f6";
    String retiring = "a1" + "581c" + fill28(0x88) + "1864";
    String expected =
        "84"
            + vrfCounts
            + "a2"
            + "581c"
            + fill28(0x22)
            + row1
            + "581c"
            + fill28(0x23)
            + row2
            + future
            + retiring;

    Map<byte[], PoolRowView> pools = Map.of(pool1, row(0x22, 0x44), pool2, row(0x23, 0x45));
    Map<byte[], FuturePoolRowView> futureRows =
        Map.of(
            h28(0x55),
            new FuturePoolRowView(
                h32(0x66),
                null,
                2000L,
                340_000_000L,
                1L,
                50L,
                Credential.keyHash(h28(0x55)),
                List.of(Credential.keyHash(h28(0x77))),
                HEX.parseHex("80"),
                null));
    byte[] actual =
        DebugEpochStateEncoder.encodePState(
            Map.of(h32(0x11), 2L), pools, futureRows, Map.of(h28(0x88), 100L), 1, false);
    assertEquals(expected, HEX.formatHex(actual));
  }

  @Test
  void dijkstraFutureRowCarriesBlsAtIndexTwo() {
    // The flat-form metadata rides bare (encodeNullStrictMaybe: absent is f6).
    byte[] bls = HEX.parseHex("5820" + fill32(0x99));
    Map<byte[], FuturePoolRowView> futureRows =
        Map.of(
            h28(0x55),
            new FuturePoolRowView(
                h32(0x66),
                bls,
                2000L,
                340_000_000L,
                1L,
                50L,
                Credential.keyHash(h28(0x55)),
                List.of(),
                HEX.parseHex("80"),
                HEX.parseHex("826b687474703a2f2f6d2e636f5820" + fill32(0xAA))));
    String expectedRow =
        "8a"
            + "581c"
            + fill28(0x55)
            + "5820"
            + fill32(0x66)
            + "5820"
            + fill32(0x99)
            + "1907d0"
            + "1a1443fd00"
            + "d81e82011832"
            + "581d"
            + "e1"
            + fill28(0x55)
            + "d90102"
            + "80"
            + "80"
            + "826b687474703a2f2f6d2e636f5820"
            + fill32(0xAA);
    byte[] actual =
        DebugEpochStateEncoder.encodePState(Map.of(), Map.of(), futureRows, Map.of(), 1, true);
    assertEquals(
        "84" + "a0" + "a0" + "a1" + "581c" + fill28(0x55) + expectedRow + "a0",
        HEX.formatHex(actual));
  }
}
