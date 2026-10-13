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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import com.zw3rk.bean.storage.EbTxStore;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The live fold's closure resolver was <b>write-through only</b>: it resolved from the in-memory
 * sources ({@code LeiosProducerService.ebTxsFor} / the demo relay store) and PERSISTED what it
 * found to the #193 sidecar, but never READ the sidecar back. Only the boot resolver read it. So a
 * closure already durable on disk was invisible to the live fold — every restart re-downloaded the
 * whole EB history the node already owned, and a CertRB for a durable closure spent its entire
 * targeted-fetch budget and folded body-only when no peer served it in that window.
 */
final class LeiosSidecarClosuresTest {

  /** Records which {@link BlockSink} overload the decorator invoked. */
  private static final class Recording implements BlockSink {
    int bodyOnly;
    int folded;
    List<byte[]> ebSeen;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      bodyOnly++;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
      folded++;
      ebSeen = endorserBlockTxBodies;
    }

    @Override
    public void applyCertifiedBlock(
        LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
      applyBlock(point, rawBlock, certifiedClosure);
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

  @Test
  void aClosureAlreadyInTheSidecarResolvesWithoutANetworkFetch(@TempDir Path dir) throws Exception {
    byte[] announcedEb = filled(32, 0x0E);
    List<byte[]> closure = List.of(new byte[] {9, 8, 7});
    try (EbTxStore sidecar = new EbTxStore(dir)) {
      sidecar.put(100L, announcedEb, closure); // durable from an earlier run

      AtomicInteger fetches = new AtomicInteger();
      Recording rec = new Recording();
      EbFoldingBlockSink sink =
          new EbFoldingBlockSink(
              rec,
              // Nothing in memory — a fresh process, exactly as after a restart.
              LeiosSidecarClosures.live((slot, ebHash) -> Optional.empty(), sidecar),
              null,
              0,
              (announceSlot, ebHash) -> {
                fetches.incrementAndGet();
                return false;
              });

      SyntheticLeiosBlocks.Built announcer =
          SyntheticLeiosBlocks.v2Block(
              1,
              100,
              filled(32, 1),
              SyntheticLeiosBlocks.announcement(announcedEb, 1082),
              false,
              null,
              List.of());
      sink.applyBlock(new LedgerPoint(100, announcer.headerHash()), announcer.block());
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

      assertEquals(0, fetches.get(), "a closure already durable on disk must NOT be re-fetched");
      assertEquals(1, rec.folded, "the sidecar closure folds at the CertRB");
      assertArrayEquals(closure.get(0), rec.ebSeen.get(0));
    }
  }

  @Test
  void theSidecarReadIsKeyedByTheEbHashNotTheSlotAlone(@TempDir Path dir) throws Exception {
    // P1 closure identity: two EBs can share an announce slot (a slot battle, an equivocating
    // announcer, two announcing RBs on competing branches). Serving the record stored at the slot
    // regardless of hash would fold a DIFFERENT EB's transactions into the ledger.
    try (EbTxStore sidecar = new EbTxStore(dir)) {
      sidecar.put(100L, filled(32, 0x0E), List.of(new byte[] {1}));
      EbFoldingBlockSink.ClosureResolver resolver =
          LeiosSidecarClosures.live((slot, ebHash) -> Optional.empty(), sidecar);

      assertTrue(resolver.resolve(100L, filled(32, 0x0E)).isPresent(), "the stored EB resolves");
      assertTrue(
          resolver.resolve(100L, filled(32, 0xAA)).isEmpty(),
          "a DIFFERENT EB announced at the same slot must NOT be served the stored closure");

      // A legacy v1 (slot-only) record, as a pre-P1 bean wrote them. The BOOT resolver serves those
      // behind a loud banner so an in-place upgrade keeps its EB history; the live fold must not,
      // because a slot-only resolution cannot bind the closure to the EB the certificate names.
      // Without this row, widening the read to getLegacyBySlot passes every other test here.
      sidecar.put(200L, new byte[0], List.of(new byte[] {7}));
      assertTrue(
          sidecar.getLegacyBySlot(200L).isPresent(),
          "the fixture really is a legacy slot-only record");
      assertTrue(
          resolver.resolve(200L, filled(32, 0x0E)).isEmpty(),
          "a legacy slot-only record must NOT be served to the live fold");
    }
  }

  @Test
  void anAbsentClosureIsStillAbsent(@TempDir Path dir) throws Exception {
    // The read half must not invent a resolution: a genuinely missing closure resolves to empty,
    // so EbFoldingBlockSink takes exactly the targeted-fetch path it took before.
    try (EbTxStore sidecar = new EbTxStore(dir)) {
      EbFoldingBlockSink.ClosureResolver resolver =
          LeiosSidecarClosures.live((slot, ebHash) -> Optional.empty(), sidecar);
      assertTrue(resolver.resolve(100L, filled(32, 0x0E)).isEmpty());
      // An EMPTY stored list is not a held closure either — it is what a store writes for an EB
      // with no transactions, and treating it as held would fold nothing and mark the EB done.
      sidecar.put(100L, filled(32, 0x0E), List.of());
      assertTrue(resolver.resolve(100L, filled(32, 0x0E)).isEmpty());
    }
  }

  @Test
  void aLiveResolvedClosureIsStillWrittenThroughToTheSidecar(@TempDir Path dir) throws Exception {
    // #193: the write half is unchanged — the live fold's resolution is what makes the sidecar
    // durable in the first place, so the boot re-fold can replay it.
    try (EbTxStore sidecar = new EbTxStore(dir)) {
      List<byte[]> closure = List.of(new byte[] {4, 2});
      EbFoldingBlockSink.ClosureResolver resolver =
          LeiosSidecarClosures.live((slot, ebHash) -> Optional.of(closure), sidecar);

      assertTrue(resolver.resolve(100L, filled(32, 0x0E)).isPresent());
      assertTrue(sidecar.contains(100L, filled(32, 0x0E)), "resolved live ⇒ persisted");
    }
  }

  @Test
  void withNoSidecarTheResolverIsTheBareInMemoryOne() {
    // Non-Leios / no store: behaviour-identical to the historical wiring, not a wrapper around it.
    EbFoldingBlockSink.ClosureResolver inMemory = (slot, ebHash) -> Optional.empty();
    assertSame(inMemory, LeiosSidecarClosures.live(inMemory, null));
  }
}
