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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import com.zw3rk.bean.storage.EbTxStore;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * BF-3 (b): after a restart the live fold resolves a certified EB's closure from the durable {@code
 * eb-txs} sidecar ({@link LeiosSidecarClosures#live}). Before the fix nothing re-hashed those bytes
 * against the EB: the record's CRC-32 is the only check, so a record whose bytes changed under a
 * still-valid CRC (rot plus a CRC collision, or bytes that were wrong when written) was folded as
 * the certified closure. Now every keyed read re-hashes. By default (MONITOR, owner rule: count
 * first) a mismatch is counted and logged and the record still served; with {@code
 * -Dcardano.bean.leios.ebTxStore.rehash=enforce} it is refused, dropped from the index, re-fetched,
 * and persisted again.
 */
final class Regression_bf3_stored_closure_rehash_on_restart {

  private static final long ANNOUNCE_SLOT = 100L;

  private static final List<byte[]> CLOSURE =
      List.of(new byte[] {(byte) 0x82, 0x01, 0x02}, new byte[] {0x43, 0x0a, 0x0b, 0x0c});

  private static final byte[] EB_HASH = ebHashOf(CLOSURE);

  private static byte[] ebHashOf(List<byte[]> txs) {
    List<EndorserBlock.TxRef> refs = new ArrayList<>();
    for (byte[] tx : txs) {
      refs.add(new EndorserBlock.TxRef(Blake2b.hash256(tx), tx.length));
    }
    return new EndorserBlock(refs).id();
  }

  /** Records what the decorator folded. */
  private static final class Recording implements BlockSink {
    int folded;
    List<byte[]> ebSeen;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
      folded++;
      ebSeen = endorserBlockTxBodies;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.of(new LedgerPoint(42, new byte[32]));
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  /** One node run: a fresh process (nothing in memory) folding the announcer and its CertRB. */
  private static final class Run {
    final AtomicInteger fetches = new AtomicInteger();
    final Recording rec = new Recording();
  }

  private static Run foldAfterRestart(EbTxStore sidecar) {
    Run run = new Run();
    // The in-memory sources start empty, as after a restart; the network fetch lands the honest
    // closure there, exactly as LeiosEbFollower deposits into the relay store.
    Map<Long, List<byte[]>> inMemory = new ConcurrentHashMap<>();
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            run.rec,
            LeiosSidecarClosures.live(
                (slot, ebHash) -> Optional.ofNullable(inMemory.get(slot)), sidecar),
            null,
            0,
            (announceSlot, ebHash) -> {
              run.fetches.incrementAndGet();
              inMemory.put(announceSlot, CLOSURE);
              return true;
            });
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            ANNOUNCE_SLOT,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(EB_HASH, 1082),
            false,
            null,
            List.of());
    sink.applyBlock(new LedgerPoint(ANNOUNCE_SLOT, announcer.headerHash()), announcer.block());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            111,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    sink.applyBlock(new LedgerPoint(111, certRb.headerHash()), certRb.block());
    return run;
  }

  private static EbTxStore open(Path dir) {
    EbTxStore store = new EbTxStore(dir);
    EbTxClosureCheck.attach(store); // what StorageStage does at boot
    return store;
  }

  /** {@link #open} with {@code -Dcardano.bean.leios.ebTxStore.rehash=enforce} set at boot. */
  private static EbTxStore openEnforcing(Path dir) {
    String prior = System.getProperty(EbTxClosureCheck.PROPERTY);
    System.setProperty(EbTxClosureCheck.PROPERTY, "enforce");
    try {
      return open(dir);
    } finally {
      if (prior == null) {
        System.clearProperty(EbTxClosureCheck.PROPERTY);
      } else {
        System.setProperty(EbTxClosureCheck.PROPERTY, prior);
      }
    }
  }

  /**
   * Flip one byte of the first stored transaction on disk and recompute the record CRC, so the
   * store's own CRC check passes: corruption only a re-hash can see. The file holds one record.
   */
  private static void corruptUnderAValidCrc(Path dir) throws Exception {
    Path data = dir.resolve("eb-txs.dat");
    byte[] file = Files.readAllBytes(data);
    // u32 magic, i64 slot, i32 hashLen, hash, i32 txCount, i32 len0, tx0 bytes ...
    int tx0 = 4 + 8 + 4 + EB_HASH.length + 4 + 4;
    assertArrayEquals(CLOSURE.get(0), java.util.Arrays.copyOfRange(file, tx0, tx0 + 3));
    file[tx0] ^= 0x01;
    CRC32 crc = new CRC32();
    crc.update(file, 4, file.length - 8); // slot .. last tx byte
    ByteBuffer.wrap(file).putInt(file.length - 4, (int) crc.getValue());
    Files.write(data, file);
  }

  @Test
  void byDefaultACorruptedStoredClosureIsCountedAndStillServed(@TempDir Path dir) throws Exception {
    assertEquals(null, System.getProperty(EbTxClosureCheck.PROPERTY), "the default is under test");
    try (EbTxStore first = open(dir)) {
      first.put(ANNOUNCE_SLOT, EB_HASH, CLOSURE);
    }
    corruptUnderAValidCrc(dir);
    long before = EbTxClosureCheck.mismatches();

    try (EbTxStore restarted = open(dir)) {
      Run run = foldAfterRestart(restarted);

      assertEquals(0, run.fetches.get(), "MONITOR: the stored record is still served");
      assertEquals(1, run.rec.folded);
      assertEquals(CLOSURE.get(0)[0] ^ 0x01, run.rec.ebSeen.get(0)[0], "as before the fix");
      assertTrue(restarted.closureCheckMismatches() >= 1, "but the corruption is counted");
      assertTrue(EbTxClosureCheck.mismatches() > before, "in the node-wide metric too");
      assertTrue(restarted.contains(ANNOUNCE_SLOT, EB_HASH), "and the entry is kept");
    }
  }

  @Test
  void withEnforceACorruptedStoredClosureIsRefusedRefetchedAndPersistedAgain(@TempDir Path dir)
      throws Exception {
    try (EbTxStore first = open(dir)) {
      first.put(ANNOUNCE_SLOT, EB_HASH, CLOSURE); // durable from an earlier run
    }
    corruptUnderAValidCrc(dir);
    long before = EbTxClosureCheck.mismatches();

    try (EbTxStore restarted = openEnforcing(dir)) {
      assertTrue(restarted.contains(ANNOUNCE_SLOT, EB_HASH), "the CRC alone still admits it");

      Run run = foldAfterRestart(restarted);

      assertEquals(1, run.fetches.get(), "the corrupted record is NOT held: it is re-fetched");
      assertEquals(1, run.rec.folded, "the CertRB folds the re-fetched closure");
      assertArrayEquals(CLOSURE.get(0), run.rec.ebSeen.get(0), "never the corrupted bytes");
      assertEquals(before + 1, EbTxClosureCheck.mismatches(), "the corruption is counted");
      assertEquals(1, restarted.closureCheckMismatches());
      assertTrue(
          restarted.contains(ANNOUNCE_SLOT, EB_HASH),
          "the write-through persisted the honest closure again (the bad entry was dropped)");
    }

    try (EbTxStore healed = openEnforcing(dir)) {
      Run run = foldAfterRestart(healed);
      assertEquals(0, run.fetches.get(), "after the heal the durable closure is held again");
      assertArrayEquals(CLOSURE.get(0), run.rec.ebSeen.get(0));
      assertEquals(0, healed.closureCheckMismatches());
    }
  }

  @Test
  void anIntactStoredClosureIsHeldWithoutAFetchEvenWithEnforce(@TempDir Path dir) {
    try (EbTxStore first = open(dir)) {
      first.put(ANNOUNCE_SLOT, EB_HASH, CLOSURE);
    }
    long before = EbTxClosureCheck.mismatches();

    try (EbTxStore restarted = openEnforcing(dir)) {
      Run run = foldAfterRestart(restarted);

      assertEquals(0, run.fetches.get(), "an intact closure re-hashes to its key: held");
      assertEquals(1, run.rec.folded);
      assertArrayEquals(CLOSURE.get(1), run.rec.ebSeen.get(1));
      assertEquals(before, EbTxClosureCheck.mismatches());
    }
  }

  @Test
  void onlyAnExplicitEnforceRefusesWrongContentUnderAValidCrc(@TempDir Path dir) {
    assertFalse(EbTxClosureCheck.enforce(null), "unset is MONITOR");
    assertFalse(EbTxClosureCheck.enforce("monitor"));
    assertFalse(EbTxClosureCheck.enforce("yes"), "anything but enforce is MONITOR");
    assertTrue(EbTxClosureCheck.enforce(" ENFORCE "));
    List<byte[]> wrong = List.of(new byte[] {7, 7, 7});
    try (EbTxStore store = open(dir)) {
      store.put(ANNOUNCE_SLOT, EB_HASH, wrong); // valid CRC, wrong content

      assertTrue(store.get(ANNOUNCE_SLOT, EB_HASH).isPresent(), "MONITOR (default) serves it");
      assertEquals(1, store.closureCheckMismatches(), "and counts it");
      assertTrue(store.contains(ANNOUNCE_SLOT, EB_HASH));

      store.setClosureCheck(EbTxClosureCheck::ebHashOf, EbTxClosureCheck.enforce("enforce"));
      assertFalse(store.get(ANNOUNCE_SLOT, EB_HASH).isPresent(), "enforce refuses it");
      assertEquals(2, store.closureCheckMismatches());
      assertFalse(store.contains(ANNOUNCE_SLOT, EB_HASH), "and drops it from the index");
    }
  }

  @Test
  void theReHashAgreesWithTheWireEbHash() {
    // The store check (EndorserBlock.id) and the fetch path (DemoLeiosFetch.Block#computeEbHash)
    // must derive the same EB hash from the same closure, or every stored closure would be refused.
    List<com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.TxRef> refs = new ArrayList<>();
    for (byte[] tx : CLOSURE) {
      refs.add(
          new com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.TxRef(
              Blake2b.hash256(tx), tx.length));
    }
    byte[] wire =
        new com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.Block(refs).computeEbHash();
    assertArrayEquals(wire, EB_HASH);
    assertTrue(EbTxClosureCheck.commits(wire, CLOSURE));
    byte[] big = new byte[70_000]; // a size above 65535 takes the 5-byte uint head
    List<byte[]> mixed = List.of(big, CLOSURE.get(0));
    List<com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.TxRef> mixedRefs =
        new ArrayList<>();
    for (byte[] tx : mixed) {
      mixedRefs.add(
          new com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.TxRef(
              Blake2b.hash256(tx), tx.length));
    }
    assertTrue(
        EbTxClosureCheck.commits(
            new com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.Block(mixedRefs)
                .computeEbHash(),
            mixed));
  }
}
