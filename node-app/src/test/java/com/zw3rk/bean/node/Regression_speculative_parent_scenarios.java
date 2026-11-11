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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.forge.ForgeBodyPrebuild;
import com.zw3rk.bean.node.forge.PendingParent;
import com.zw3rk.bean.node.forge.PendingParentFeed;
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
 * Scenario B of the plan's harness (lode/plan/forge-precompute.md, item 3 + 4b): a PENDING PARENT.
 * H's header arrives at S-dh, its verified body db later, and the node adopts it da after that. The
 * paths are CREATED here, deterministically, on the real production body supplier ({@link
 * ProducerWiring#productionForgeBody}) over a real {@link Mempool} with a flood-shaped held set
 * (children chained on held parents included), and a real {@code Mempool.revalidate} for H's
 * adoption. Time is a hand-set clock; the speculative build and its comparison run on a same-thread
 * executor.
 *
 * <p>Shadow mode forges exactly what it forges without it; the speculative result is only counted.
 * This class shows, per (content, dh, db, da): the forged body is byte-identical with shadow on and
 * off; the agreement count equals the number of slots where the speculative build is VALID (the
 * same selection a fresh pack on the post-H state makes, an oracle independent of the gate); every
 * other eligible slot names its reason; nothing the speculative build does reserves or delivers.
 */
final class Regression_speculative_parent_scenarios {

  private static final long SLOT = 500L;
  private static final Instant START = Instant.parse("2026-01-01T00:08:20Z");
  private static final int HELD = 1_000;
  private static final int CHILDREN = 5;
  private static final long WAIT_MS = 400L;
  private static final long BODY_LIMIT = 40_000L; // small enough that most of the set overflows

  /** What H carries. */
  private enum Content {
    PLAIN_WITH_DESCENDANTS, // H includes held txs; held children of them stay valid
    PLAIN_NO_CHILDREN,
    CONFLICT_WITH_DESCENDANTS, // H spends inputs held txs spend; their held children must go
    WITHDRAWAL(false),
    DONATION(false),
    CERTIFICATE(false),
    LEIOS_CERTIFIED(false),
    OWN_POOL(false);

    final boolean eligible;

    Content() {
      this(true);
    }

    Content(boolean eligible) {
      this.eligible = eligible;
    }
  }

  private static final class World {
    final Mempool mempool;
    final byte[][] txs = new byte[HELD][];
    final byte[][] children = new byte[CHILDREN * 2][];
    final Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    final AtomicReference<String> tip = new AtomicReference<>();
    final AtomicLong msBeforeStart = new AtomicLong(400);
    final AtomicReference<List<Mempool.Tx>> overflow = new AtomicReference<>(List.of());
    final AtomicInteger ebPrepared = new AtomicInteger();
    final AtomicInteger ebDelivered = new AtomicInteger();
    final AtomicInteger rulesCalls = new AtomicInteger();
    volatile Runnable onReserved; // runs inside the body build's reserved-tx filter
    final ProducerWiring.ForgeBody body;
    // Manual mode: the pre-build executor only queues; the test drains it.
    final java.util.ArrayDeque<Runnable> queue = new java.util.ArrayDeque<>();
    List<Mempool.Tx> hTxs;
    byte[] hHash = hash(77);

    World() {
      this(false, false);
    }

    World(boolean refScripts, boolean manual) {
      for (int i = 0; i < HELD; i++) {
        // With reference scripts, held txs 300..319 each reference a 100 kB reference script, so
        // their sum crosses the per-block cap and the budget walk cuts the candidate list.
        txs[i] =
            refScripts && i >= 300 && i < 320
                ? withReference(filled(32, (i % 250) + 1, i / 250), refId(i))
                : spending(filled(32, (i % 250) + 1, i / 250), 0, -1);
        if (refScripts && i >= 300 && i < 320) {
          utxo.put(
              new Transaction.Input(refId(i), 0),
              new UtxoEntry(5_000L, null, MultiAsset.EMPTY, 100_000));
        }
      }
      for (int i = 0; i < CHILDREN; i++) {
        children[i] = child(txIdOf(txs[i])); // children of held 0..4
        children[CHILDREN + i] = child(txIdOf(txs[100 + i])); // children of held 100..104
      }
      List<Mempool.Tx> decoded = new ArrayList<>();
      for (byte[] raw : txs) {
        Mempool.Tx tx = Mempool.Tx.decode(raw);
        decoded.add(tx);
        for (Transaction.Input in : tx.transaction().readInputs()) {
          utxo.put(in, UtxoEntry.ofCoin(5_000));
        }
      }
      mempool = new Mempool(new HashMap<>(utxo), new ProtocolParams(0, 0), -1, 1 << 24);
      for (Mempool.Tx tx : decoded) {
        assertTrue(mempool.add(tx), "fixture: the mempool admits the candidate");
      }
      for (byte[] raw : children) {
        assertTrue(mempool.add(Mempool.Tx.decode(raw)), "fixture: the chained child is admitted");
      }
      tip.set(HexFormat.of().formatHex(hash(0)));
      mempool.publishRevalidatedAt(new LedgerPoint(SLOT - 10, hash(0)));
      EbCounter eb = new EbCounter();
      body =
          ProducerWiring.productionForgeBody(
              mempool,
              new AtomicBoolean(),
              () -> new BlockPacker.Limits(BODY_LIMIT, 0, 0),
              () -> Era.CONWAY.protocolMajorLow(),
              null,
              (txId, slot) -> {
                Runnable probe = onReserved;
                if (probe != null) {
                  probe.run();
                }
                return false;
              },
              overflow,
              new AtomicReference<>(ForgeTelemetrySink.DIRECT),
              null,
              slot -> Long.MAX_VALUE,
              slot -> {
                rulesCalls.incrementAndGet(); // asked after the first checkpoint
                return null;
              },
              tip::get,
              () -> "token",
              400L,
              new ForgeBodyPrebuild.Stats(),
              eb.prebuilder(),
              manual ? queue::add : Runnable::run);
    }

    /** Another pool of the same producer: shares this world's pre-build and speculative shadow. */
    ProducerWiring.ForgeBody secondPool(AtomicReference<List<Mempool.Tx>> ownOverflow) {
      return ProducerWiring.productionForgeBody(
          mempool,
          new AtomicBoolean(),
          () -> new BlockPacker.Limits(BODY_LIMIT, 0, 0),
          () -> Era.CONWAY.protocolMajorLow(),
          null,
          (txId, slot) -> false,
          ownOverflow,
          new AtomicReference<>(ForgeTelemetrySink.DIRECT),
          null,
          slot -> Long.MAX_VALUE,
          slot -> null,
          tip::get,
          () -> "token",
          400L,
          new ForgeBodyPrebuild.Stats(),
          new EbCounter().prebuilder(),
          Runnable::run,
          body.prebuild(),
          body.speculative());
    }

    /** Run everything the executor queued (FIFO), including what the tasks queue. */
    void drain() {
      while (!queue.isEmpty()) {
        queue.poll().run();
      }
    }

    /** Counts the EB prepare / deliver calls (the unreserved build and the hit hand-off). */
    private final class EbCounter {
      ForgeBodyPrebuild.EbPrebuilder prebuilder() {
        return new ForgeBodyPrebuild.EbPrebuilder() {
          @Override
          public Object prepare(long slot, List<Mempool.Tx> o) {
            ebPrepared.incrementAndGet();
            return new Object();
          }

          @Override
          public void deliver(Object prepared) {
            ebDelivered.incrementAndGet();
          }
        };
      }
    }

    /** H's transactions for {@code content}; also the UTxO H leaves behind (for the adoption). */
    void makeH(Content content) {
      List<byte[]> raws = new ArrayList<>();
      switch (content) {
        case PLAIN_WITH_DESCENDANTS, LEIOS_CERTIFIED, OWN_POOL -> {
          for (int i = 0; i < 25; i++) {
            raws.add(txs[i]);
          }
        }
        case PLAIN_NO_CHILDREN -> {
          for (int i = 200; i < 225; i++) {
            raws.add(txs[i]);
          }
        }
        case CONFLICT_WITH_DESCENDANTS -> {
          for (int i = 100; i < 110; i++) {
            // A different transaction (a validity bound changes its id) spending the SAME input.
            raws.add(spending(filled(32, (i % 250) + 1, i / 250), 0, 1_000_000));
          }
        }
        case WITHDRAWAL -> raws.add(withExtra(filled(32, 0xEE, 1), 5, 29));
        case DONATION -> raws.add(withExtra(filled(32, 0xEE, 2), 22, 0));
        case CERTIFICATE -> raws.add(withExtra(filled(32, 0xEE, 3), 4, 0));
      }
      hTxs = new ArrayList<>();
      for (byte[] raw : raws) {
        hTxs.add(Mempool.Tx.decode(raw));
      }
    }

    PendingParent pendingParent(Content content) {
      Mempool.ForgeValidationState state = mempool.forgeValidationState(SLOT);
      return new PendingParent(
          hHash,
          hash(0),
          SLOT - 1,
          1,
          state == null ? 0 : state.forgeEpoch(),
          content == Content.LEIOS_CERTIFIED,
          content == Content.OWN_POOL,
          hTxs);
    }

    /** The node adopts H: the tip moves, the UTxO changes, the mempool reconciles for real. */
    void adopt() {
      Map<Transaction.Input, UtxoEntry> next = new HashMap<>(utxo);
      for (Mempool.Tx tx : hTxs) {
        for (Transaction.Input in : tx.transaction().inputs()) {
          next.remove(in);
        }
        for (int i = 0; i < tx.transaction().outputs().size(); i++) {
          next.put(
              new Transaction.Input(tx.transaction().txId(), i),
              LedgerValidator.entryOf(tx.transaction().outputs().get(i)));
        }
      }
      tip.set(HexFormat.of().formatHex(hHash));
      mempool.revalidate(next);
      mempool.publishRevalidatedAt(new LedgerPoint(SLOT - 1, hHash));
    }

    void triggerPrebuild() {
      msBeforeStart.set(400);
      body.prebuild().prebuild(SLOT, START, () -> START.minusMillis(msBeforeStart.get()));
    }

    List<RawTx> atSlot() {
      msBeforeStart.set(0);
      overflow.set(List.of());
      return body.supplier().apply(SLOT);
    }
  }

  /** One scenario point's result. */
  private record Outcome(
      List<byte[]> forged,
      Map<String, Long> delta,
      boolean validSpeculation,
      boolean slotAdopted,
      int ebPrepared,
      int ebDelivered) {}

  private String saved;

  // The shadow counters are process-wide; a test reads its own delta.
  private Map<String, Long> baseline = Map.of();

  private long dc(String key) {
    return ProducerWiring.SPECULATIVE_STATS.count(key) - baseline.getOrDefault(key, 0L);
  }

  @BeforeEach
  void save() {
    saved = System.getProperty(SpeculativeShadow.PROPERTY);
    baseline = ProducerWiring.SPECULATIVE_STATS.snapshot();
    PendingParentFeed.shared().clear();
  }

  @AfterEach
  void restore() {
    if (saved == null) {
      System.clearProperty(SpeculativeShadow.PROPERTY);
    } else {
      System.setProperty(SpeculativeShadow.PROPERTY, saved);
    }
  }

  /**
   * Run one point. Timeline relative to S: header at -dh, verified body at -dh+db, adoption at
   * -dh+db+da; the forge runs at max(adoption, 0) when H is adopted within the pending-wait bound
   * and otherwise at S on T.
   */
  private static Outcome run(boolean shadow, Content content, long dh, long db, long da) {
    return run(shadow, content, dh, db, da, false);
  }

  private static Outcome run(
      boolean shadow, Content content, long dh, long db, long da, boolean refScripts) {
    if (shadow) {
      System.setProperty(SpeculativeShadow.PROPERTY, "shadow");
    } else {
      System.clearProperty(SpeculativeShadow.PROPERTY);
    }
    PendingParentFeed.shared().clear();
    World w = new World(refScripts, false);
    w.makeH(content);
    SpeculativeShadow spec = w.body.speculative();
    assertEquals(shadow, spec != null);
    Map<String, Long> before = spec == null ? Map.of() : spec.stats().snapshot();
    long bodyAt = -dh + db;
    long adoptAt = bodyAt + da;
    boolean adoptedBeforeForge = adoptAt <= WAIT_MS; // the pending wait reaches it
    long forgeAt = adoptedBeforeForge ? Math.max(adoptAt, 0) : 0;
    boolean offered = bodyAt <= forgeAt;
    // The events in time order; at a tie the offer goes first, then the trigger, then the adoption.
    // The plain pre-build trigger (S-400) is what arms the speculation.
    record Ev(long at, int prio, Runnable run) {}
    List<Ev> events = new ArrayList<>();
    events.add(new Ev(-400, 1, w::triggerPrebuild));
    if (offered) {
      events.add(
          new Ev(bodyAt, 0, () -> PendingParentFeed.shared().offer(w.pendingParent(content))));
    }
    if (adoptedBeforeForge) {
      events.add(new Ev(adoptAt, 2, w::adopt));
    }
    events.sort(java.util.Comparator.comparingLong(Ev::at).thenComparingInt(Ev::prio));
    for (Ev e : events) {
      w.msBeforeStart.set(-e.at()); // the hand-set clock the slot start is measured against
      e.run().run();
    }
    List<RawTx> forged = w.atSlot();
    if (spec != null) {
      spec.sweep(SLOT + 1); // the slot is over: a first attempt that never saw H is counted
    }
    Map<String, Long> delta = new java.util.TreeMap<>();
    if (spec != null) {
      spec.stats()
          .snapshot()
          .forEach((k, v) -> delta.merge(k, v - before.getOrDefault(k, 0L), Long::sum));
      delta.values().removeIf(v -> v == 0L);
    }
    // The independent oracle: the speculation is VALID iff its content could be speculated on, the
    // speculative build ran while the tip was still T (at the later of the body's arrival and the
    // arm at S-400), the body was offered, and the adoption landed within the wait.
    // A build that would not finish before S (less than 150 ms + 25 ms left) is not started.
    boolean valid =
        content.eligible
            && offered
            && adoptedBeforeForge
            && Math.max(bodyAt, -400) <= adoptAt
            && Math.max(bodyAt, -400) <= -175;
    List<byte[]> bodies = new ArrayList<>();
    for (RawTx t : forged) {
      bodies.add(t.body());
    }
    Outcome o =
        new Outcome(
            bodies, delta, valid, adoptedBeforeForge, w.ebPrepared.get(), w.ebDelivered.get());
    w.body.prebuild().close();
    if (spec != null) {
      spec.close();
    }
    PendingParentFeed.shared().clear();
    return o;
  }

  private static void report(String tag, Content c, long dh, long db, long da, Outcome o) {
    System.out.println(
        "SCENARIO B "
            + tag
            + " content="
            + c
            + " dh="
            + dh
            + " db="
            + db
            + " da="
            + da
            + " adopted="
            + o.slotAdopted()
            + " expectValid="
            + o.validSpeculation()
            + " eb(prepared/delivered)="
            + o.ebPrepared()
            + "/"
            + o.ebDelivered()
            + " counters="
            + o.delta());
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

  private static long d(Outcome o, String k) {
    return o.delta().getOrDefault(k, 0L);
  }

  private static long dPrefix(Outcome o, String prefix) {
    long n = 0;
    for (Map.Entry<String, Long> e : o.delta().entrySet()) {
      if (e.getKey().startsWith(prefix)) {
        n += e.getValue();
      }
    }
    return n;
  }

  @Test
  void sweep_agreementEqualsTheValidSpeculationsAndEveryOtherSlotNamesItsReason() {
    long[] dhs = {900, 600, 300, 100};
    long[] dbs = {50, 250};
    long[] das = {20, 150, 380, 1000};
    int points = 0;
    int validPoints = 0;
    long agrees = 0;
    long disagrees = 0;
    for (Content c : Content.values()) {
      for (long dh : dhs) {
        for (long db : dbs) {
          for (long da : das) {
            points++;
            Outcome off = run(false, c, dh, db, da);
            Outcome on = run(true, c, dh, db, da);
            report("shadow", c, dh, db, da, on);
            // The forged block does not depend on the shadow: byte-identical bodies.
            assertTrue(
                sameBytes(off.forged(), on.forged()),
                "shadow must not change the forged body: " + c + " " + dh + "/" + db + "/" + da);
            // No extra reservation or delivery: the EB hand-off to the announce path is the real
            // forge's alone.
            assertEquals(
                off.ebDelivered(), on.ebDelivered(), "the speculation delivers nothing to the EB");
            long eligible = d(on, "eligible");
            long agree = d(on, "agree");
            long disagree = dPrefix(on, "disagree:");
            agrees += agree;
            disagrees += disagree;
            assertEquals(
                0, d(on, "gate_pass_invalid"), "a passing gate never admits an invalid body");
            assertEquals(0, d(on, "error"));
            if (on.validSpeculation()) {
              validPoints++;
              assertEquals(
                  1,
                  agree,
                  "valid speculation => agreement: " + c + " " + dh + "/" + db + "/" + da);
              assertEquals(0, disagree);
            } else {
              assertEquals(0, agree, "no agreement without a valid speculation: " + c);
              if (eligible == 1) {
                assertEquals(1, disagree, "an eligible slot that disagrees names its reason: " + c);
              } else {
                assertEquals(0, disagree, "an ineligible slot is not a disagreement");
              }
            }
          }
        }
      }
    }
    System.out.println(
        "SCENARIO B SUMMARY points="
            + points
            + " validSpeculations="
            + validPoints
            + " agree="
            + agrees
            + " disagree="
            + disagrees);
    assertEquals(validPoints, agrees, "agreement count == slots where the speculation is valid");
    assertTrue(validPoints > 0);
  }

  @Test
  void plainParentAgrees_theSpeculativeBodyIsTheFreshPackOnTheAdoptedParent() {
    Outcome on = run(true, Content.PLAIN_WITH_DESCENDANTS, 300, 50, 100);
    assertEquals(1, d(on, "eligible"));
    assertEquals(1, d(on, "built"));
    assertEquals(1, d(on, "gate_pass"));
    assertEquals(1, d(on, "agree"));
    assertTrue(on.ebPrepared() >= 0);
  }

  @Test
  void conflictingParentStillAgrees_conflictsAndTheirDescendantsAreLeftOut() {
    Outcome on = run(true, Content.CONFLICT_WITH_DESCENDANTS, 300, 50, 100);
    assertEquals(
        1, d(on, "agree"), "the optimistic set predicted the real reconcile: " + on.delta());
  }

  @Test
  void eachNoSpeculateContentIsCountedAndNeverBuilt() {
    for (Content c :
        new Content[] {
          Content.WITHDRAWAL,
          Content.DONATION,
          Content.CERTIFICATE,
          Content.LEIOS_CERTIFIED,
          Content.OWN_POOL
        }) {
      Outcome on = run(true, c, 300, 50, 100);
      assertEquals(0, d(on, "built"), c.name());
      assertEquals(0, d(on, "agree"), c.name());
      assertEquals(1, dPrefix(on, "ineligible:"), c.name() + " " + on.delta());
      assertEquals(
          1, dPrefix(on, "disagree:no-candidate(ineligible:"), c.name() + " " + on.delta());
    }
  }

  @Test
  void aBodyThatArrivesAfterTheAdoptionIsTooLate_andNamesWhy() {
    Outcome on = run(true, Content.PLAIN_WITH_DESCENDANTS, 300, 250, -100 - 300);
    // body at -50 ms, adoption at -450 ms: adopted first, so the parent is no longer the pending
    // one when the body arrives.
    assertEquals(0, d(on, "agree"));
    assertEquals(1, d(on, "skipped:not-pending-at-offer"), on.delta().toString());
    assertEquals(0, d(on, "eligible"), "H was already adopted when the body arrived");
  }

  @Test
  void aParentAdoptedAfterTheWaitMakesTheSlotForgeOnT_andIsSkippedNotCounted() {
    Outcome on = run(true, Content.PLAIN_WITH_DESCENDANTS, 300, 50, 1000);
    assertFalse(on.slotAdopted());
    assertEquals(1, d(on, "skipped:tip-not-h"));
    assertEquals(0, d(on, "eligible"));
    assertEquals(0, dPrefix(on, "disagree:"));
  }

  @Test
  void aCandidateThatTheMempoolMovedUnderIsRefusedByTheGate_andNamesTheGate() {
    System.setProperty(SpeculativeShadow.PROPERTY, "shadow");
    World w = new World();
    w.makeH(Content.PLAIN_NO_CHILDREN);
    SpeculativeShadow spec = w.body.speculative();
    Map<String, Long> before = spec.stats().snapshot();
    w.triggerPrebuild();
    spec.onPendingParent(SLOT, w.pendingParent(Content.PLAIN_NO_CHILDREN));
    w.adopt();
    // A held transaction the speculation selected disappears from the mempool after the build
    // (a gate-2 drop): remove the first candidate, then reconcile again at H.
    List<Mempool.Tx> held = w.mempool.forgeSnapshot();
    assertNotNull(held);
    w.mempool.remove(List.of(held.get(0).transaction().txId()), SLOT - 1);
    w.mempool.publishRevalidatedAt(new LedgerPoint(SLOT - 1, w.hHash));
    w.atSlot();
    Map<String, Long> after = spec.stats().snapshot();
    long dropped =
        after.getOrDefault("disagree:gate:dropped-from-held", 0L)
            - before.getOrDefault("disagree:gate:dropped-from-held", 0L);
    assertEquals(1, dropped, after.toString());
    assertEquals(
        0L,
        after.getOrDefault("agree", 0L) - before.getOrDefault("agree", 0L),
        "a refused gate is never an agreement");
    w.body.prebuild().close();
    spec.close();
  }

  @Test
  void flagDefaultsOff_noShadowObjectAndNoWork() {
    System.clearProperty(SpeculativeShadow.PROPERTY);
    World w = new World();
    assertEquals(null, w.body.speculative());
    assertEquals(SpeculativeShadow.Mode.OFF, SpeculativeShadow.configuredMode());
    System.setProperty(SpeculativeShadow.PROPERTY, "bogus");
    assertEquals(SpeculativeShadow.Mode.OFF, SpeculativeShadow.configuredMode());
    w.body.prebuild().close();
  }

  @Test
  void referenceScriptsInTheHeldSet_theBudgetWalkAgreesBetweenSpeculationAndFreshPack() {
    Outcome on = run(true, Content.PLAIN_WITH_DESCENDANTS, 300, 50, 100, true);
    assertEquals(1, d(on, "agree"), on.delta().toString());
    assertEquals(0, d(on, "gate_pass_invalid"));
    Outcome conflict = run(true, Content.CONFLICT_WITH_DESCENDANTS, 300, 50, 100, true);
    assertEquals(1, d(conflict, "agree"), conflict.delta().toString());
  }

  @Test
  void aBuildStillInFlightAtTheSlotIsAMissWithItsReason_andItsLateResultIsNeverKept() {
    System.setProperty(SpeculativeShadow.PROPERTY, "shadow");
    PendingParentFeed.shared().clear();
    World w = new World(false, true);
    w.makeH(Content.PLAIN_NO_CHILDREN);
    SpeculativeShadow spec = w.body.speculative();
    w.triggerPrebuild();
    w.drain(); // the plain pre-build runs first
    PendingParentFeed.shared().offer(w.pendingParent(Content.PLAIN_NO_CHILDREN));
    assertEquals(1, w.queue.size(), "the speculative build is queued on the shared executor");
    w.adopt();
    w.atSlot(); // the slot arrives while the build has not started
    // The build and the comparison both queue on the shared executor, build first. The build finds
    // its offer consumed and keeps nothing; the comparison names the miss.
    w.drain();
    assertEquals(1, dc("disagree:no-candidate(queued)"));
    assertEquals(0, dc("built"), spec.stats().snapshot().toString());
    w.body.prebuild().close();
    spec.close();
  }

  @Test
  void aNewerOfferSupersedes_oneQueuedTaskAndOnlyTheLatestOfferIsBuilt() {
    System.setProperty(SpeculativeShadow.PROPERTY, "shadow");
    PendingParentFeed.shared().clear();
    World w = new World(false, true);
    w.makeH(Content.DONATION); // would count ineligible:h-donation if it were ever built
    PendingParent donation = w.pendingParent(Content.DONATION);
    PendingParent stale = // another block at the same height: a different hash
        new PendingParent(hash(66), hash(0), SLOT - 1, 1, 0, false, false, donation.txs());
    w.makeH(Content.PLAIN_NO_CHILDREN);
    SpeculativeShadow spec = w.body.speculative();
    w.triggerPrebuild();
    w.drain();
    PendingParentFeed.shared().offer(stale);
    PendingParentFeed.shared().offer(w.pendingParent(Content.PLAIN_NO_CHILDREN));
    assertEquals(1, w.queue.size(), "the queue is bounded to one task");
    w.drain();
    assertEquals(0, dc("ineligible:h-donation"), "the stale offer is never built");
    assertEquals(1, dc("built"));
    w.adopt();
    w.atSlot();
    w.drain(); // the comparison runs on the shared executor too
    assertEquals(1, dc("agree"), spec.stats().snapshot().toString());
    w.body.prebuild().close();
    spec.close();
  }

  @Test
  void aTipMovedReforgeOnHIsTheAttemptThatIsCompared() {
    System.setProperty(SpeculativeShadow.PROPERTY, "shadow");
    PendingParentFeed.shared().clear();
    World w = new World();
    w.makeH(Content.PLAIN_NO_CHILDREN);
    SpeculativeShadow spec = w.body.speculative();
    w.triggerPrebuild();
    PendingParentFeed.shared().offer(w.pendingParent(Content.PLAIN_NO_CHILDREN));
    w.atSlot(); // the first attempt builds on T: nothing is consumed
    assertEquals(0, dc("eligible"));
    w.adopt();
    w.atSlot(); // the re-forge on H
    assertEquals(1, dc("eligible"));
    assertEquals(1, dc("agree"), spec.stats().snapshot().toString());
    spec.sweep(SLOT + 1);
    assertEquals(0, dc("skipped:tip-not-h"), "H was forged on after all");
    w.body.prebuild().close();
    spec.close();
  }

  @Test
  void aSecondPoolsForgeResolvesTheSharedShadowAtItsOwnSlot() {
    System.setProperty(SpeculativeShadow.PROPERTY, "shadow");
    PendingParentFeed.shared().clear();
    World w = new World();
    w.makeH(Content.PLAIN_WITH_DESCENDANTS);
    SpeculativeShadow spec = w.body.speculative();
    AtomicReference<List<Mempool.Tx>> ownOverflow = new AtomicReference<>(List.of());
    ProducerWiring.ForgeBody second = w.secondPool(ownOverflow);
    assertSame(spec, second.speculative(), "one shadow for the producer");
    // The trigger arms the first pool's pre-build (and so the shadow); only the SECOND pool forges.
    w.msBeforeStart.set(400);
    w.triggerPrebuild();
    w.msBeforeStart.set(250);
    PendingParentFeed.shared().offer(w.pendingParent(Content.PLAIN_WITH_DESCENDANTS));
    w.msBeforeStart.set(150);
    w.adopt();
    w.msBeforeStart.set(0);
    List<RawTx> forged = second.supplier().apply(SLOT);
    spec.sweep(SLOT + 1);

    assertFalse(forged.isEmpty());
    assertEquals(1, dc("agree"), "the second pool's slot is compared: " + dc("disagree"));
    assertEquals(0, dc("skipped:stale"), "the shadow was resolved, not left to go stale");
    w.body.prebuild().close();
    spec.close();
  }

  @Test
  void aSlotWhoseSupplierIsNeverCalledIsCountedStaleAndCleared() {
    System.setProperty(SpeculativeShadow.PROPERTY, "shadow");
    PendingParentFeed.shared().clear();
    World w = new World();
    w.makeH(Content.PLAIN_NO_CHILDREN);
    SpeculativeShadow spec = w.body.speculative();
    w.triggerPrebuild();
    PendingParentFeed.shared().offer(w.pendingParent(Content.PLAIN_NO_CHILDREN));
    spec.arm(SLOT + 10); // the next led slot: the old one is over and was never forged
    assertEquals(1, dc("skipped:stale"));
    w.body.prebuild().close();
    spec.close();
  }

  @Test
  void armWithAnAlreadyAdoptedLatestRegistersNothing_steadyStateIsNotEligible() {
    System.setProperty(SpeculativeShadow.PROPERTY, "shadow");
    PendingParentFeed.shared().clear();
    World w = new World();
    w.makeH(Content.PLAIN_NO_CHILDREN);
    SpeculativeShadow spec = w.body.speculative();
    // The last fetched block is on the feed, and by the next arm it is adopted.
    PendingParentFeed.shared().offer(w.pendingParent(Content.PLAIN_NO_CHILDREN));
    w.adopt();
    w.triggerPrebuild(); // the arm: latest is no longer pending
    w.atSlot(); // the slot forges on H
    spec.sweep(SLOT + 1);
    assertEquals(1, dc("armed"));
    assertEquals(1, dc("arm:latest-adopted"), "the arm says WHY nothing was registered");
    assertEquals(0, dc("eligible"), spec.stats().snapshot().toString());
    assertEquals(0, dc("built"));
    assertEquals(0, dc("ineligible:parent-not-tip"));
    long disagreements = 0;
    for (Map.Entry<String, Long> e : ProducerWiring.SPECULATIVE_STATS.snapshot().entrySet()) {
      if (e.getKey().startsWith("disagree:")) {
        disagreements += e.getValue() - baseline.getOrDefault(e.getKey(), 0L);
      }
    }
    assertEquals(0, disagreements);
    w.body.prebuild().close();
    spec.close();
  }

  @Test
  void aPlainRequestDuringASpeculativeBuildMakesItStopAtItsNextCheckpoint() {
    System.setProperty(SpeculativeShadow.PROPERTY, "shadow");
    PendingParentFeed.shared().clear();
    World w = new World(false, true);
    w.makeH(Content.PLAIN_NO_CHILDREN);
    SpeculativeShadow spec = w.body.speculative();
    w.triggerPrebuild();
    w.drain(); // the plain pre-build
    PendingParentFeed.shared().offer(w.pendingParent(Content.PLAIN_NO_CHILDREN));
    assertEquals(1, w.queue.size());
    int rulesBefore = w.rulesCalls.get();
    // Inside the speculative build's first filter, a plain request arrives (e.g. a re-arm).
    w.onReserved =
        () -> {
          w.onReserved = null;
          w.body.prebuild().prebuild(SLOT);
        };
    w.queue.poll().run(); // the speculative task only
    assertEquals(1, dc("ineligible:build-declined"), spec.stats().snapshot().toString());
    assertEquals(
        rulesBefore,
        w.rulesCalls.get(),
        "it stopped at the first checkpoint, before the rules lookup");
    assertEquals(0, dc("built"));
    assertEquals(1, w.queue.size(), "the plain build is queued right behind it");
    w.body.prebuild().close();
    spec.close();
  }

  @Test
  void anArmWithNothingOnTheFeedIsCountedAsSuch_silenceIsNeverAmbiguous() {
    System.setProperty(SpeculativeShadow.PROPERTY, "shadow");
    PendingParentFeed.shared().clear();
    World w = new World();
    w.triggerPrebuild();
    assertEquals(1, dc("armed"));
    assertEquals(1, dc("arm:no-latest"));
    // An offer after the arm is seen by the armed pool and counted.
    w.makeH(Content.PLAIN_NO_CHILDREN);
    PendingParentFeed.shared().offer(w.pendingParent(Content.PLAIN_NO_CHILDREN));
    assertEquals(1, dc("offer:received-armed"));
    w.body.prebuild().close();
    w.body.speculative().close();
  }

  @Test
  void theExpositionHasRealLineBreaks_helpAndTypeAreTheirOwnLines() {
    SpeculativeShadow.Stats stats = new SpeculativeShadow.Stats();
    stats.inc("armed");
    String text = stats.prometheus();
    assertFalse(text.contains("\\n"), "no literal backslash-n: " + text);
    String[] lines = text.split("\n");
    assertTrue(lines[0].startsWith("# HELP bean_forge_speculative_total "));
    assertTrue(lines[1].startsWith("# TYPE bean_forge_speculative_total counter"));
    assertEquals("bean_forge_speculative_total{result=\"armed\"} 1", lines[2]);
  }

  // ---- fixtures ------------------------------------------------------------------------------

  private static byte[] hash(int n) {
    return filled(32, 0xA0, n);
  }

  private static byte[] txIdOf(byte[] tx) {
    return Mempool.Tx.decode(tx).transaction().txId();
  }

  /** A transaction spending output 0 of a held parent: its script-locked output, witnessed. */
  private static byte[] child(byte[] parentTxId) {
    return tx(parentTxId, 0, -1, -1, 0, true, null);
  }

  private static byte[] spending(byte[] inputId, int index, long invalidHereafter) {
    return tx(inputId, index, invalidHereafter, -1, 0, false, null);
  }

  /**
   * A transaction spending {@code (inputId, 0)} with one extra body field: key 5 (a withdrawal of 1
   * from a reward account), 22 (a donation of 1) or 4 (a stake-registration certificate).
   */
  private static byte[] withExtra(byte[] inputId, int key, int unused) {
    return tx(inputId, 0, -1, key, unused, false, null);
  }

  private static final byte[] NATIVE_SCRIPT_PREIMAGE = {0x00, (byte) 0x82, 0x01, (byte) 0x80};

  /** Witness set {1: [[1, []]]}: the native script {@code all []}. */
  private static final byte[] NATIVE_WITNESS = {
    (byte) 0xa1, 0x01, (byte) 0x81, (byte) 0x82, 0x01, (byte) 0x80
  };

  /** Every output pays the always-true native script, so a child needs only that witness. */
  private static byte[] scriptAddress() {
    byte[] address = new byte[29];
    address[0] = 0x70;
    System.arraycopy(Blake2b.hash224(NATIVE_SCRIPT_PREIMAGE), 0, address, 1, 28);
    return address;
  }

  /** A transaction spending {@code inputId} and referencing {@code refInput} (a script UTxO). */
  private static byte[] withReference(byte[] inputId, byte[] refInput) {
    return tx(inputId, 0, -1, -1, 0, false, refInput);
  }

  private static byte[] refId(int i) {
    byte[] a = filled(32, 0x22, i);
    a[0] = 0x22;
    return a;
  }

  private static byte[] tx(
      byte[] inputId,
      int index,
      long invalidHereafter,
      int extraKey,
      int u,
      boolean witnessed,
      byte[] refInput) {
    int keys =
        3 + (invalidHereafter >= 0 ? 1 : 0) + (extraKey >= 0 ? 1 : 0) + (refInput != null ? 1 : 0);
    CborWriter body =
        new CborWriter()
            .writeMapHeader(keys)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(index)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(scriptAddress())
            .writeUInt(1)
            .writeUInt(5_000)
            .writeUInt(2)
            .writeUInt(0);
    if (invalidHereafter >= 0) {
      body.writeUInt(3).writeUInt(invalidHereafter);
    }
    if (refInput != null) {
      body.writeUInt(18).writeArrayHeader(1).writeArrayHeader(2).writeBytes(refInput).writeUInt(0);
    }
    if (extraKey == 5) {
      body.writeUInt(5).writeMapHeader(1).writeBytes(filled(29, 0xE0, 1)).writeUInt(1);
    } else if (extraKey == 22) {
      body.writeUInt(22).writeUInt(1);
    } else if (extraKey == 4) {
      body.writeUInt(4)
          .writeArrayHeader(1)
          .writeArrayHeader(2)
          .writeUInt(0)
          .writeArrayHeader(2)
          .writeUInt(0)
          .writeBytes(filled(28, 0xC0, 1));
    }
    byte[] wits = witnessed ? NATIVE_WITNESS : new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body.toByteArray())
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b, int last) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    a[n - 1] = (byte) last;
    a[n - 2] = (byte) (last >> 8);
    return a;
  }
}
