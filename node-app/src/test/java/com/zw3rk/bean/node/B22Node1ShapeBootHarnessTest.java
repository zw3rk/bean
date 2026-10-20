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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Mempool;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * NDC-B22 on node-1's configuration shape (mainnet block producer, deploy/node1-b22 backport onto
 * 1f90b9f19): the <b>snapshot</b> boot arm, {@code --producer} with a pool key directory, the
 * monitor posture ({@code --monitor}, the same switch as {@code BEAN_ENFORCE_VALIDATION=0}), and
 * node-1's {@code -Dcardano.bean.ledger.checkpoint=true}. The real boot ({@link FullNodeMain#run}
 * to the follow seam, the {@link FullNodeSnapshotBootHarnessTest} recipe; a separate JVM, see
 * {@code bootHarnessTest} in {@code node-app/build.gradle.kts}) must leave the mempool with
 *
 * <ul>
 *   <li>the mempool armed (full validation over the live UTxO), which is what the NDC-B22 boot
 *       guard in {@code StatefulValidationWiring.armLedgerStateSources} is gated on: monitor
 *       posture ({@code BEAN_ENFORCE_VALIDATION=0}) does not switch the mempool's validation off,
 *       so node-1 is covered by the guard;
 *   <li>the slot-to-epoch map and the ledger-epoch source wired, so the forge state of a slot in a
 *       later epoch than the ledger's is {@code ledgerBoundaryAhead}.
 * </ul>
 *
 * What the producer then does at such a slot (empty body, no EB, counters) is pinned on the same
 * mempool API by {@code Regression_b22_first_block_of_an_epoch_has_an_empty_body}; the booted
 * mempool here has no held transaction, so the supplier would return before the rule.
 *
 * The fixture network is preview (the synthesized snapshot is a preview one); a producer on a
 * public magic refuses an {@code --insecure-snapshot} unless {@code
 * BEAN_ALLOW_INSECURE_PUBLIC_PRODUCER_SNAPSHOT=1}, which {@code bootHarnessTest} sets for its own
 * JVM. The mainnet schedule itself is pinned by {@code
 * Regression_b22_every_boot_arm_wires_the_forge_epoch}. The ledger
 * checkpoint <em>resume</em> is not driven here (no checkpoint exists on a first boot): a resumed
 * tracker reaches the same {@code armLedgerStateSources} call, and an unseeded one reports {@code
 * EPOCH_UNKNOWN}, which fails closed.
 */
final class B22Node1ShapeBootHarnessTest {

  private static final HexFormat HEX = HexFormat.of();

  private static final class StopBoot extends RuntimeException {}

  private static Path previewGenesis(Path dir) throws Exception {
    try (InputStream in =
        B22Node1ShapeBootHarnessTest.class.getResourceAsStream(
            "/genesis/preview-shelley-genesis.json")) {
      assertNotNull(in, "preview genesis fixture");
      Path file = dir.resolve("shelley-genesis.json");
      Files.write(file, in.readAllBytes());
      return file;
    }
  }

  /** A synthetic pool key directory (kes/vrf/opcert), as the Leios key-registration test builds. */
  private static Path poolDir(Path root) throws Exception {
    Path dir = Files.createDirectories(root.resolve("pool-keys"));
    Sum6Kes.SignKey kes = Sum6Kes.genKey(seedBytes(11, Sum6Kes.SEED_SIZE));
    byte[] coldSecret = seedBytes(12, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(seedBytes(13, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, Sum6Kes.verificationKey(kes), 7, 3);
    writeEnvelope(dir.resolve("kes.skey"), Sum6Kes.serialize(kes));
    writeEnvelope(dir.resolve("vrf.skey"), vrf.secretKey());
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
                    .writeBytes(coldVkey)
                    .toByteArray())
            + "\"}");
    return dir;
  }

  private static void writeEnvelope(Path file, byte[] raw) throws Exception {
    Files.writeString(
        file,
        "{\"cborHex\":\"" + HEX.formatHex(new CborWriter().writeBytes(raw).toByteArray()) + "\"}");
  }

  private static byte[] seedBytes(int base, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (base + i);
    }
    return a;
  }

  /**
   * (+/-) Node-1's shape, end to end through the real boot: monitor posture, producer, snapshot
   * arm, ledger checkpoint on. The map and the ledger source are wired: the forge state of a slot
   * of the next epoch is behind the boundary, a slot of the ledger's own epoch is not.
   */
  @Test
  void node1ShapeWiresTheEpochMapAndTheLedgerEpochAndArmsTheEmptyBodyRule(@TempDir Path dir)
      throws Exception {
    String[] args = {
      "--network",
      "preview",
      "--shelley-genesis",
      previewGenesis(dir).toString(),
      "--db-dir",
      dir.toString(),
      "--socket",
      dir.resolve("node.socket").toString(),
      "--snapshot",
      SnapshotBootFixture.writeSnapshotDir(dir).toString(),
      "--insecure-snapshot",
      "--peers",
      "127.0.0.1:3001",
      "--producer",
      "--pool-keys",
      poolDir(dir).toString(),
      "--monitor",
    };
    assertFalse(
        NodeConfig.parse(args).enforceValidation(),
        "--monitor is the BEAN_ENFORCE_VALIDATION=0 posture node-1 runs");
    assertTrue(NodeConfig.parse(args).producerMode(), "a producer");

    String saved = System.getProperty("cardano.bean.ledger.checkpoint");
    System.setProperty("cardano.bean.ledger.checkpoint", "true");
    BootProbe probe;
    try {
      BootProbe[] box = new BootProbe[1];
      BootHooks hook =
          p -> {
            box[0] = p;
            throw new StopBoot();
          };
      assertThrows(StopBoot.class, () -> FullNodeMain.run(args, hook));
      probe = box[0];
    } finally {
      if (saved == null) {
        System.clearProperty("cardano.bean.ledger.checkpoint");
      } else {
        System.setProperty("cardano.bean.ledger.checkpoint", saved);
      }
    }
    assertNotNull(probe, "the hook must observe a BootProbe before run() unwinds");
    assertTrue(probe.producerMode(), "the boot is a producer boot");
    Mempool mempool = probe.mempool();
    assertTrue(
        mempool.isFullValidationEnabled(),
        "the snapshot arm arms the mempool in monitor posture too: the NDC-B22 boot guard is"
            + " gated on exactly this, so node-1 IS covered by it");
    assertNotNull(probe.ledgerStateTracker(), "a producer with no tracker aborts at the guard");

    long epochLength = 86_400L; // preview
    long ledgerEpoch = SnapshotBootFixture.EPOCH;
    long ledgerSlot = SnapshotBootFixture.SLOT;
    EpochSchedule schedule = EpochSchedule.forNetwork("preview");

    // Mid-epoch: the forging slot is in the epoch the ledger has reached -> normal packing.
    Mempool.ForgeValidationState mid = mempool.forgeValidationState(ledgerSlot + 10);
    assertEquals(schedule.epochOf(ledgerSlot + 10), mid.forgeEpoch(), "the map is wired");
    assertEquals(ledgerEpoch, mid.forgeEpoch());
    assertEquals(
        probe.ledgerStateTracker().currentEpoch(),
        mid.ledgerEpoch(),
        "the ledger-epoch source is the booted tracker's own epoch");
    assertEquals(ledgerEpoch, mid.ledgerEpoch());
    assertFalse(Mempool.ledgerBoundaryAhead(mid), "mid-epoch: boundaryEmpty stays 0");

    // The first block of the next epoch, forged on a parent of the ledger's epoch.
    long boundarySlot = (ledgerEpoch + 1) * epochLength;
    Mempool.ForgeValidationState ahead = mempool.forgeValidationState(boundarySlot);
    assertEquals(ledgerEpoch + 1, ahead.forgeEpoch());
    assertEquals(ledgerEpoch, ahead.ledgerEpoch());
    assertTrue(Mempool.ledgerBoundaryAhead(ahead), "the empty-body rule is armed on node-1's shape");
  }
}
