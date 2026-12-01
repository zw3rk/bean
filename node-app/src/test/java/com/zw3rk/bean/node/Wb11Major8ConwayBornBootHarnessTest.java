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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WB-11: a single producer boots the workbench major-8 Conway-born genesis and forges. The
 * genesis is the committed {@code genesis/wb11-major8} fixture (Shelley major 8, all-zero
 * Shelley..Conway schedule in the sibling {@code config.json}) with one synthetic pool
 * registered in {@code staking} and funded in {@code initialFunds} — the workbench plutus /
 * ci-test-hydra shape, which Bean previously refused.
 *
 * <ul>
 *   <li>(+) the boot wires a producer, the followed params keep major 8 (no 9.0 lift: the
 *       schedule is configuration-triggered, upstream carries {@code bppProtocolVersion} over),
 *       the PlutusV1 cost models from the alonzo sibling are served, and the forged blocks are
 *       Conway arm-7 with header major 8.
 *   <li>(−) the same genesis with a gapped schedule, and with a Dijkstra-born schedule on the
 *       Conway-ledger major, never builds genesis params: {@link FromGenesisParamFollower#build}
 *       — the exact seam the boot consumes — reports the refusal.
 * </ul>
 */
final class Wb11Major8ConwayBornBootHarnessTest {

  private static final HexFormat HEX = HexFormat.of();

  /** Minutes to wait for forged blocks; a timeout here reports laptop load, not a verdict. */
  private static final long FORGE_WAIT_MS = 300_000L;

  private static byte[] seedBytes(int base, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (base + i);
    }
    return a;
  }

  /** The synthetic pool's keys: cold (Ed25519), VRF, KES — the B22 recipe. */
  private record PoolKeys(byte[] coldSecret, byte[] coldVkey, Vrf.KeyPair vrf, Sum6Kes.SignKey kes) {}

  private static PoolKeys poolKeys() {
    byte[] coldSecret = seedBytes(21, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(seedBytes(22, Vrf.SEED_SIZE));
    Sum6Kes.SignKey kes = Sum6Kes.genKey(seedBytes(23, Sum6Kes.SEED_SIZE));
    return new PoolKeys(coldSecret, coldVkey, vrf, kes);
  }

  private static Path poolDir(Path root, PoolKeys keys) throws Exception {
    Path dir = Files.createDirectories(root.resolve("pool-keys"));
    Files.writeString(
        dir.resolve("kes.skey"),
        "{\"cborHex\":\""
            + HEX.formatHex(new CborWriter().writeBytes(Sum6Kes.serialize(keys.kes())).toByteArray())
            + "\"}");
    Files.writeString(
        dir.resolve("vrf.skey"),
        "{\"cborHex\":\""
            + HEX.formatHex(new CborWriter().writeBytes(keys.vrf().secretKey()).toByteArray())
            + "\"}");
    OperationalCert opcert =
        OperationalCert.issue(keys.coldSecret(), Sum6Kes.verificationKey(keys.kes()), 0, 0);
    Files.writeString(
        dir.resolve("opcert.cert"),
        "{\"cborHex\":\""
            + HEX.formatHex(
                new CborWriter()
                    .writeArrayHeader(2)
                    .writeArrayHeader(4)
                    .writeBytes(opcert.hotKesVKey())
                    .writeUInt(opcert.counter())
                    .writeUInt(opcert.kesPeriod())
                    .writeBytes(opcert.coldSignature())
                    .writeBytes(keys.coldVkey())
                    .toByteArray())
            + "\"}");
    return dir;
  }

  private static String resource(String name) throws Exception {
    try (InputStream in =
        Wb11Major8ConwayBornBootHarnessTest.class.getResourceAsStream(
            "/genesis/wb11-major8/" + name)) {
      assertNotNull(in, "missing fixture genesis/wb11-major8/" + name);
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /**
   * The boot directory: the wb11-major8 fixtures with the synthetic pool registered and funded,
   * the system start rewound to a minute ago (1-second slots), and the Conway-born schedule in
   * the sibling {@code config.json} the boot reads beside {@code --shelley-genesis}.
   */
  private static Path genesisDir(Path root, PoolKeys keys, String scheduleJson) throws Exception {
    Path dir = Files.createDirectories(root.resolve("genesis"));
    String poolId = HEX.formatHex(Blake2b.hash224(keys.coldVkey()));
    byte[] stakeVkey = Ed25519.derivePublicKey(seedBytes(31, Ed25519.SECRET_KEY_SIZE));
    byte[] payVkey = Ed25519.derivePublicKey(seedBytes(32, Ed25519.SECRET_KEY_SIZE));
    String stakeHash = HEX.formatHex(Blake2b.hash224(stakeVkey));
    String payHash = HEX.formatHex(Blake2b.hash224(payVkey));
    // Testnet base address: header 0x00, payment hash, stake hash.
    String baseAddr = "00" + payHash + stakeHash;
    String vrfHash = HEX.formatHex(Blake2b.hash256(keys.vrf().verificationKey()));

    String shelley = resource("genesis.shelley.json");
    // Rewind the system start so the boot forges at low slots in epoch 0.
    String systemStart = Instant.now().minusSeconds(60).toString();
    shelley = replaceOnce(shelley, "\"systemStart\": \"2026-11-26T11:51:50Z\"",
        "\"systemStart\": \"" + systemStart + "\"");
    // Fund the base address carrying the stake credential.
    shelley = replaceOnce(shelley, "\"initialFunds\": {}", "\"initialFunds\":{\"" + baseAddr
        + "\":1000000000000000}");
    // Register the pool and delegate the funded stake credential to it (in place: the fixture
    // already carries an empty staking block).
    String staking =
        "\"staking\": {\"pools\":{\"" + poolId + "\":{\"pledge\":0,\"cost\":0,\"margin\":0,"
            + "\"vrf\":\"" + vrfHash + "\","
            + "\"accountAddress\":{\"credential\":{\"keyHash\":\"" + stakeHash + "\"}}}},"
            + "\"stake\":{\"" + stakeHash + "\":\"" + poolId + "\"}}";
    shelley = replaceOnce(
        shelley,
        "\"staking\": {\n    \"pools\": {},\n    \"stake\": {}\n  }", staking);
    Path shelleyFile = dir.resolve("genesis.shelley.json");
    Files.writeString(shelleyFile, shelley);
    Files.writeString(dir.resolve("alonzo-genesis.json"), resource("genesis.alonzo.json"));
    Files.writeString(dir.resolve("conway-genesis.json"), resource("genesis.conway.json"));
    Files.writeString(dir.resolve("config.json"), scheduleJson);
    return shelleyFile;
  }

  private static String replaceOnce(String json, String from, String to) {
    int at = json.indexOf(from);
    if (at < 0 || json.indexOf(from, at + from.length()) >= 0) {
      throw new IllegalStateException("fixture text not unique: " + from);
    }
    return json.substring(0, at) + to + json.substring(at + from.length());
  }

  private static String conwayBornSchedule() {
    return "{\"ShelleyGenesisFile\":\"genesis.shelley.json\","
        + "\"AlonzoGenesisFile\":\"genesis.alonzo.json\","
        + "\"ConwayGenesisFile\":\"genesis.conway.json\","
        + "\"TestShelleyHardForkAtEpoch\":0,\"TestAllegraHardForkAtEpoch\":0,"
        + "\"TestMaryHardForkAtEpoch\":0,\"TestAlonzoHardForkAtEpoch\":0,"
        + "\"TestBabbageHardForkAtEpoch\":0,\"TestConwayHardForkAtEpoch\":0}";
  }

  /**
   * The era-union arm of a {@code cardanoBlock} ({@code [arm, era_block]}) — Conway 7, Dijkstra
   * 8. The same recipe as {@code ForgeLoopProtocolMajorArmTest}.
   */
  private static int blockUnionArm(byte[] cardanoBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(cardanoBlock));
    r.readArrayHeader(); // [arm, era_block]
    int arm = (int) r.readUInt();
    r.readRawItem(); // era_block
    if (r.hasRemaining()) {
      throw new IllegalStateException("trailing bytes after the cardanoBlock union");
    }
    return arm;
  }

  /**
   * (+) The major-8 Conway-born genesis boots a producer and forges Conway arm-7 blocks stamping
   * major 8, with the alonzo cost models in the followed params.
   */
  @Test
  void major8ConwayBornGenesisBootsAProducerAndForges(@TempDir Path dir) throws Exception {
    PoolKeys keys = poolKeys();
    Path shelleyFile = genesisDir(dir, keys, conwayBornSchedule());
    String[] args = {
      "--network", "devnet",
      "--db-dir", dir.resolve("db").toString(),
      "--socket", dir.resolve("node.socket").toString(),
      "--shelley-genesis", shelleyFile.toString(),
      "--target", "peerless:42",
      "--producer", "--pool-keys", poolDir(dir, keys).toString(),
    };
    BootProbe[] box = new BootProbe[1];
    Thread node =
        Thread.ofPlatform()
            .daemon()
            .name("wb11-major8-producer")
            .start(
                () -> {
                  try {
                    FullNodeMain.run(args, probe -> box[0] = probe);
                  } catch (RuntimeException e) {
                    throw e;
                  } catch (Exception e) {
                    throw new RuntimeException(e);
                  }
                });
    try {
      long deadline = System.currentTimeMillis() + FORGE_WAIT_MS;
      BootProbe probe = null;
      while (probe == null && System.currentTimeMillis() < deadline) {
        probe = box[0];
        if (probe == null) {
          Thread.sleep(500);
        }
      }
      assertNotNull(probe, "the hook must observe a BootProbe (laptop load can stall the boot)");
      assertTrue(probe.producerMode(), "the boot is a producer boot");
      assertTrue(
          probe.mempool().isFullValidationEnabled(),
          "the from-genesis arm promotes the mempool to full validation");
      assertNotNull(
          probe.paramFollower(), "a from-genesis boot wires the genesis param follower");

      // The followed params keep the genesis major (no 9.0 lift on a scheduled birth) and serve
      // the alonzo PlutusV1 cost model.
      com.zw3rk.bean.ledger.conway.ProtocolParams followed = null;
      while (System.currentTimeMillis() < deadline) {
        followed = probe.paramFollower().current();
        if (followed != null && followed.costModels() != null
            && followed.costModels().containsLanguage(CostModels.PLUTUS_V1)) {
          break;
        }
        Thread.sleep(1_000);
      }
      assertNotNull(followed, "the follower must publish followed params");
      assertTrue(
          followed.costModels().containsLanguage(CostModels.PLUTUS_V1),
          "the alonzo sibling's PlutusV1 cost model is served");

      // Wait for the forge to adopt its own blocks, then judge the tip.
      long version = probe.chainDb().tipVersion();
      var tip = probe.chainDb().tip();
      while ((tip.isEmpty() || tip.get().blockNo() < 1)
          && System.currentTimeMillis() < deadline) {
        probe.chainDb().awaitTipChange(version, java.time.Duration.ofSeconds(30));
        version = probe.chainDb().tipVersion();
        tip = probe.chainDb().tip();
      }
      assertTrue(tip.isPresent() && tip.get().blockNo() >= 1,
          "the producer must forge past genesis within the wait (f=0.05, 1s slots)");
      var forged = tip.get();
      BlockHeader header = BlockHeader.decode(forged.header());
      assertEquals(Era.CONWAY.telescopeIndex(), header.eraIndex(), "forged in the Conway era");
      assertEquals(8L, header.protocolMajor(), "stamping the kept genesis major 8");
      assertEquals(7, blockUnionArm(forged.body()), "Conway arm-7 block");
      assertEquals(
          Era.CONWAY.blockArm(),
          blockUnionArm(forged.body()),
          "arm matches the Era registry");
    } finally {
      node.interrupt();
    }
  }

  /**
   * (−) The same genesis with a malformed schedule never builds genesis params: a gapped
   * schedule, and a Dijkstra-born schedule on the Conway-ledger major, both report the refusal
   * through the exact seam the boot consumes.
   */
  @Test
  void malformedScheduleNeverBuildsGenesisParams(@TempDir Path dir) throws Exception {
    PoolKeys keys = poolKeys();
    String gapped =
        conwayBornSchedule().replace(",\"TestMaryHardForkAtEpoch\":0", "");
    Path gappedShelley = genesisDir(dir.resolve("gapped"), keys, gapped);
    FromGenesisParamFollower.Built gappedBuilt =
        FromGenesisParamFollower.build(
            gappedShelley, ShelleyGenesis.parse(Files.readString(gappedShelley)));
    assertTrue(gappedBuilt.state() == null, "a gapped schedule builds nothing");
    assertTrue(
        gappedBuilt.why() != null && gappedBuilt.why().contains("Allegra"),
        "the refusal names the birth era: " + gappedBuilt.why());

    String dijkstraBorn =
        conwayBornSchedule()
            .replace("}", ",\"TestDijkstraHardForkAtEpoch\":0}");
    Path dijkstraShelley = genesisDir(dir.resolve("dijkstra"), keys, dijkstraBorn);
    // Major 10 is a Conway ledger on a Dijkstra-born chain ("major": 8 is unique on disk).
    String major10 =
        replaceOnce(Files.readString(dijkstraShelley), "\"major\": 8", "\"major\": 10");
    Files.writeString(dijkstraShelley, major10);
    FromGenesisParamFollower.Built dijkstraBuilt =
        FromGenesisParamFollower.build(
            dijkstraShelley, ShelleyGenesis.parse(Files.readString(dijkstraShelley)));
    assertTrue(dijkstraBuilt.state() == null, "a Dijkstra birth on major 10 builds nothing");
    assertTrue(
        dijkstraBuilt.why() != null && dijkstraBuilt.why().contains("only on a Dijkstra ledger"),
        "the refusal names the Dijkstra-ledger rule: " + dijkstraBuilt.why());
  }
}
