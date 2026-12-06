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
package com.zw3rk.bean.node.deploy;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.n2c.NodeToClientSession;
import com.zw3rk.bean.node.bench.DeployGateHarnessMain;
import com.zw3rk.bean.node.localclient.NodeToClientServer;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** WS24. The deploy-gate verdicts, and the N2C read of a local store. No existing test is edited. */
class DeployGateCheckTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String MEMBER =
      "stake_test1uz86kh6s2p4l8px379ysqa2z36uu7jz3erv3w5r2za63k6cx5zprd";
  private static final String MEMBER_HASH = "8fab5f50506bf384d1f1490075428eb9cf4851c8d917506a17751b6b";

  @Test
  void stakeAddressRoundTripsThePreviewMember() {
    byte[] hash = HEX.parseHex(MEMBER_HASH);
    assertEquals(MEMBER, StakeAddress.encode(hash, false));
    assertArrayEquals(hash, StakeAddress.keyHash(MEMBER).orElseThrow());
  }

  @Test
  void aLowRewardBalanceIsAffectedAndAnEqualBalanceIsNot() {
    assertEquals(
        DeployGateCheck.Status.AFFECTED,
        DeployGateCheck.rewards(List.of(new DeployGateCheck.RewardSample(MEMBER, 5_108_859, 5_110_310))));
    assertEquals(
        DeployGateCheck.Status.NOT_AFFECTED,
        DeployGateCheck.rewards(List.of(new DeployGateCheck.RewardSample(MEMBER, 5_110_310, 5_110_310))));
    assertEquals(DeployGateCheck.Status.AFFECTED, DeployGateCheck.rewards(List.of()));
  }

  @Test
  void aSwappedDatumHashIsAffectedAndAMatchIsNot() {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) 0x11);
    hash[0] = 0x01;
    hash[7] = 0x02;
    String good = HEX.formatHex(hash);
    byte[] swapped = new byte[32];
    for (int word = 0; word < 4; word++) {
      for (int b = 0; b < 8; b++) {
        swapped[word * 8 + b] = hash[word * 8 + (7 - b)];
      }
    }
    String bad = HEX.formatHex(swapped);
    assertTrue(DeployGateCheck.isWordSwapped(swapped, hash));
    assertEquals(
        DeployGateCheck.Status.AFFECTED,
        DeployGateCheck.datumHashes(List.of(new DeployGateCheck.DatumSample("aa#0", bad, good))));
    assertEquals(
        DeployGateCheck.Status.NOT_AFFECTED,
        DeployGateCheck.datumHashes(List.of(new DeployGateCheck.DatumSample("aa#0", good, good))));
  }

  @Test
  void datumHashOfReadsTheLegacyTag3Output() {
    // Preview tx 00860dc7… output 0, as stored by the pre-tables-v2 reader (raw DataHash32 words).
    byte[] txOut =
        HEX.parseHex(
            "a300583900bedf978f96ba1f6dbc42db81e6b149da91cd9ee01b1ee93c1849c13a22f3c5d730e88ac88f72e78c4d47a339e7d4c0939220bb87b74dda31011a00115cb00282005820016b0aaa995f9ec0800bd51900baf98ccbfd7318206343c044edaf3c04f288cc");
    String served = DeployGateCheckMain.datumHashOf(txOut);
    String koios = "c09e5f99aa0a6b018cf9ba0019d50b80c04363201873fdcbcc88f2043cafed44";
    assertEquals("016b0aaa995f9ec0800bd51900baf98ccbfd7318206343c044edaf3c04f288cc", served);
    assertTrue(DeployGateCheck.isWordSwapped(HEX.parseHex(served), HEX.parseHex(koios)));
  }

  // CN46: a script-less datum-hash output is served as the compact 3-list [addr, value, dataHash],
  // which the Babbage TxOut decoder accepts; datumHashOf read only the map form and so reported
  // "node has no datum hash" (AFFECTED) against a correct node.
  @Test
  void cn46_datumHashOfReadsTheCompactThreeListOutput() {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) 0x5A);
    byte[] threeList =
        new CborWriter()
            .writeArrayHeader(3)
            .writeBytes(new byte[] {0x60}) // address
            .writeUInt(2_000_000) // value
            .writeBytes(hash)
            .toByteArray();
    assertEquals(HEX.formatHex(hash), DeployGateCheckMain.datumHashOf(threeList));
    // (+) the map form with an inline-hash key 2 is still read.
    byte[] mapForm =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeBytes(new byte[] {0x60})
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(hash)
            .toByteArray();
    assertEquals(HEX.formatHex(hash), DeployGateCheckMain.datumHashOf(mapForm));
    // (-) no datum: the 2-element legacy form, a map without key 2, a non-32-byte third element.
    byte[] twoList =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(new byte[] {0x60})
            .writeUInt(2_000_000)
            .toByteArray();
    assertEquals(null, DeployGateCheckMain.datumHashOf(twoList));
    byte[] shortHash =
        new CborWriter()
            .writeArrayHeader(3)
            .writeBytes(new byte[] {0x60})
            .writeUInt(2_000_000)
            .writeBytes(new byte[] {1, 2, 3})
            .toByteArray();
    assertEquals(null, DeployGateCheckMain.datumHashOf(shortHash));
  }

  @Test
  @Timeout(30)
  void theLocalNodeServesTheStoreHashAndTheRewardBalance() throws Exception {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) 0x3C);
    byte[] txId = new byte[32];
    Arrays.fill(txId, (byte) 0xAB);
    byte[] txOut =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeBytes(new byte[] {0x60})
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(hash)
            .toByteArray();
    Path dir = Path.of("/tmp", "ws24-store-" + System.nanoTime());
    Path socket = Path.of("/tmp", "ws24-" + System.nanoTime() + ".sock");
    Files.createDirectories(dir);
    byte[] stake = HEX.parseHex(MEMBER_HASH);
    long slot = 1433L * 86_400L;
    try (RawUtxoStore utxo =
            RawUtxoStore.build(dir, List.of(new RawUtxoStore.Entry(txId, 0, txOut)).iterator());
        NodeToClientServer server =
            DeployGateHarnessMain.serveStore(
                socket, 2, utxo, slot, Map.of(MEMBER_HASH, 5_108_859L))) {
      server.start();
      try (NodeToClientSession session = NodeToClientSession.connect(socket, 2, Duration.ofSeconds(5))) {
        assertEquals(1433L, DeployGateCheckMain.readEpoch(session, 6));
        assertEquals(5_108_859L, DeployGateCheckMain.readReward(session, 6, stake));
        assertEquals(HEX.formatHex(hash), DeployGateCheckMain.readDatumHash(session, 6, txId, 0));
      }
    } finally {
      Files.deleteIfExists(socket);
      Files.deleteIfExists(dir.resolve("utxo.idx"));
      Files.deleteIfExists(dir.resolve("utxo.dat"));
      Files.deleteIfExists(dir);
    }
  }
}
