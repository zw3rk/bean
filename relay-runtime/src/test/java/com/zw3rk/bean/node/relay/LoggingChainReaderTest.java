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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.node.ConsumerRegistry;
import com.zw3rk.bean.node.DiffusionObserver;
import com.zw3rk.bean.node.DiffusionPath;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * {@link LoggingChainReader} must be a transparent {@link ChainReader} decorator that emits a
 * diffusion line when a peer pulls our blocks: it returns exactly what the delegate returns, logs
 * the peer's <b>first</b> block fetch (so an inbound peer syncing our chain is visible), and
 * throttles thereafter so a bulk catch-up does not flood the log.
 */
final class LoggingChainReaderTest {

  /** A delegate that serves a block for any point and counts how often each method was called. */
  private static final class FakeReader implements ChainReader {
    int blockCalls;
    int rangeCalls;
    int awaitCalls;
    List<byte[]> rangeBlocks = List.of(new byte[] {1}, new byte[] {2}, new byte[] {3});

    @Override
    public Tip tip() {
      return new Tip(Point.ORIGIN, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return Optional.of(Point.ORIGIN);
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      return Optional.empty();
    }

    // A distinct, event-driven await override so a forwarding test can tell it apart from the
    // interface's polling default (which would loop on the empty nextHeader above).
    @Override
    public Optional<ServedHeader> awaitNextHeader(Point cursor, java.time.Duration timeout) {
      awaitCalls++;
      return Optional.of(new ServedHeader(Point.at(42, new byte[32]), new byte[] {7}));
    }

    @Override
    public Optional<byte[]> block(Point point) {
      blockCalls++;
      return Optional.of(new byte[] {(byte) point.slotNo()});
    }

    @Override
    public List<byte[]> blockRange(Point from, Point to) {
      rangeCalls++;
      return rangeBlocks;
    }
  }

  @Test
  void logsThePeersFirstBlockFetchAndDelegates() {
    FakeReader delegate = new FakeReader();
    List<String> logs = new ArrayList<>();
    LoggingChainReader reader = new LoggingChainReader(delegate, "inbound:1.2.3.4:3001", logs::add);

    Optional<byte[]> served = reader.block(Point.at(115031802, new byte[32]));

    assertTrue(served.isPresent(), "delegates the fetch");
    assertEquals(1, delegate.blockCalls, "delegate called exactly once");
    assertEquals(1, logs.size(), "the first fetch is logged");
    assertTrue(logs.get(0).contains("inbound:1.2.3.4:3001"), "log names the peer");
    assertTrue(logs.get(0).contains("115031802"), "log carries the latest slot");
    assertTrue(logs.get(0).contains("diffuse"), "log marks it a diffusion event");
  }

  @Test
  void throttlesAfterTheFirstFetch() {
    FakeReader delegate = new FakeReader();
    List<String> logs = new ArrayList<>();
    LoggingChainReader reader = new LoggingChainReader(delegate, "peer", logs::add);

    for (int i = 0; i < 500; i++) {
      reader.block(Point.at(100 + i, new byte[32]));
    }

    assertEquals(500, delegate.blockCalls, "every fetch is delegated");
    assertEquals(1, logs.size(), "only the first is logged within the throttle window (no flood)");
  }

  @Test
  void logsAndDelegatesBatchFetches() {
    FakeReader delegate = new FakeReader();
    List<String> logs = new ArrayList<>();
    LoggingChainReader reader = new LoggingChainReader(delegate, "peer", logs::add);

    List<byte[]> batch =
        reader.blockRange(Point.at(100, new byte[32]), Point.at(102, new byte[32]));

    assertEquals(3, batch.size(), "delegates the batch (the delegate's own scan)");
    assertEquals(1, delegate.rangeCalls, "uses the delegate's blockRange, not the default walk");
    assertEquals(0, delegate.blockCalls, "does not also call block() (no double scan)");
    assertEquals(1, logs.size(), "the batch fetch is logged");
    assertTrue(logs.get(0).contains("3 block"), "log carries the batch size");
  }

  @Test
  void passesThroughTipFindIntersectNextHeaderWithoutLogging() {
    FakeReader delegate = new FakeReader();
    List<String> logs = new ArrayList<>();
    LoggingChainReader reader = new LoggingChainReader(delegate, "peer", logs::add);

    assertEquals(0, reader.tip().blockNo());
    assertSame(Point.ORIGIN, reader.findIntersect(List.of(Point.ORIGIN)).orElseThrow());
    assertTrue(reader.nextHeader(Point.ORIGIN).isEmpty());
    assertTrue(logs.isEmpty(), "read-position queries are not diffusion events — not logged");
  }

  @Test
  void forwardsAwaitNextHeaderToTheDelegateEventDrivenPath() {
    FakeReader delegate = new FakeReader();
    List<String> logs = new ArrayList<>();
    LoggingChainReader reader = new LoggingChainReader(delegate, "peer", logs::add);

    Optional<ChainReader.ServedHeader> served =
        reader.awaitNextHeader(Point.ORIGIN, java.time.Duration.ofSeconds(1));

    assertEquals(
        1,
        delegate.awaitCalls,
        "must use the delegate's event-driven await, not the polling default");
    assertTrue(served.isPresent(), "returns what the delegate served");
    assertEquals(
        42, served.orElseThrow().point().slotNo(), "returns the delegate's header verbatim");
    assertTrue(
        logs.isEmpty(), "awaiting the next header is not itself a block-pull diffusion event");
  }

  @Test
  void feedsDiffusionObserverAnnounceOnServedForwardAndPullOnBlock() {
    FakeReader delegate = new FakeReader();
    List<Long> announces = new ArrayList<>();
    List<Long> pulls = new ArrayList<>();
    DiffusionObserver obs =
        new DiffusionObserver() {
          @Override
          public void onAnnounce(byte[] h, long slot, String peer) {
            announces.add(slot);
          }

          @Override
          public void onPull(byte[] h, long slot, String peer) {
            pulls.add(slot);
          }
        };
    LoggingChainReader reader = new LoggingChainReader(delegate, "peer", obs);

    reader.block(Point.at(115230955L, new byte[32])); // a BlockFetch pull → onPull
    reader.onServedForward(Point.at(42L, new byte[32])); // a ChainSync RollForward → onAnnounce
    // Plain header reads are NOT announces — only the ChainSync server's RollForward is (via
    // onServedForward), so BlockFetch's nextHeader cursor walk can never raise a false announce.
    reader.awaitNextHeader(Point.ORIGIN, java.time.Duration.ofSeconds(1));
    reader.nextHeader(Point.ORIGIN);

    assertEquals(List.of(115230955L), pulls, "block() feeds exactly one pull, with that slot");
    assertEquals(
        List.of(42L), announces, "only onServedForward announces; await/nextHeader reads do not");
  }

  @Test
  void tagsDiffusionEventsWithTheConfiguredPath() {
    // A1: a reader wrapping the relay-egress serve (producer → fly relay) is constructed with
    // DiffusionPath.RELAY_EGRESS, so every announce/pull it feeds the observer carries that path —
    // this is how the tracker attributes the relay egress that was previously invisible.
    FakeReader delegate = new FakeReader();
    List<DiffusionPath> announcePaths = new ArrayList<>();
    List<DiffusionPath> pullPaths = new ArrayList<>();
    DiffusionObserver obs =
        new DiffusionObserver() {
          @Override
          public void onAnnounce(byte[] h, long slot, String peer, DiffusionPath path) {
            announcePaths.add(path);
          }

          @Override
          public void onPull(byte[] h, long slot, String peer, DiffusionPath path) {
            pullPaths.add(path);
          }
        };
    LoggingChainReader reader =
        new LoggingChainReader(delegate, "relay:ord", obs, DiffusionPath.RELAY_EGRESS);

    reader.block(Point.at(115230955L, new byte[32])); // pull
    reader.onServedForward(Point.at(42L, new byte[32])); // announce

    assertEquals(List.of(DiffusionPath.RELAY_EGRESS), pullPaths, "pull tagged RELAY_EGRESS");
    assertEquals(
        List.of(DiffusionPath.RELAY_EGRESS), announcePaths, "announce tagged RELAY_EGRESS");
  }

  @Test
  void feedsDiffusionObserverPullsForEveryDecodedBlockInBatchFetch() {
    // FAD-16: optimized ChainReader.blockRange implementations bypass block(point), so the
    // decorator must recover each block's point from the returned bytes and emit one pull per
    // parsed block. Otherwise range BlockFetch traffic is invisible to forge adoption telemetry.
    FakeReader delegate = new FakeReader();
    List<RelayChainFixtures.Blk> chain = RelayChainFixtures.chain(3);
    delegate.rangeBlocks = chain.stream().map(RelayChainFixtures.Blk::body).toList();
    List<Long> slots = new ArrayList<>();
    List<String> hashes = new ArrayList<>();
    List<DiffusionPath> paths = new ArrayList<>();
    DiffusionObserver obs =
        new DiffusionObserver() {
          @Override
          public void onPull(byte[] h, long slot, String peer, DiffusionPath path) {
            slots.add(slot);
            hashes.add(HexFormat.of().formatHex(h));
            paths.add(path);
          }
        };
    LoggingChainReader reader =
        new LoggingChainReader(delegate, "relay:ord", obs, DiffusionPath.RELAY_EGRESS);

    reader.blockRange(chain.get(0).point(), chain.get(2).point());

    assertEquals(chain.stream().map(RelayChainFixtures.Blk::slot).toList(), slots);
    assertEquals(
        chain.stream().map(b -> HexFormat.of().formatHex(b.headerHash())).toList(), hashes);
    assertEquals(
        List.of(
            DiffusionPath.RELAY_EGRESS, DiffusionPath.RELAY_EGRESS, DiffusionPath.RELAY_EGRESS),
        paths);
  }

  @Test
  void defaultsToANonRelayPathSoDirectColumnsAreUnaffected() {
    // The existing diffusion-carrying constructor (no explicit path) must tag a NON-relay path, so
    // the inbound/outbound serve paths keep feeding the legacy direct-peer columns exactly as they
    // did before A1. A default that leaked RELAY_EGRESS would corrupt the relay attribution.
    FakeReader delegate = new FakeReader();
    List<DiffusionPath> paths = new ArrayList<>();
    DiffusionObserver obs =
        new DiffusionObserver() {
          @Override
          public void onPull(byte[] h, long slot, String peer, DiffusionPath path) {
            paths.add(path);
          }
        };
    LoggingChainReader reader = new LoggingChainReader(delegate, "peer", obs); // no explicit path

    reader.block(Point.at(1L, new byte[32]));

    assertEquals(1, paths.size());
    assertTrue(!paths.get(0).isRelayEgress(), "default path must not be the relay-egress bucket");
  }

  @Test
  void drivesConsumerRegistryRequestNextParkAndServed() {
    // Consumer observability (#48): the per-connection reader is the node-app seam that turns the
    // ChainReader hooks (driven by ChainSyncResponder) into ConsumerRegistry updates keyed by the
    // connection id (the peer label) — RequestNext cadence, park-at-tip, and blocks served.
    FakeReader delegate = new FakeReader();
    ConsumerRegistry registry = new ConsumerRegistry();
    String peer = "inbound:/127.0.0.1:55123";
    registry.register(peer); // the connection registers it; the reader drives per-activity updates
    LoggingChainReader reader =
        new LoggingChainReader(delegate, peer, msg -> {}, DiffusionObserver.NOOP, registry);

    reader.onRequestNext(); // a ChainSync RequestNext
    reader.onRequestNext();
    reader.onAwaitTip(); // peer caught up to our tip → parked
    assertEquals(1, registry.parkedAtTipCount(), "onAwaitTip marks the consumer parked at our tip");

    reader.onTipAvailable(); // chain grew / peer left → unparked
    assertEquals(0, registry.parkedAtTipCount(), "onTipAvailable clears parked");

    reader.block(Point.at(115230955L, new byte[32])); // BlockFetch pull → recordServed
    reader.blockRange(Point.at(200, new byte[32]), Point.at(202, new byte[32])); // +3 served

    ConsumerRegistry.ConsumerSnapshot s = registry.snapshot().get(0);
    assertEquals(peer, s.id());
    assertEquals(2, s.requestNextCount(), "each onRequestNext recorded the poll cadence");
    assertEquals(4, s.blocksServed(), "block()=1 + blockRange()=3 served");
    assertEquals(202L, s.lastServedSlot().orElseThrow(), "latest served slot tracked");
  }

  @Test
  void registryUpdatesAreSilentWhenNoRegistryWired() {
    // The registry is optional — a reader wired without one (the sentry / pre-#48 callers) must not
    // throw on the hook calls; they are simply no-ops beyond the existing diffusion/log behaviour.
    FakeReader delegate = new FakeReader();
    LoggingChainReader reader = new LoggingChainReader(delegate, "peer", msg -> {});
    reader.onRequestNext();
    reader.onAwaitTip();
    reader.onTipAvailable();
    reader.block(Point.at(1, new byte[32]));
    // no exception ⇒ pass
  }
}
