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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.forge.ForgeBodyPrebuild;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Scenario harness for plan items 4a and later (lode/plan/forge-precompute.md, "Scenario harness").
 * This testnet's load is not representative, so the paths the items target are CREATED here,
 * deterministically, on the real production body supplier ({@link
 * ProducerWiring#productionForgeBody}) over a real {@link Mempool} with a flood-shaped held set:
 * time is a hand-set clock, the pre-build runs on a same-thread executor, and the mempool's own
 * reconcile signal ({@code revalidatedVersion}) drives the re-arm through {@code pumpRearm()} (the
 * production watcher thread is the same step behind a blocking wait).
 *
 * <p>Scenario A, {@code miss(tip)}: the pre-build runs at S-400 ms on tip T0; a block is adopted
 * (its transactions leave the mempool, the tip moves, the mempool reconciles) at S-delta. Swept
 * over delta; each point is run with the flag off and on, and reports the slot's gate status,
 * whether the slot packed (lookups at slot time), and whether the body equals a fresh pack on the
 * new parent.
 */
final class Regression_prebuild_rearm_scenarios {

  private static final long SLOT = 500L;
  private static final Instant START = Instant.parse("2026-01-01T00:08:20Z");
  private static final int HELD = 1_000;
  private static final int ADOPTED_TXS = 25;

  /** A chain with a flood-shaped mempool, the production body supplier, and a hand-set clock. */
  private static final class World {
    final Mempool mempool;
    final byte[][] txs;
    final AtomicReference<String> tip = new AtomicReference<>();
    final AtomicLong msBeforeStart = new AtomicLong(400);
    final AtomicInteger slotTimeChecks = new AtomicInteger();
    final AtomicReference<List<Mempool.Tx>> overflow = new AtomicReference<>(List.of());
    final ForgeBodyPrebuild.Stats stats = new ForgeBodyPrebuild.Stats();
    final ProducerWiring.ForgeBody body;
    final ProducerWiring.ForgeBody reference; // prebuild off: the fresh pack on the same state
    final AtomicReference<List<Mempool.Tx>> referenceOverflow = new AtomicReference<>(List.of());
    int adoptions;
    /** Simulated build duration: the build timer advances this much per reading (default 1 ms). */
    final AtomicLong buildCostNanos = new AtomicLong(1_000_000L);

    private final AtomicLong buildTimer = new AtomicLong();

    World(boolean flood) {
      txs = new byte[HELD][];
      for (int i = 0; i < HELD; i++) {
        txs[i] = txWithInterval(filled(32, (i % 250) + 1, i / 250), -1, -1);
      }
      mempool = mempoolWith(txs);
      setTip(hash(0));
      mempool.publishRevalidatedAt(new LedgerPoint(SLOT - 10, hash(0)));
      body =
          ProducerWiring.productionForgeBody(
              mempool,
              new AtomicBoolean(),
              () -> new BlockPacker.Limits(1 << 22, 0, 0),
              () -> Era.CONWAY.protocolMajorLow(),
              null,
              (txId, slot) -> {
                slotTimeChecks.incrementAndGet(); // only the packing computation asks this
                return false;
              },
              overflow,
              new AtomicReference<>(ForgeTelemetrySink.DIRECT),
              null,
              slot -> Long.MAX_VALUE,
              null,
              tip::get,
              () -> "token",
              400L,
              stats,
              null,
              Runnable::run);
      fixBuildTimer();
      reference =
          ProducerWiring.productionForgeBody(
              mempool,
              new AtomicBoolean(),
              () -> new BlockPacker.Limits(1 << 22, 0, 0),
              () -> Era.CONWAY.protocolMajorLow(),
              null,
              null,
              referenceOverflow,
              new AtomicReference<>(ForgeTelemetrySink.DIRECT),
              null,
              null,
              null,
              tip::get,
              () -> "token",
              0L,
              new ForgeBodyPrebuild.Stats());
    }

    /** Fixes the build duration the re-arm compares to the hand-set clock (never real CPU time). */
    void fixBuildTimer() {
      body.prebuild().setBuildNanoSource(() -> buildTimer.addAndGet(buildCostNanos.get()));
    }

    java.time.InstantSource clock() {
      return () -> START.minusMillis(msBeforeStart.get());
    }

    void setTip(byte[] h) {
      tip.set(HexFormat.of().formatHex(h));
    }

    /** The pre-build trigger: what ProducerService.prebuildNextLeaderSlot does at S-400 ms. */
    void triggerPrebuild() {
      msBeforeStart.set(400);
      body.prebuild().prebuild(SLOT, START, clock());
    }

    /**
     * A block is adopted at {@code deltaMs} before S: the tip moves first (append), the mempool
     * reconciles after (its confirmed transactions leave). The re-arm's watcher step runs after
     * each of the two events.
     */
    void adopt(long deltaMs) {
      msBeforeStart.set(deltaMs);
      adoptions++;
      byte[] newTip = hash(adoptions);
      setTip(newTip);
      body.prebuild().pumpRearm(); // append alone: no trigger
      List<byte[]> confirmed = new ArrayList<>();
      for (int i = 0; i < ADOPTED_TXS; i++) {
        confirmed.add(txIdOf(txs[(adoptions - 1) * ADOPTED_TXS + i]));
      }
      mempool.remove(confirmed, SLOT - 5);
      mempool.publishRevalidatedAt(new LedgerPoint(SLOT - 5 + adoptions, newTip));
      body.prebuild().pumpRearm();
    }

    List<byte[]> atSlot() {
      msBeforeStart.set(0);
      overflow.set(List.of());
      return bytes(body.supplier().apply(SLOT));
    }

    List<byte[]> freshReference() {
      referenceOverflow.set(List.of());
      return bytes(reference.supplier().apply(SLOT));
    }
  }

  private String savedRearm;
  private String savedMin;

  @BeforeEach
  void save() {
    savedRearm = System.getProperty(ForgeBodyPrebuild.REARM_PROPERTY);
    savedMin = System.getProperty(ForgeBodyPrebuild.REARM_MIN_PROPERTY);
    System.setProperty(ForgeBodyPrebuild.REARM_MIN_PROPERTY, "150");
  }

  @AfterEach
  void restore() {
    restoreProperty(ForgeBodyPrebuild.REARM_PROPERTY, savedRearm);
    restoreProperty(ForgeBodyPrebuild.REARM_MIN_PROPERTY, savedMin);
  }

  private static void restoreProperty(String k, String v) {
    if (v == null) {
      System.clearProperty(k);
    } else {
      System.setProperty(k, v);
    }
  }

  /** One scenario-A point: [status, slot-time lookups, body == fresh pack on the new parent]. */
  private record Outcome(String status, int slotTimeChecks, boolean validOnNewParent) {}

  private static Outcome scenarioA(boolean rearm, long deltaMs) {
    if (rearm) {
      System.setProperty(ForgeBodyPrebuild.REARM_PROPERTY, "true");
    } else {
      System.clearProperty(ForgeBodyPrebuild.REARM_PROPERTY);
    }
    World w = new World(true);
    w.triggerPrebuild();
    w.adopt(deltaMs);
    int checksBefore = w.slotTimeChecks.get();
    List<byte[]> got = w.atSlot();
    int slotChecks = w.slotTimeChecks.get() - checksBefore;
    List<byte[]> fresh = w.freshReference();
    // Validity: the forged body is exactly what a fresh pack on the new parent state gives, so it
    // holds none of the adopted block's transactions and every transaction the mempool still holds.
    boolean valid = sameBytes(got, fresh) && !containsAdopted(w, got);
    Outcome o = new Outcome(w.body.prebuild().lastStatus(), slotChecks, valid);
    w.body.prebuild().close();
    System.out.println(
        "SCENARIO A rearm="
            + (rearm ? "on " : "off")
            + " delta="
            + deltaMs
            + "ms status="
            + o.status()
            + " slotTimeChecks="
            + o.slotTimeChecks()
            + " validOnNewParent="
            + o.validOnNewParent());
    return o;
  }

  @Test
  void scenarioA_flagOff_everyAdoptionAfterThePrebuildMissesOnTheTipAndPacksFresh() {
    for (long delta = 0; delta <= 390; delta += 30) {
      Outcome o = scenarioA(false, delta);
      assertEquals("miss(tip)", o.status(), "delta=" + delta);
      assertTrue(o.slotTimeChecks() > 0, "a miss packs at the slot, delta=" + delta);
      assertTrue(o.validOnNewParent(), "delta=" + delta);
    }
  }

  @Test
  void scenarioA_flagOn_hitsWhenTimeLeavesRoomAndFallsBackToFreshOtherwise() {
    for (long delta = 0; delta <= 390; delta += 30) {
      Outcome o = scenarioA(true, delta);
      if (delta >= 150) {
        assertEquals("hit", o.status(), "delta=" + delta);
        assertEquals(0, o.slotTimeChecks(), "a re-armed hit does no slot-time packing: " + delta);
      } else {
        assertEquals("miss(tip)", o.status(), "too late to rebuild, delta=" + delta);
        assertTrue(o.slotTimeChecks() > 0, "falls back to a fresh pack, delta=" + delta);
      }
      assertTrue(o.validOnNewParent(), "never a body from the old tip, delta=" + delta);
    }
  }

  @Test
  void scenarioA_twoAdoptionsBeforeTheSlot_theSecondOneWins() {
    System.setProperty(ForgeBodyPrebuild.REARM_PROPERTY, "true");
    World w = new World(true);
    w.triggerPrebuild();
    w.adopt(350);
    w.adopt(250);
    int before = w.slotTimeChecks.get();
    List<byte[]> got = w.atSlot();
    assertEquals("hit", w.body.prebuild().lastStatus());
    assertEquals(before, w.slotTimeChecks.get(), "no packing at the slot");
    assertTrue(sameBytes(got, w.freshReference()));
    assertEquals(2L, w.stats.rearms("started"));
    w.body.prebuild().close();
  }

  @Test
  void scenarioA_aSlotAlreadyTakenIsNeverReArmedByALaterAdoption() {
    System.setProperty(ForgeBodyPrebuild.REARM_PROPERTY, "true");
    World w = new World(true);
    w.triggerPrebuild();
    w.atSlot(); // the slot fires and takes the entry
    long started = w.stats.rearms("started");

    w.adopt(0); // TIP_MOVED-shaped: a block lands after the slot was taken

    assertEquals(started, w.stats.rearms("started"), "tombstone: no re-arm for a consumed slot");
    int before = w.slotTimeChecks.get();
    w.atSlot(); // the re-forge
    assertTrue(w.slotTimeChecks.get() > before, "the re-forge packs fresh");
    assertEquals("miss(none)", w.body.prebuild().lastStatus());
    w.body.prebuild().close();
  }

  @Test
  void scenarioA_flagOn_aMeasuredBuildLongerThanTheTimeLeftFallsBackToFresh() {
    System.setProperty(ForgeBodyPrebuild.REARM_PROPERTY, "true");
    World w = new World(true);
    w.buildCostNanos.set(300_000_000L); // the pre-build "took" 300 ms
    w.triggerPrebuild();
    w.adopt(250); // 250 ms left: above the 150 ms floor, below the measured build
    int before = w.slotTimeChecks.get();
    List<byte[]> got = w.atSlot();
    assertEquals("miss(tip)", w.body.prebuild().lastStatus());
    assertTrue(w.slotTimeChecks.get() > before, "falls back to a fresh pack");
    assertTrue(sameBytes(got, w.freshReference()));
    w.body.prebuild().close();
  }

  // ---- fixtures (the shapes Regression_prebuild_forge_body uses)
  // ---------------------------------

  private static boolean containsAdopted(World w, List<byte[]> got) {
    java.util.Set<String> ids = new java.util.HashSet<>();
    for (int i = 0; i < w.adoptions * ADOPTED_TXS; i++) {
      ids.add(HexFormat.of().formatHex(Mempool.Tx.decode(w.txs[i]).rawBody()));
    }
    for (byte[] raw : got) {
      if (ids.contains(HexFormat.of().formatHex(raw))) {
        return true;
      }
    }
    return false;
  }

  private static boolean sameBytes(List<byte[]> a, List<byte[]> b) {
    if (a.size() != b.size()) {
      return false;
    }
    for (int i = 0; i < a.size(); i++) {
      if (!Arrays.equals(a.get(i), b.get(i))) {
        return false;
      }
    }
    return true;
  }

  private static List<byte[]> bytes(List<RawTx> txs) {
    List<byte[]> out = new ArrayList<>();
    for (RawTx t : txs) {
      out.add(t.body());
    }
    return out;
  }

  private static byte[] hash(int n) {
    return filled(32, 0xA0, n);
  }

  private static byte[] txIdOf(byte[] tx) {
    return Mempool.Tx.decode(tx).transaction().txId();
  }

  private static Mempool mempoolWith(byte[]... txs) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    List<Mempool.Tx> decoded = new ArrayList<>();
    for (byte[] raw : txs) {
      Mempool.Tx tx = Mempool.Tx.decode(raw);
      decoded.add(tx);
      for (Transaction.Input in : tx.transaction().readInputs()) {
        tip.put(in, UtxoEntry.ofCoin(5_000));
      }
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 24);
    for (Mempool.Tx tx : decoded) {
      assertTrue(mempool.add(tx), "fixture: the mempool admits the candidate");
    }
    assertFalse(decoded.isEmpty());
    return mempool;
  }

  /** A one-input, one-output transaction; a negative bound is omitted from the body. */
  private static byte[] txWithInterval(byte[] inputId, long invalidBefore, long invalidHereafter) {
    int keys = 3 + (invalidHereafter >= 0 ? 1 : 0) + (invalidBefore >= 0 ? 1 : 0);
    CborWriter body =
        new CborWriter()
            .writeMapHeader(keys)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address())
            .writeUInt(1)
            .writeUInt(5_000)
            .writeUInt(2)
            .writeUInt(0);
    if (invalidHereafter >= 0) {
      body.writeUInt(3).writeUInt(invalidHereafter);
    }
    if (invalidBefore >= 0) {
      body.writeUInt(8).writeUInt(invalidBefore);
    }
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body.toByteArray())
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /**
   * {@code n} bytes of {@code b}, with the last byte replaced by {@code last} (a distinguisher).
   */
  /** A readable output address that varies in its tail (the header must stay one upstream reads). */
  private static byte[] address() {
    byte[] a = filled(29, 0x10, 0);
    a[0] = 0x60;
    return a;
  }

  private static byte[] filled(int n, int b, int last) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    a[n - 1] = (byte) last;
    a[n - 2] = (byte) (last >> 8);
    return a;
  }
}
