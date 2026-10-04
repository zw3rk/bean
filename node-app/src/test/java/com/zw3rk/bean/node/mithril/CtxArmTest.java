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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link CtxArm} — the CardanoTransactions event-driven arm (plan §5 MW3, REVIEW H3). A
 * self-contained, independently-testable component: these tests drive it directly, never through
 * {@link MithrilSignerLoop} (out of MW3's scope).
 */
final class CtxArmTest {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);

  private static ChainDb newChainDb(Path dir) throws IOException {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2000);
  }

  /** The smallest valid genesis block {@link ChainDb#addBlock} accepts — content is irrelevant. */
  private static void appendOneEmptyBlock(ChainDb chainDb, long blockNo, byte[] prevHash) {
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(4)
            .writeEncoded(
                SyntheticConwayChain.header(
                    blockNo, 100L + blockNo, prevHash, (int) blockNo + 1, ISSUER, 0))
            .writeArrayHeader(0)
            .writeArrayHeader(0)
            .writeMapHeader(0)
            .toByteArray();
    BlockHeader header = BlockView.decode(raw).header();
    byte[] storedHeader =
        SyntheticConwayChain.ns8Header(
            header.blockNo(),
            header.slot(),
            header.prevHash(),
            (int) header.vrfOutput()[0],
            ISSUER,
            0);
    chainDb.addBlock(
        new ChainDb.Block(
            header.blockNo(),
            header.slot(),
            header.headerHash(),
            header.prevHash(),
            storedHeader,
            raw));
  }

  private static final class FakeAggregator implements SignerAggregatorClient {
    final AtomicInteger latestCertificateMessageCalls = new AtomicInteger();
    private ProtocolMessage next;

    void setNext(ProtocolMessage msg) {
      this.next = msg;
    }

    @Override
    public Optional<ProtocolMessage> latestCertificateMessage(long epoch) {
      latestCertificateMessageCalls.incrementAndGet();
      return Optional.ofNullable(next);
    }

    @Override
    public EpochSettings epochSettings() {
      throw new UnsupportedOperationException();
    }

    @Override
    public AggregatorFeatures features() {
      throw new UnsupportedOperationException();
    }

    @Override
    public void registerSigner(String jsonBody) {
      throw new UnsupportedOperationException();
    }

    @Override
    public SignatureOutcome registerSignatures(String jsonBody) {
      throw new UnsupportedOperationException();
    }

    @Override
    public RegistrationRound registeredSigners(long epoch) {
      throw new UnsupportedOperationException();
    }
  }

  @Test
  void constructorRejectsACadenceAboveTheFiveSecondCeiling(@TempDir Path dir) throws IOException {
    ChainDb chainDb = newChainDb(dir);
    try {
      assertThrows(
          IllegalArgumentException.class,
          () -> new CtxArm(chainDb, new FakeAggregator(), v -> {}, Duration.ofSeconds(6)));
      assertThrows(
          IllegalArgumentException.class,
          () -> new CtxArm(chainDb, new FakeAggregator(), v -> {}, Duration.ZERO));
    } finally {
      chainDb.close();
    }
  }

  @Test
  void defaultConstructorUsesTheFiveSecondCeiling(@TempDir Path dir) throws IOException {
    ChainDb chainDb = newChainDb(dir);
    try {
      CtxArm arm = new CtxArm(chainDb, new FakeAggregator(), v -> {});
      assertEquals(CtxArm.MAX_CADENCE, arm.cadence());
    } finally {
      chainDb.close();
    }
  }

  @Test
  void firesPromptlyOnATipChangeWellBeforeTheCadenceCeiling(@TempDir Path dir)
      throws IOException, InterruptedException {
    ChainDb chainDb = newChainDb(dir);
    try {
      CountDownLatch armed = new CountDownLatch(1);
      // A 5s cadence ceiling: if this fires inside 1s, it was the tip change that woke it, not the
      // ceiling (H3's whole point — event-driven, not waiting for the next poll boundary).
      CtxArm arm =
          new CtxArm(
              chainDb,
              new FakeAggregator(),
              tipVersion -> armed.countDown(),
              Duration.ofSeconds(5));
      arm.start();
      try {
        // Let the arm thread capture its initial tipVersion before we change it — otherwise this
        // test's own append could race the thread's startup read (same hazard
        // ChainDb#awaitTipChange's
        // own Javadoc calls out: sample the version, then wait, in that order).
        Thread.sleep(100);
        appendOneEmptyBlock(chainDb, 0, new byte[0]);
        assertTrue(
            armed.await(1, TimeUnit.SECONDS), "a tip change must arm well before the 5s ceiling");
      } finally {
        arm.close();
      }
    } finally {
      chainDb.close();
    }
  }

  @Test
  void firesAtLeastOnceWithinTheCadenceCeilingEvenWithoutATipChange(@TempDir Path dir)
      throws IOException, InterruptedException {
    ChainDb chainDb = newChainDb(dir);
    try {
      CountDownLatch armed = new CountDownLatch(2); // at least 2 cadence-driven arms
      CtxArm arm =
          new CtxArm(
              chainDb,
              new FakeAggregator(),
              tipVersion -> armed.countDown(),
              Duration.ofMillis(50));
      arm.start();
      try {
        assertTrue(
            armed.await(2, TimeUnit.SECONDS),
            "the cadence ceiling must arm the listener even with zero tip changes (H3)");
      } finally {
        arm.close();
      }
    } finally {
      chainDb.close();
    }
  }

  @Test
  void aListenerExceptionDoesNotKillTheArmThread(@TempDir Path dir)
      throws IOException, InterruptedException {
    ChainDb chainDb = newChainDb(dir);
    try {
      AtomicInteger calls = new AtomicInteger();
      CountDownLatch secondCall = new CountDownLatch(2);
      CtxArm arm =
          new CtxArm(
              chainDb,
              new FakeAggregator(),
              tipVersion -> {
                calls.incrementAndGet();
                secondCall.countDown();
                throw new RuntimeException("listener failure — must not kill the arm thread");
              },
              Duration.ofMillis(50));
      arm.start();
      try {
        assertTrue(
            secondCall.await(2, TimeUnit.SECONDS), "the arm must keep retrying after a throw");
        assertTrue(calls.get() >= 2);
      } finally {
        arm.close();
      }
    } finally {
      chainDb.close();
    }
  }

  @Test
  void closeStopsTheArmThread(@TempDir Path dir) throws IOException, InterruptedException {
    ChainDb chainDb = newChainDb(dir);
    try {
      AtomicInteger calls = new AtomicInteger();
      CtxArm arm =
          new CtxArm(
              chainDb, new FakeAggregator(), v -> calls.incrementAndGet(), Duration.ofMillis(30));
      arm.start();
      Thread.sleep(100);
      arm.close();
      int countAtClose = calls.get();
      Thread.sleep(200);
      assertEquals(countAtClose, calls.get(), "no further arms after close()");
    } finally {
      chainDb.close();
    }
  }

  // ---- cached seed parts (H3) ---------------------------------------------------------------

  private static ProtocolMessage msgWithEpoch(long epoch) {
    EnumMap<ProtocolMessage.PartKey, String> parts = new EnumMap<>(ProtocolMessage.PartKey.class);
    parts.put(ProtocolMessage.PartKey.CURRENT_EPOCH, Long.toString(epoch));
    return new ProtocolMessage(parts);
  }

  @Test
  void cachedSeedPartsFetchesOnceThenServesFromCacheForTheSameEpoch(@TempDir Path dir)
      throws IOException {
    ChainDb chainDb = newChainDb(dir);
    try {
      FakeAggregator aggregator = new FakeAggregator();
      aggregator.setNext(msgWithEpoch(659));
      CtxArm arm = new CtxArm(chainDb, aggregator, v -> {});

      Optional<ProtocolMessage> first = arm.cachedSeedParts(659);
      Optional<ProtocolMessage> second = arm.cachedSeedParts(659);

      assertEquals(
          Optional.of("659"),
          first.map(m -> m.part(ProtocolMessage.PartKey.CURRENT_EPOCH).orElseThrow()));
      assertEquals(first, second);
      assertEquals(1, aggregator.latestCertificateMessageCalls.get(), "H3: fetched once, cached");
    } finally {
      chainDb.close();
    }
  }

  @Test
  void cachedSeedPartsRefetchesOnAnEpochChange(@TempDir Path dir) throws IOException {
    ChainDb chainDb = newChainDb(dir);
    try {
      FakeAggregator aggregator = new FakeAggregator();
      aggregator.setNext(msgWithEpoch(659));
      CtxArm arm = new CtxArm(chainDb, aggregator, v -> {});

      arm.cachedSeedParts(659);
      aggregator.setNext(msgWithEpoch(660));
      Optional<ProtocolMessage> forNextEpoch = arm.cachedSeedParts(660);

      assertEquals(
          Optional.of("660"),
          forNextEpoch.map(m -> m.part(ProtocolMessage.PartKey.CURRENT_EPOCH).orElseThrow()));
      assertEquals(2, aggregator.latestCertificateMessageCalls.get());
    } finally {
      chainDb.close();
    }
  }

  @Test
  void cachedSeedPartsIsEmptyWhenTheAggregatorHasNothingYet(@TempDir Path dir) throws IOException {
    ChainDb chainDb = newChainDb(dir);
    try {
      CtxArm arm = new CtxArm(chainDb, new FakeAggregator(), v -> {}); // next == null
      assertFalse(arm.cachedSeedParts(659).isPresent());
    } finally {
      chainDb.close();
    }
  }
}
