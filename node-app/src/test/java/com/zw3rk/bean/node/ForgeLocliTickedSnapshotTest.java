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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.ForgeTrace;
import com.zw3rk.bean.consensus.LeiosHeaderMode;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The {@code Forge.Loop.ForgeTickedLedgerState} / {@code ForgingMempoolSnapshot} lines through the
 * production listener: upstream's shapes with bean's real forge parent and mempool sync point,
 * emitted in upstream order (tick, snapshot, forged).
 */
final class ForgeLocliTickedSnapshotTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final Ratio ONE = Ratio.of(1, 1);
  private static final byte[] NONCE = bytes(4, 32);

  @Test
  void genesisForgeEmitsGenesisFormsInUpstreamOrder(@TempDir Path dir) throws Exception {
    ForgeLoop loop = loop(dir);
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.publishRevalidatedAt(LedgerPoint.ORIGIN);
    LocliForgeCapture capture = new LocliForgeCapture();
    capture.install();
    try {
      loop.setForgeTrace(LocliForgeCapture.listener());
      loop.setMempoolSyncPointSupplier(() -> ProducerWiring.mempoolSyncPoint(mempool));

      loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();

      String text = capture.text();
      String ticked = line(text, "Forge.Loop.ForgeTickedLedgerState");
      assertTrue(ticked.contains("\"kind\":\"TraceForgeTickedLedgerState\""), ticked);
      assertTrue(ticked.contains("\"prev\":\"genesis (origin)\""), ticked);
      assertTrue(ticked.contains("\"slot\":100"), ticked);
      assertTrue(ticked.contains("\"sev\":\"Debug\""), ticked);
      String snapshot = line(text, "Forge.Loop.ForgingMempoolSnapshot");
      assertTrue(snapshot.contains("\"kind\":\"TraceForgingMempoolSnapshot\""), snapshot);
      assertTrue(snapshot.contains("\"prev\":\"genesis (origin)\""), snapshot);
      assertTrue(snapshot.contains("\"mempoolHash\":\"genesis\""), snapshot);
      assertTrue(snapshot.contains("\"mempoolSlot\":0"), snapshot);
      assertTrue(snapshot.contains("\"slot\":100"), snapshot);
      assertTrue(snapshot.contains("\"sev\":\"Debug\""), snapshot);
      List<String> names = LocliForgeCapture.namespaces(text);
      int tickedAt = names.indexOf("Forge.Loop.ForgeTickedLedgerState");
      int snapshotAt = names.indexOf("Forge.Loop.ForgingMempoolSnapshot");
      int forgedAt = names.indexOf("Forge.Loop.ForgedBlock");
      assertTrue(tickedAt >= 0 && snapshotAt > tickedAt && forgedAt > snapshotAt,
          "tick, then snapshot, then forged: " + names);
    } finally {
      capture.uninstall();
    }
  }

  @Test
  void laterForgeNamesTheParentAndSyncPoint(@TempDir Path dir) throws Exception {
    ForgeLoop loop = loop(dir);
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    LocliForgeCapture capture = new LocliForgeCapture();
    capture.install();
    try {
      loop.setForgeTrace(LocliForgeCapture.listener());
      loop.setMempoolSyncPointSupplier(() -> ProducerWiring.mempoolSyncPoint(mempool));

      ForgeLoop.Forged first = loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
      mempool.publishRevalidatedAt(new LedgerPoint(first.slot(), first.hash()));
      capture.reset();
      loop.forgeSlot(101, NONCE, ONE, ONE).orElseThrow();

      String text = capture.text();
      String hex = LocliTraceHookup.hex(first.hash());
      String ticked = line(text, "Forge.Loop.ForgeTickedLedgerState");
      assertTrue(ticked.contains("\"prev\":\"" + hex + "@100\""), ticked);
      String snapshot = line(text, "Forge.Loop.ForgingMempoolSnapshot");
      assertTrue(snapshot.contains("\"prev\":\"" + hex + "@100\""), snapshot);
      assertTrue(snapshot.contains("\"mempoolHash\":\"" + hex + "\""), snapshot);
      assertTrue(snapshot.contains("\"mempoolSlot\":101"), snapshot);
    } finally {
      capture.uninstall();
    }
  }

  @Test
  void unknownSyncPointWritesNeitherLine(@TempDir Path dir) throws Exception {
    ForgeLoop loop = loop(dir);
    LocliForgeCapture capture = new LocliForgeCapture();
    capture.install();
    try {
      loop.setForgeTrace(LocliForgeCapture.listener());
      loop.setMempoolSyncPointSupplier(Optional::empty);

      loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();

      String text = capture.text();
      assertFalse(text.contains("ForgeTickedLedgerState"), text);
      assertFalse(text.contains("ForgingMempoolSnapshot"), text);
      assertTrue(text.contains("\"ns\":\"Forge.Loop.ForgedBlock\""), text);
    } finally {
      capture.uninstall();
    }
  }

  @Test
  void pointRendering() {
    assertEquals("genesis (origin)", ProducerWiring.prevPoint(Optional.empty()));
    ImmutableDb.StoredBlock tip = new ImmutableDb.StoredBlock(7L, 100L, bytes(9, 32),
        new byte[0], new byte[0]);
    assertEquals(
        LocliTraceHookup.hex(bytes(9, 32)) + "@100",
        ProducerWiring.prevPoint(Optional.of(tip)));
    assertTrue(ProducerWiring.mempoolSyncPoint(null).isEmpty());
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    assertTrue(ProducerWiring.mempoolSyncPoint(mempool).isEmpty(), "never reconciled");
    mempool.publishRevalidatedAt(LedgerPoint.ORIGIN);
    Optional<ForgeTrace.MempoolSyncPoint> origin = ProducerWiring.mempoolSyncPoint(mempool);
    assertTrue(origin.isPresent());
    assertEquals(0, origin.get().tipHash().length);
    assertEquals(-1L, origin.get().tipSlot());
    assertEquals(0L, origin.get().judgedSlot());
    mempool.publishRevalidatedAt(new LedgerPoint(100L, bytes(9, 32)));
    Optional<ForgeTrace.MempoolSyncPoint> synced = ProducerWiring.mempoolSyncPoint(mempool);
    assertTrue(synced.isPresent());
    assertEquals(100L, synced.get().tipSlot());
    assertEquals(101L, synced.get().judgedSlot(), "ticked successor of the tip");
  }

  private static String line(String text, String ns) {
    String needle = "\"ns\":\"" + ns + "\"";
    int at = text.indexOf(needle);
    assertTrue(at >= 0, "missing " + ns + " in:\n" + text);
    int start = text.lastIndexOf('{', at);
    int end = text.indexOf('\n', at);
    return text.substring(start, end < 0 ? text.length() : end);
  }

  private static ForgeLoop loop(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    ForgeLoop loop =
        new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, 12, 0);
    loop.setLeiosHeaderMode(LeiosHeaderMode.V2);
    return loop;
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }
}
