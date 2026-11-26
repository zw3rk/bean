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
 * DEBUG-EPOCHSTATE (tag 8): {@code PState = [stakePools, futureStakePoolParams, retiring,
 * deposits]} as served to a stock {@code cardano-cli-10.11} (cardano-ledger {@code
 * cardano-ledger-core-1.17.0.0} {@code CertState.hs}: {@code psStakePoolParams,
 * psFutureStakePoolParams, psRetiring, psDeposits}). Both pool maps hold the flat 9-field
 * params (10 with BLS at Dijkstra); keys sort unsigned. There is no VRF map here — a later
 * ledger shape carries {@code psVRFKeyHashes} first, and serving it makes a stock CLI fail
 * the whole reply with {@code DeserialiseFailure "expected list len or indef"} on the
 * first VRF count.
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

  /** The flat 9-field params for a test pool (id + vrf + pledge/cost/margin + account address). */
  private static String params9(int pool, int owner) {
    return "89"
        + "581c"
        + fill28(pool)
        + "5820"
        + fill32(0x11)
        + "1903e8"
        + "1a1443fd00"
        + "d81e82011832"
        + "581d"
        + "e1"
        + fill28(pool)
        + "d90102"
        + "81"
        + "581c"
        + fill28(owner)
        + "80"
        + "f6";
  }

  @Test
  void pstateIsFourFieldsWithParamsAndDeposits() {
    byte[] pool1 = h28(0x22);
    byte[] pool2 = h28(0x23);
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
    String deposits =
        "a2" + "581c" + fill28(0x22) + "1901f4" + "581c" + fill28(0x23) + "190258";
    String expected =
        "84"
            + "a2"
            + "581c"
            + fill28(0x22)
            + params9(0x22, 0x33)
            + "581c"
            + fill28(0x23)
            + params9(0x23, 0x33)
            + future
            + retiring
            + deposits;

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
            pools,
            futureRows,
            Map.of(h28(0x88), 100L),
            Map.of(h28(0x22), 500L, h28(0x23), 600L),
            1,
            false);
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
        DebugEpochStateEncoder.encodePState(Map.of(), futureRows, Map.of(), Map.of(), 1, true);
    assertEquals(
        "84" + "a0" + "a1" + "581c" + fill28(0x55) + expectedRow + "a0" + "a0",
        HEX.formatHex(actual));
  }

  @Test
  void registeredPoolsUseParamsNotStateRows() {
    // A stock CLI reads the first map's values as PoolParams (9 fields). A state row (11
    // fields, deposit + delegators) would fail the decode with "expected list len or indef"
    // on the first value — pin the 9-field width for registered pools too.
    Map<byte[], PoolRowView> pools = Map.of(h28(0x22), row(0x22, 0x44));
    byte[] actual =
        DebugEpochStateEncoder.encodePState(
            pools, Map.of(), Map.of(), Map.of(h28(0x22), 500L), 1, false);
    String hex = HEX.formatHex(actual);
    // 84 [pools a1 <id> 89 ...] [future a0] [retiring a0] [deposits ...]: the pool value
    // opens 0x89 (9 fields), never 0x8b (11-field state row).
    assertEquals(
        "84"
            + "a1"
            + "581c"
            + fill28(0x22)
            + params9(0x22, 0x33)
            + "a0"
            + "a0"
            + "a1"
            + "581c"
            + fill28(0x22)
            + "1901f4",
        hex);
  }
}
