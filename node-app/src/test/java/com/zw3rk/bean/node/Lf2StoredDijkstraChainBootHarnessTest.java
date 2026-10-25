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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.DijkstraCertificateSlots;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import com.zw3rk.bean.network.protocols.era.DijkstraIntake;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * LF2, step 7 (gate G2 of the Leios flag), at open: a node started without {@code --leios} on a
 * store that holds a Dijkstra block refuses it by name and stops the boot at the storage stage,
 * leaving the store on disk as it was. With {@code --leios} the same store opens.
 *
 * <p>The rule: without {@code ExperimentalHardForksEnabled} a node's ledger never leaves Conway
 * (cardano-node 11.0.1 {@code cardano-node/src/Cardano/Node/Protocol/Cardano.hs:183-185}; Conway
 * 9..11, Dijkstra 12..12 in cardano-ledger {@code a8202cd7f3} {@code
 * libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:127-141} and {@code
 * cardano-ledger-conway-1.22.1.0} {@code :126-140}), and a block of another era than the ledger's
 * is refused ({@code HardForkLedgerErrorWrongEra}, ouroboros-consensus {@code
 * release-ouroboros-consensus-3.0.1.0} {@code
 * Ouroboros/Consensus/HardFork/Combinator/Ledger.hs:246-258}).
 *
 * <p>Runs in the boot-harness JVM: it drives {@link FullNodeMain#run}.
 */
final class Lf2StoredDijkstraChainBootHarnessTest {

  /** Thrown from the hook after the storage stage, to unwind a boot that opened the store. */
  private static final class StorageOpened extends RuntimeException {}

  @TempDir Path dir;

  /**
   * The fixture block is a 10-field header, the w36 shape. A {@code --leios} boot of a w41 genesis
   * (this class's own first test, or an earlier class in the same JVM) arms the header codec for
   * the whole process, which would refuse it, so every test starts and ends on the w36 rules.
   */
  @BeforeEach
  void startOnTheW36HeaderRules() {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.UP_TO_W36);
  }

  @AfterEach
  void restore() {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.UP_TO_W36);
    Era.enableDijkstra(true);
    LeiosPrototype.resetForTesting();
    TxLevelProjection.resetForTesting();
    LeiosKeyRegistrationRule.resetForTesting();
    DijkstraCertificateSlots.resetForTesting();
  }

  /** (−) Without {@code --leios} the stored Dijkstra block stops the boot at the storage stage. */
  @Test
  void withoutLeiosAStoredDijkstraBlockIsRefusedAtOpen() throws Exception {
    Path genesis = genesis();
    Path db = dir.resolve("db");
    storeOneDijkstraBlock(db);
    byte[] sidecar = Files.readAllBytes(db.resolve("volatile-fragment"));
    long before = DijkstraIntake.refused(DijkstraIntake.Intake.STORED_BLOCK);
    List<String> stages = new ArrayList<>();

    DijkstraIntake.Refused refused =
        assertThrows(
            DijkstraIntake.Refused.class,
            () -> FullNodeMain.run(args(genesis, db, false), hooks(stages)));

    assertEquals(DijkstraIntake.Intake.STORED_BLOCK, refused.intake());
    assertEquals(before + 1, DijkstraIntake.refused(DijkstraIntake.Intake.STORED_BLOCK));
    assertEquals(List.of("config", "storage"), stages, "the boot stops while opening the store");
    assertArrayEquals(
        sidecar,
        Files.readAllBytes(db.resolve("volatile-fragment")),
        "the refused open leaves the stored chain on disk as it was");
    String metrics = com.zw3rk.bean.node.perf.MetricsSections.shared().render();
    assertTrue(
        metrics.contains(
            "bean_dijkstra_intake_refused_total{intake=\"stored_block\"} "
                + DijkstraIntake.refused(DijkstraIntake.Intake.STORED_BLOCK)),
        "a boot without --leios exports the refusal counter: " + metrics);
  }

  /** (+) With {@code --leios} the same store opens and the boot goes past the storage stage. */
  @Test
  void withLeiosTheStoredDijkstraBlockOpens() throws Exception {
    Path genesis = genesis();
    Path db = dir.resolve("db");
    storeOneDijkstraBlock(db);
    List<String> stages = new ArrayList<>();

    assertThrows(
        StorageOpened.class, () -> FullNodeMain.run(args(genesis, db, true), hooks(stages)));
    assertTrue(stages.contains("local-services"), "the storage stage completed: " + stages);
  }

  // ----- fixtures --------------------------------------------------------------------------------

  private static BootHooks hooks(List<String> stages) {
    return new BootHooks() {
      @Override
      public void onStage(String stage) {
        stages.add(stage);
        if (stage.equals("local-services")) {
          throw new StorageOpened();
        }
      }

      @Override
      public void onWired(BootProbe probe) {
        throw new StorageOpened(); // never reached: the boot unwinds at local-services
      }
    };
  }

  private String[] args(Path genesis, Path db, boolean leios) {
    List<String> a =
        new ArrayList<>(
            List.of(
                "--network",
                "leios",
                "--db-dir",
                db.toString(),
                "--socket",
                dir.resolve("node.socket").toString(),
                "--shelley-genesis",
                genesis.toString(),
                "--peers",
                "127.0.0.1:3001"));
    if (leios) {
      a.add("--leios");
    }
    return a.toArray(String[]::new);
  }

  private Path genesis() throws Exception {
    Path genesis = dir.resolve("shelley-genesis.json");
    try (InputStream in =
        Lf2StoredDijkstraChainBootHarnessTest.class.getResourceAsStream(
            "/genesis/leios-164-shelley-genesis.json")) {
      Files.write(genesis, in.readAllBytes());
    }
    W36LeiosSibling.writeBeside(genesis);
    return genesis;
  }

  /**
   * A store, as a {@code --leios} node writes it, whose chain is one Dijkstra block on origin: the
   * block is in the volatile suffix, persisted to its sidecar on close.
   */
  private static void storeOneDijkstraBlock(Path db) throws Exception {
    Files.createDirectories(db);
    Era.enableDijkstra(true);
    try (ChainDb chainDb =
        FullNodeMain.openChainDb(
            db,
            null,
            NetworkTarget.resolve("leios"),
            NodeBootstrap.loadSnapshotBundle(null, null, true),
            false,
            108)) {
      assertTrue(chainDb.addBlock(dijkstraBlock(0, 100)), "the --leios store takes the block");
    }
  }

  private static final List<byte[]> SEGMENTS =
      List.of(
          new byte[] {(byte) 0x80}, // transaction_bodies
          new byte[] {(byte) 0x80}, // transaction_witness_sets
          new byte[] {(byte) 0xA0}, // auxiliary_data_set
          new byte[] {(byte) 0x80}, // invalid_transactions
          new byte[] {(byte) 0xF6}, // leios_cert (null)
          new byte[] {(byte) 0xF6}); // peras_cert (null)

  /** bean's legacy segregated Dijkstra ranking block, {@code [8, [header, six segments]]}. */
  static ChainDb.Block dijkstraBlock(long blockNo, long slot) {
    byte[] bareHeader = bareHeader(blockNo, slot);
    byte[] ns8Header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(Era.DIJKSTRA.telescopeIndex())
            .writeCborInCbor(bareHeader)
            .toByteArray();
    CborWriter body =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(Era.DIJKSTRA.blockArm())
            .writeArrayHeader(1 + SEGMENTS.size())
            .writeEncoded(bareHeader);
    SEGMENTS.forEach(body::writeEncoded);
    BlockHeader decoded = BlockHeader.decode(ns8Header);
    return new ChainDb.Block(
        decoded.blockNo(),
        decoded.slot(),
        decoded.headerHash(),
        decoded.prevHash(),
        ns8Header,
        body.toByteArray());
  }

  private static byte[] bareHeader(long blockNo, long slot) {
    int bodySize = SEGMENTS.stream().mapToInt(s -> s.length).sum();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeNull() // the genesis successor's prev_hash
        .writeBytes(filled(32, 0x11))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(bodySize)
        .writeBytes(bodyHash())
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(12)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  /** {@code Blake2b256(‖ Blake2b256(segmentᵢ))} over the six segments. */
  private static byte[] bodyHash() {
    byte[] concatenated = new byte[SEGMENTS.size() * 32];
    for (int i = 0; i < SEGMENTS.size(); i++) {
      System.arraycopy(Blake2b.hash256(SEGMENTS.get(i)), 0, concatenated, i * 32, 32);
    }
    return Blake2b.hash256(concatenated);
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
