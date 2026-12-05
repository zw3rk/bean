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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ledger.LedgerView;
import com.zw3rk.bean.consensus.ledger.LiveLedger;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoView;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler.AcquireOutcome;
import com.zw3rk.bean.node.localclient.ChainNodeQueryState;
import com.zw3rk.bean.node.localclient.LedgerReadGate;
import com.zw3rk.bean.node.localclient.PastPointResolver;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S4c (fold-l0 §4): the N2C/relay reads through the LiveLedger. Per applied block the tip gate
 * answers exactly like the tracker gate; the live path serves while bound (a throwing fallback
 * proves it) and the tracker answers while unbound; concurrent tip reads under a fold stay on
 * one fold position (the A-MED-24 shape); a past-point acquire in the typed-priors posture
 * serves through {@code viewAt(p).readCore}; a released view throws.
 */
final class LiveLedgerReadCoreTest {

  @TempDir Path dir;

  /** A fold-position fingerprint that walks the live maps (the A-MED-24 ConcurrentModification shape). */
  private static String fingerprint(LedgerState ls) {
    return ls.currentEpoch()
        + ":"
        + ls.stakeSnapshots().map(Object::toString).orElse("-");
  }

  // ---- the tip gate: parity per block, live path serves, fallback while unbound ----

  @Test
  void tipGateMatchesTheTrackerPerBlock() throws Exception {
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.openSeeded(dir, 8)) {
      LiveLedger ledger = stack.ledger();
      LedgerStateTracker tracker = stack.tracker();
      LedgerReadGate fallback =
          LedgerReadGate.over(tracker, tracker::ledgerState);
      LedgerReadGate gate = LedgerReadGate.overLive(() -> ledger, fallback);
      for (long s = 1; s <= 4; s++) {
        ledger.apply(TrackerLiveLedgerFixtures.blockAt(stack, s));
        assertEquals(
            fallback.read(LiveLedgerReadCoreTest::fingerprint),
            gate.read(LiveLedgerReadCoreTest::fingerprint),
            "tip gate == tracker gate at block " + s);
      }
    }
  }

  @Test
  void tipGateServesThroughTheLivePathWhileBound() throws Exception {
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.openSeeded(dir, 8)) {
      ledgerApply(stack, 1);
      LedgerReadGate exploding =
          LedgerReadGate.confined(
              () -> {
                throw new AssertionError("fallback must not serve while the ledger is bound");
              });
      LedgerReadGate gate = LedgerReadGate.overLive(stack::ledger, exploding);
      assertNotNull(gate.read(LiveLedgerReadCoreTest::fingerprint));
      assertTrue(gate.serialized());
    }
  }

  @Test
  void tipGateFallsBackWhileUnbound() throws Exception {
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.openSeeded(dir, 8)) {
      ledgerApply(stack, 1);
      LedgerStateTracker tracker = stack.tracker();
      LedgerReadGate fallback = LedgerReadGate.over(tracker, tracker::ledgerState);
      LedgerReadGate gate = LedgerReadGate.overLive(() -> null, fallback);
      assertEquals(
          fallback.read(LiveLedgerReadCoreTest::fingerprint),
          gate.read(LiveLedgerReadCoreTest::fingerprint));
    }
  }

  @Test
  void concurrentTipReadsStayOnOneFoldPosition() throws Exception {
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.openSeeded(dir, 8)) {
      LiveLedger ledger = stack.ledger();
      LedgerStateTracker tracker = stack.tracker();
      LedgerReadGate gate =
          LedgerReadGate.overLive(
              () -> ledger, LedgerReadGate.over(tracker, tracker::ledgerState));
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread reader =
          Thread.ofPlatform()
              .start(
                  () -> {
                    try {
                      for (int i = 0; i < 300; i++) {
                        // Epoch 0 throughout the walk: any other answer (or throw) is a tear.
                        assertEquals("0:-", prefixOf(gate.read(LiveLedgerReadCoreTest::fingerprint)));
                      }
                    } catch (Throwable t) {
                      failure.set(t);
                    }
                  });
      for (long s = 1; s <= 6; s++) {
        ledger.apply(TrackerLiveLedgerFixtures.blockAt(stack, s));
      }
      reader.join(60_000);
      if (failure.get() != null) {
        throw new AssertionError("concurrent tip read failed", failure.get());
      }
    }
  }

  private static String prefixOf(String fingerprint) {
    // The snapshots stay empty on the unseeded-snapshot walk; only the epoch is asserted.
    return fingerprint.startsWith("0:") ? "0:-" : fingerprint;
  }

  private static void ledgerApply(TrackerLiveLedgerFixtures.Stack stack, long slot) {
    stack.ledger().apply(TrackerLiveLedgerFixtures.blockAt(stack, slot));
  }

  // ---- the past point: acquire in the typed-priors posture, released view throws ----

  @Test
  void pastPointReadsThroughTheLiveViewAndReleasedViewThrows() throws Exception {
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.openWithPriors(dir, 8)) {
      LiveLedger ledger = stack.ledger();
      for (long s = 1; s <= 4; s++) {
        ledgerApply(stack, s);
      }
      LedgerPoint past = TrackerLiveLedgerFixtures.pointAt(2);

      // Direct parity: viewAt(p).readCore answers like the pinned journal read.
      LedgerState.Pin pin =
          stack.tracker().pinAt(past).orElseThrow(() -> new AssertionError("point retained"));
      String expected;
      try {
        expected = stack.tracker().readAt(pin, LiveLedgerReadCoreTest::fingerprint);
      } finally {
        stack.tracker().releasePin(pin);
      }
      LedgerView view = ledger.viewAt(past).orElseThrow(() -> new AssertionError("view retained"));
      LedgerReadGate pastGate = LedgerReadGate.overView(view);
      assertEquals(expected, pastGate.read(LiveLedgerReadCoreTest::fingerprint));

      // The resolver acquire in the typed-priors posture, with the ledger bound.
      PastPointResolver resolver = resolverOver(stack);
      resolver.bindLiveLedger(() -> ledger);
      PastPointResolver.Result result = resolver.acquire(pointCbor(past), false);
      assertEquals(AcquireOutcome.ACQUIRED, result.outcome(), "past point acquired");
      ChainNodeQueryState at = (ChainNodeQueryState) result.capture().state();
      assertNotNull(at.stakePoolsCbor(), "past session serves through the live view");
      result.capture().release().run();
      assertThrows(
          IllegalStateException.class,
          at::stakePoolsCbor,
          "a released view throws");

      view.close();
      assertThrows(
          IllegalStateException.class,
          () -> pastGate.read(LiveLedgerReadCoreTest::fingerprint),
          "a released overView gate throws");
    }
  }

  private static PastPointResolver resolverOver(TrackerLiveLedgerFixtures.Stack stack) {
    List<LedgerPoint> chain = new ArrayList<>();
    for (long s = 0; s <= 4; s++) {
      chain.add(TrackerLiveLedgerFixtures.pointAt(s));
    }
    ChainReader reader =
        new ChainReader() {
          @Override
          public Tip tip() {
            LedgerPoint p = chain.get(chain.size() - 1);
            return new Tip(new Point(p.slot(), p.hash()), p.slot());
          }

          @Override
          public Optional<Point> findIntersect(List<Point> points) {
            return Optional.empty();
          }

          @Override
          public Optional<ServedHeader> nextHeader(Point cursor) {
            return Optional.empty();
          }

          @Override
          public Optional<byte[]> block(Point point) {
            return Optional.empty();
          }
        };
    SnapshotUtxoView utxoView =
        new SnapshotUtxoView() {
          @Override
          public byte[] byTxIn(byte[] txInSetCbor) {
            return new CborWriter().writeUInt(0).toByteArray();
          }

          @Override
          public byte[] byAddress(byte[] addressSetCbor) {
            return byTxIn(addressSetCbor);
          }
        };
    ChainNodeQueryState live = new ChainNodeQueryState(reader, null);
    return new PastPointResolver(
        stack.tracker(),
        null,
        p -> Optional.of(new PastPointResolver.PinnedUtxo(utxoView, () -> {})),
        live,
        reader,
        p -> OptionalLong.of(p.slot()),
        p -> Optional.of(Era.CONWAY),
        new PastPointResolver.AdoptionOrdering() {
          @Override
          public <T> T run(java.util.function.Supplier<T> action) {
            return stack.ordering().underOrderingLock(action);
          }
        },
        8,
        () -> true);
  }

  private static byte[] pointCbor(LedgerPoint p) {
    return new CborWriter().writeArrayHeader(2).writeUInt(p.slot()).writeBytes(p.hash()).toByteArray();
  }
}
