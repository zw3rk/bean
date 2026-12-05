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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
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
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.ScriptIntegrity;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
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
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WB-11: a single producer boots the workbench major-8 Conway-born genesis and forges. The genesis
 * is the committed {@code genesis/wb11-major8} fixture (Shelley major 8, all-zero Shelley..Conway
 * schedule in the sibling {@code config.json}) with one synthetic pool registered in {@code
 * staking} and funded in {@code initialFunds} — the workbench plutus / ci-test-hydra shape, which
 * Bean previously refused.
 *
 * <ul>
 *   <li>(+) the boot wires a producer, the followed params keep major 8 (no 9.0 lift: the schedule
 *       is configuration-triggered, upstream carries {@code bppProtocolVersion} over), the PlutusV1
 *       cost models from the alonzo sibling are served, and the forged blocks are Conway arm-7 with
 *       header major 8.
 *   <li>(−) the same genesis with a gapped schedule, and with a Dijkstra-born schedule on the
 *       Conway-ledger major, never builds genesis params: {@link FromGenesisParamFollower#build} —
 *       the exact seam the boot consumes — reports the refusal.
 * </ul>
 */
final class Wb11Major8ConwayBornBootHarnessTest {

  private static final HexFormat HEX = HexFormat.of();

  /** Minutes to wait for forged blocks; a timeout here reports laptop load, not a verdict. */
  private static final long FORGE_WAIT_MS = 300_000L;

  /**
   * Production installs libsodium at startup before any verification (CRY-1); the admissions below
   * verify signatures, so this JVM must do the same — otherwise the first admission latches the
   * BouncyCastle default and the producer boot's required install fails, whatever order the methods
   * run in.
   */
  @BeforeAll
  static void installNativeCrypto() {
    assertTrue(
        NativeCrypto.installLibsodiumEd25519(),
        "the harness verifies signatures: libsodium must load (the nix dev shell provides it)");
  }

  private static byte[] seedBytes(int base, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (base + i);
    }
    return a;
  }

  /** The synthetic pool's keys: cold (Ed25519), VRF, KES — the B22 recipe. */
  private record PoolKeys(
      byte[] coldSecret, byte[] coldVkey, Vrf.KeyPair vrf, Sum6Kes.SignKey kes) {}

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
            + HEX.formatHex(
                new CborWriter().writeBytes(Sum6Kes.serialize(keys.kes())).toByteArray())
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
   * The boot directory: the wb11-major8 fixtures with the synthetic pool registered and funded, the
   * system start rewound to a minute ago (1-second slots), and the Conway-born schedule in the
   * sibling {@code config.json} the boot reads beside {@code --shelley-genesis}.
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
    shelley =
        replaceOnce(
            shelley,
            "\"systemStart\": \"2026-11-26T11:51:50Z\"",
            "\"systemStart\": \"" + systemStart + "\"");
    // Fund the base address carrying the stake credential.
    shelley =
        replaceOnce(
            shelley,
            "\"initialFunds\": {}",
            "\"initialFunds\":{\"" + baseAddr + "\":1000000000000000}");
    // Register the pool and delegate the funded stake credential to it (in place: the fixture
    // already carries an empty staking block).
    String staking =
        "\"staking\": {\"pools\":{\""
            + poolId
            + "\":{\"pledge\":0,\"cost\":0,\"margin\":0,"
            + "\"vrf\":\""
            + vrfHash
            + "\","
            + "\"accountAddress\":{\"credential\":{\"keyHash\":\""
            + stakeHash
            + "\"}}}},"
            + "\"stake\":{\""
            + stakeHash
            + "\":\""
            + poolId
            + "\"}}";
    shelley =
        replaceOnce(shelley, "\"staking\": {\n    \"pools\": {},\n    \"stake\": {}\n  }", staking);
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
   * The era-union arm of a {@code cardanoBlock} ({@code [arm, era_block]}) — Conway 7, Dijkstra 8.
   * The same recipe as {@code ForgeLoopProtocolMajorArmTest}.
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
      "--network",
      "devnet",
      "--db-dir",
      dir.resolve("db").toString(),
      "--socket",
      dir.resolve("node.socket").toString(),
      "--shelley-genesis",
      shelleyFile.toString(),
      "--target",
      "peerless:42",
      "--producer",
      "--pool-keys",
      poolDir(dir, keys).toString(),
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
      assertNotNull(probe.paramFollower(), "a from-genesis boot wires the genesis param follower");

      // The followed params keep the genesis major (no 9.0 lift on a scheduled birth) and serve
      // the alonzo PlutusV1 cost model.
      com.zw3rk.bean.ledger.conway.ProtocolParams followed = null;
      while (System.currentTimeMillis() < deadline) {
        followed = probe.paramFollower().current();
        if (followed != null
            && followed.costModels() != null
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
      while ((tip.isEmpty() || tip.get().blockNo() < 1) && System.currentTimeMillis() < deadline) {
        probe.chainDb().awaitTipChange(version, java.time.Duration.ofSeconds(30));
        version = probe.chainDb().tipVersion();
        tip = probe.chainDb().tip();
      }
      assertTrue(
          tip.isPresent() && tip.get().blockNo() >= 1,
          "the producer must forge past genesis within the wait (f=0.05, 1s slots)");
      var forged = tip.get();
      BlockHeader header = BlockHeader.decode(forged.header());
      assertEquals(Era.CONWAY.telescopeIndex(), header.eraIndex(), "forged in the Conway era");
      assertEquals(8L, header.protocolMajor(), "stamping the kept genesis major 8");
      assertEquals(7, blockUnionArm(forged.body()), "Conway arm-7 block");
      assertEquals(
          Era.CONWAY.blockArm(), blockUnionArm(forged.body()), "arm matches the Era registry");
    } finally {
      node.interrupt();
    }
  }

  /**
   * (−) The same genesis with a malformed schedule never builds genesis params: a gapped schedule,
   * and a Dijkstra-born schedule on the Conway-ledger major, both report the refusal through the
   * exact seam the boot consumes.
   */
  @Test
  void malformedScheduleNeverBuildsGenesisParams(@TempDir Path dir) throws Exception {
    PoolKeys keys = poolKeys();
    String gapped = conwayBornSchedule().replace(",\"TestMaryHardForkAtEpoch\":0", "");
    Path gappedShelley = genesisDir(dir.resolve("gapped"), keys, gapped);
    FromGenesisParamFollower.Built gappedBuilt =
        FromGenesisParamFollower.build(
            gappedShelley, ShelleyGenesis.parse(Files.readString(gappedShelley)));
    assertTrue(gappedBuilt.state() == null, "a gapped schedule builds nothing");
    assertTrue(
        gappedBuilt.why() != null && gappedBuilt.why().contains("Allegra"),
        "the refusal names the birth era: " + gappedBuilt.why());

    String dijkstraBorn = conwayBornSchedule().replace("}", ",\"TestDijkstraHardForkAtEpoch\":0}");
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

  /**
   * (+) A Conway-shape PlutusV1 spend admits on the {@code TestShelleyHardForkAtEpoch: 1} chain
   * through the exact seam the boot consumes: the follower arms the shelley-armed mempool with the
   * birth-era decode floor and the B1 Conway view, so the tag-258 script set only the Conway
   * decoder reads admits at enacted major 8. The same shape with fresh bytes on the pre-WB-11
   * posture (armed, no floor) is refused at decode — the refusal Bean gave before this fix. V1 is
   * the faithful script language here: it is the only language the allocated genesis carries cost
   * models for.
   */
  @Test
  void major8ConwayBornBootAdmitsConwayShapePlutusV1(@TempDir Path dir) throws Exception {
    PoolKeys keys = poolKeys();
    Path shelleyFile = genesisDir(dir, keys, conwayBornSchedule());
    ShelleyGenesis shelley = ShelleyGenesis.parse(Files.readString(shelleyFile));
    FromGenesisParamFollower.Built built = FromGenesisParamFollower.build(shelleyFile, shelley);
    assertNotNull(built.state(), "the Conway-born schedule builds: " + built.why());
    assertEquals(
        java.util.Optional.of(Era.CONWAY), built.birth(), "the birth era is the decode floor");

    java.util.Map<Transaction.Input, UtxoEntry> utxo = new java.util.HashMap<>();
    Transaction.Input spent = B4Rig.fundScriptV1(utxo, 0, 5_000_000);
    Transaction.Input coll = B4Rig.fund(utxo, 1, 6_000_000);
    // Fresh inputs for the negative control below: distinct bytes, same shape.
    Transaction.Input spentB = B4Rig.fundScriptV1(utxo, 2, 5_000_000);
    Transaction.Input collB = B4Rig.fund(utxo, 3, 6_000_000);
    ProtocolParams view = SnapshotLoader.protocolParamsFromArray(built.state().enactedArrayFor(0));
    assertTrue(
        view.costModels().containsLanguage(CostModels.PLUTUS_V1),
        "the B1 Conway view serves the alonzo V1 cost model");
    long mem = 5_000_000L;
    long steps = 2_000_000_000L;
    byte[] sizing =
        B4Rig.plutusSpendV1(spent, 5_000_000, coll, 700_000, mem, steps, view.costModels(), 8);
    long fee =
        view.minFeeExact(
                    B4Rig.minFeeSize(sizing),
                    0,
                    java.math.BigInteger.valueOf(mem),
                    java.math.BigInteger.valueOf(steps))
                .longValueExact()
            + 1_000;
    byte[] tx = B4Rig.plutusSpendV1(spent, 5_000_000, coll, fee, mem, steps, view.costModels(), 8);
    byte[] txFloorless =
        B4Rig.plutusSpendV1(spentB, 5_000_000, collB, fee + 7, mem, steps, view.costModels(), 8);

    Mempool withFloor = Mempool.witnessesValid(1 << 22);
    assertTrue(
        FullNodeMain.armFromGenesisMempool(withFloor, new java.util.HashMap<>(utxo), shelley, 0),
        "the shelley-genesis arming the boot performs");
    assertNotNull(
        FromGenesisParamFollower.arm(built, withFloor, true),
        "the follower arms the mempool on the Conway-born schedule");
    assertEquals(
        Era.CONWAY.protocolMajorLow(), withFloor.decodeFloorMajor(), "the birth-era floor");
    Mempool.Result admitted = withFloor.admit(tx, true);
    assertInstanceOf(
        Mempool.Accepted.class,
        admitted,
        "the Conway shape admits at enacted major 8: " + B4Rig.describe(admitted));

    // The negative control reuses the same armed mempool with fresh bytes (the mempool dedups
    // resubmissions without re-decoding, so replaying tx would vacate the check): resetting the
    // floor to the pre-WB-11 posture must refuse the same shape at decode. Only the floor
    // differs — parameters, cost models and UTxO are identical.
    withFloor.setDecodeFloorMajor(0);
    assertEquals(0, withFloor.decodeFloorMajor(), "the floor resets");
    Mempool.Result refused = withFloor.admit(txFloorless, true);
    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            refused,
            "with the floor reset the same shape is refused: " + B4Rig.describe(refused));
    assertTrue(
        rejected.reason() != null && !rejected.reason().isEmpty(), "the refusal names its cause");
  }

  /**
   * (+) The empty-redeemer default of {@code script_data_hash} follows the judging era: on the
   * Conway-born chain at major 8 a transaction with witness datums but no redeemers declares the
   * Conway map-form default ({@code 0xA0}), and the floor-armed mempool accepts it. The (−) halves
   * pin the fork: with the floor reset the same declaration mismatches (the default falls back to
   * the Babbage list-form {@code 0x80}), and on the pre-WB-11 posture the {@code 0x80} declaration
   * admits while the {@code 0xA0} one is refused — exactly the pre-fix behavior. The datum rides a
   * reference input (allowed as supplemental without spending the script).
   */
  @Test
  void major8ConwayBornScriptDataHashUsesTheConwayEmptyRedeemerDefault(@TempDir Path dir)
      throws Exception {
    PoolKeys keys = poolKeys();
    Path shelleyFile = genesisDir(dir, keys, conwayBornSchedule());
    ShelleyGenesis shelley = ShelleyGenesis.parse(Files.readString(shelleyFile));
    FromGenesisParamFollower.Built built = FromGenesisParamFollower.build(shelleyFile, shelley);
    assertNotNull(built.state(), "the Conway-born schedule builds: " + built.why());
    ProtocolParams view = SnapshotLoader.protocolParamsFromArray(built.state().enactedArrayFor(0));

    java.util.Map<Transaction.Input, UtxoEntry> utxo = new java.util.HashMap<>();
    Transaction.Input spent = B4Rig.fund(utxo, 20, 6_000_000);
    Transaction.Input scriptRef = B4Rig.fundScriptV1(utxo, 21, 5_000_000);
    byte[] datums = new CborWriter().writeArrayHeader(1).writeEncoded(B4Rig.V1_DATUM).toByteArray();
    byte[] witnessForHash =
        new CborWriter().writeMapHeader(1).writeUInt(4).writeEncoded(datums).toByteArray();
    byte[] declared9 =
        ScriptIntegrity.scriptDataHash(witnessForHash, Set.of(), view.costModels(), 9)
            .orElseThrow(() -> new AssertionError("the Conway default binds a hash"));
    byte[] declared8 =
        ScriptIntegrity.scriptDataHash(witnessForHash, Set.of(), view.costModels(), 8)
            .orElseThrow(() -> new AssertionError("the Babbage default binds a hash"));
    assertTrue(!java.util.Arrays.equals(declared9, declared8), "the defaults differ by era");

    long feeSizing = 700_000L;
    long spendable = 6_000_000L;
    java.util.function.BiFunction<byte[], Long, byte[]> spendWith =
        (declared, fee) -> {
          java.util.Map<Integer, byte[]> body = new java.util.HashMap<>();
          body.put(0, B4Rig.inputs(spent));
          body.put(1, B4Rig.outputs(spendable - fee));
          body.put(2, B4Rig.uint(fee));
          body.put(11, new CborWriter().writeBytes(declared).toByteArray());
          body.put(18, B4Rig.refInputs(scriptRef));
          return B4Rig.signed(body, Map.of(4, datums));
        };
    byte[] sizing = spendWith.apply(declared9, feeSizing);
    long fee =
        view.minFeeExact(
                    B4Rig.minFeeSize(sizing),
                    0,
                    java.math.BigInteger.ZERO,
                    java.math.BigInteger.ZERO)
                .longValueExact()
            + 1_000;
    // Fresh bytes per admission (the pool dedups resubmissions without re-decoding).
    byte[] txDeclared9 = spendWith.apply(declared9, fee);
    byte[] txDeclared8 = spendWith.apply(declared8, fee + 11);
    byte[] txDeclared9Fresh = spendWith.apply(declared9, fee + 13);

    Mempool withFloor = Mempool.witnessesValid(1 << 22);
    assertTrue(
        FullNodeMain.armFromGenesisMempool(withFloor, new java.util.HashMap<>(utxo), shelley, 0));
    assertNotNull(FromGenesisParamFollower.arm(built, withFloor, true));
    Mempool.Result admitted = withFloor.admit(txDeclared9, true);
    assertInstanceOf(
        Mempool.Accepted.class,
        admitted,
        "the 0xA0 declaration admits at major 8 with the floor: " + B4Rig.describe(admitted));

    withFloor.setDecodeFloorMajor(0);
    Mempool.Result mismatchFloorless = withFloor.admit(txDeclared9Fresh, true);
    assertInstanceOf(
        Mempool.Rejected.class,
        mismatchFloorless,
        "without the floor the 0xA0 declaration mismatches: " + B4Rig.describe(mismatchFloorless));

    Mempool noFloor = Mempool.witnessesValid(1 << 22);
    assertTrue(
        FullNodeMain.armFromGenesisMempool(noFloor, new java.util.HashMap<>(utxo), shelley, 0));
    Mempool.Result admittedLegacy = noFloor.admit(txDeclared8, true);
    assertInstanceOf(
        Mempool.Accepted.class,
        admittedLegacy,
        "the pre-WB-11 posture admits the 0x80 declaration: " + B4Rig.describe(admittedLegacy));
    Mempool.Result refusedLegacy = noFloor.admit(txDeclared9, true);
    assertInstanceOf(
        Mempool.Rejected.class,
        refusedLegacy,
        "the pre-WB-11 posture refuses the 0xA0 declaration: " + B4Rig.describe(refusedLegacy));
  }

  /**
   * (+) Without a schedule the genesis major alone decides (the LedgerStage widening both reviewers
   * flagged is intended: the birth era decides, scheduled or not). Major 9 with no {@code
   * config.json} beside the genesis builds the 31-entry Conway state — the same B1 the scheduled
   * Conway birth builds.
   */
  @Test
  void unscheduledConwayMajorBuildsTheConwayState(@TempDir Path dir) throws Exception {
    PoolKeys keys = poolKeys();
    Path shelleyFile = genesisDir(dir, keys, conwayBornSchedule());
    Files.delete(shelleyFile.resolveSibling("config.json"));
    String shelley9 = replaceOnce(Files.readString(shelleyFile), "\"major\": 8", "\"major\": 9");
    Files.writeString(shelleyFile, shelley9);
    FromGenesisParamFollower.Built built =
        FromGenesisParamFollower.build(shelleyFile, ShelleyGenesis.parse(shelley9));
    assertNotNull(built.state(), "unscheduled major 9 builds B1: " + built.why());
    assertEquals(Optional.of(Era.CONWAY), built.birth(), "the legacy rule births Conway");
  }
}
