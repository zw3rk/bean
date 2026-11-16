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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.forge.ForgeBodyPrebuild;
import com.zw3rk.bean.node.forge.ForgeCertifyingEbBudget;
import com.zw3rk.bean.node.forge.ForgePrebuildLead;
import com.zw3rk.bean.node.forge.ForgeSlotWait;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * OWNER 2026-11-03: the certifying variant of the forge-body pre-build. A slot whose parent will
 * likely be certified gets its certifying RB's EB (the held set rebased onto the certified closure)
 * built ahead, on a second worker, next to the plain pre-build; the slot's certify decision picks
 * the variant, and the other is dropped. Neither variant reserves anything, both are invalidated by
 * the same key, and a miss is today's synchronous build.
 *
 * <p>Held, in order: {@code A} (in the certified closure), {@code B} (spends A's output), {@code X}
 * (spends the input the closure-only {@code Y} spends) and {@code Z} (unrelated).
 */
final class Regression_certifying_prebuild_variant {

  private static String savedBudget;

  /** The builds here judge content and keys, not wall-clock timing. */
  @BeforeAll
  static void budgetOff() {
    savedBudget = System.getProperty(ForgeCertifyingEbBudget.PROPERTY);
    System.setProperty(ForgeCertifyingEbBudget.PROPERTY, "0");
  }

  @AfterAll
  static void budgetRestored() {
    if (savedBudget == null) {
      System.clearProperty(ForgeCertifyingEbBudget.PROPERTY);
    } else {
      System.setProperty(ForgeCertifyingEbBudget.PROPERTY, savedBudget);
    }
  }

  private static final byte[] SECRET = filled(32, 0x07);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SECRET);
  private static final byte[] ADDRESS = keyAddress();

  private static byte[] keyAddress() {
    byte[] address = new byte[29];
    address[0] = 0x60;
    System.arraycopy(Blake2b.hash224(VKEY), 0, address, 1, 28);
    return address;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private record Built(byte[] id, byte[] standalone) {
    String hex() {
      return HexFormat.of().formatHex(id);
    }
  }

  /** {@code input#0 -> one output of coin}, fee 0, key-witnessed. */
  private static Built tx(byte[] inputId, long coin) {
    return tx(inputId, coin, null);
  }

  /** As above; a non-null {@code refScript} (a script_ref [type, script]) rides the output. */
  private static Built tx(byte[] inputId, long coin, byte[] refScript) {
    CborWriter out =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(refScript == null ? 2 : 3)
            .writeUInt(0)
            .writeBytes(ADDRESS)
            .writeUInt(1)
            .writeUInt(coin);
    if (refScript != null) {
      out.writeUInt(3).writeTag(24).writeBytes(refScript);
    }
    byte[] rawBody = out.writeUInt(2).writeUInt(0).toByteArray();
    byte[] id = Blake2b.hash256(rawBody);
    byte[] wits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(VKEY)
            .writeBytes(Ed25519.sign(SECRET, id))
            .toByteArray();
    byte[] standalone =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(rawBody)
            .writeEncoded(wits)
            .writeBool(true)
            .writeNull()
            .toByteArray();
    return new Built(id, standalone);
  }

  private static final long SLOT = 10;
  private static final byte[] PARENT = filled(32, 0x77);

  /** The fixture, the production forge body over it, and the movable tip and reservation view. */
  private static final class Rig {
    final Mempool mempool;
    final Built a;
    final Built b;
    final Built x;
    final Built z;
    final List<byte[]> closureBytes;
    // The forge extends the candidate parent: the key's tip is its hash.
    final AtomicReference<String> tip = new AtomicReference<>(HexFormat.of().formatHex(PARENT));
    final Object reservations = new Object();
    final ProducerWiring.ForgeBody body;
    final AtomicInteger decodes = new AtomicInteger();
    final AtomicReference<String> skip = new AtomicReference<>();
    final CertifyingPrebuild certifying;

    Rig() {
      byte[] inA = filled(32, 0x41);
      byte[] inX = filled(32, 0x42);
      byte[] inZ = filled(32, 0x44);
      Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
      for (byte[] in : List.of(inA, inX, inZ)) {
        utxo.put(
            new Transaction.Input(in, 0),
            new UtxoEntry(1_000, Credential.keyHash(Blake2b.hash224(VKEY)), MultiAsset.EMPTY));
      }
      mempool = new Mempool(utxo, new ProtocolParams(0, 0), -1, 1 << 20);
      mempool.setProtocolMajor(10);
      a = tx(inA, 1_000);
      b = tx(a.id(), 1_000);
      x = tx(inX, 1_000);
      z = tx(inZ, 1_000);
      for (Built t : List.of(a, b, x, z)) {
        assertTrue(mempool.admit(t.standalone()) instanceof Mempool.Accepted, "fixture admits");
      }
      Built y = tx(inX, 999); // the closure's spend of X's input; never held here
      closureBytes = List.of(a.standalone(), y.standalone());
      body =
          ProducerWiring.productionForgeBody(
              mempool,
              new AtomicBoolean(),
              () -> new BlockPacker.Limits(1 << 20, 0, 0),
              () -> Era.CONWAY.protocolMajorLow(),
              null,
              (txId, slot) -> false,
              new AtomicReference<>(List.of()),
              new AtomicReference<>(ForgeTelemetrySink.DIRECT),
              null,
              null,
              null,
              tip::get,
              () -> reservations,
              400L,
              new ForgeBodyPrebuild.Stats(),
              null,
              Runnable::run);
      certifying =
          new CertifyingPrebuild(
              body.certifyingEb(),
              new CertifyingPrebuild.Source() {
                @Override
                public CertifyingPrebuild.Candidate candidate(long slot) {
                  String why = skip.get();
                  return why == null
                      ? new CertifyingPrebuild.Candidate(PARENT, null)
                      : CertifyingPrebuild.Candidate.skip(why);
                }

                @Override
                public LeiosProducerService.PreparedClosure decode(byte[] parentHash) {
                  decodes.incrementAndGet();
                  return prepared(parentHash, closureBytes);
                }
              },
              400L,
              Runnable::run);
    }

    /** The closure decoded as the announce path decodes it (mempool envelopes here). */
    LeiosProducerService.PreparedClosure prepared(byte[] parentHash, List<byte[]> bytes) {
      List<Mempool.Tx> decoded = new ArrayList<>();
      for (byte[] e : bytes) {
        decoded.add(Mempool.Tx.decode(e));
      }
      return new LeiosProducerService.PreparedClosure(
          parentHash.clone(), List.copyOf(bytes), 10, LeiosPrototype.active(), decoded);
    }
  }

  private static List<String> ids(List<Mempool.Tx> txs) {
    List<String> ids = new ArrayList<>();
    for (Mempool.Tx tx : txs) {
      ids.add(HexFormat.of().formatHex(tx.transaction().txId()));
    }
    return ids;
  }

  /**
   * (+) A certifying slot takes the pre-built variant: the same EB candidates as the slot-time
   * build, and its deferred tick line (tagged {@code prebuilt=hit mode=certify+eb}) is replayed at
   * the slot, once.
   */
  @Test
  void aCertifyingSlotTakesThePrebuiltVariant() {
    Rig r = new Rig();
    r.certifying.arm(SLOT);
    assertTrue(r.certifying.cachedForTest(), "the variant was built ahead");
    CertifyingPrebuild.Take take = r.certifying.take(SLOT, PARENT);
    assertEquals("hit", take.status());
    assertNotNull(take.hit());
    assertEquals(List.of(r.b.hex(), r.z.hex()), ids(take.hit().built().overflow()));
    List<Mempool.Tx> fresh =
        r.body.certifyingEb().overflowOnto(SLOT, r.prepared(PARENT, r.closureBytes).decoded());
    assertEquals(ids(fresh), ids(take.hit().built().overflow()), "the slot-time build agrees");
    String out = stdout(() -> r.body.certifyingEb().replay(take.hit().built()));
    assertTrue(out.contains("🌿 forge tick slot=10 "), out);
    assertTrue(out.contains(" prebuilt=hit"), out);
    assertTrue(out.contains(" mode=certify+eb"), out);
    assertEquals("miss(none)", r.certifying.take(SLOT, PARENT).status(), "single use");
  }

  /**
   * (+/-) A plain slot takes the plain variant; the certifying one built for the same slot is never
   * used and is dropped by the next arm. Neither variant reserved anything: the reservation view
   * never moved, and no held transaction left the mempool.
   */
  @Test
  void aPlainSlotTakesThePlainVariantAndTheCertifyingOneIsDropped() {
    Rig r = new Rig();
    r.body.prebuild().prebuildNow(SLOT);
    r.certifying.arm(SLOT);
    assertTrue(r.certifying.cachedForTest());
    r.body.supplier().apply(SLOT); // the slot did not certify: the plain path runs
    assertEquals("hit", r.body.prebuild().lastStatus());
    r.skip.set("gap<14");
    r.certifying.arm(SLOT + 1);
    assertFalse(r.certifying.cachedForTest(), "the unused certifying variant is gone");
    assertEquals("miss(none)", r.certifying.take(SLOT, PARENT).status());
    assertEquals(4, r.mempool.size(), "a pre-build drains and reserves nothing");
  }

  /** (-) A tip that moves after the builds invalidates both variants. */
  @Test
  void bothVariantsMissWhenTheTipMoves() {
    Rig r = new Rig();
    r.body.prebuild().prebuildNow(SLOT);
    r.certifying.arm(SLOT);
    r.tip.set("tip-2");
    assertEquals("miss(tip)", r.certifying.take(SLOT, PARENT).status());
    r.body.supplier().apply(SLOT);
    assertEquals("miss(tip)", r.body.prebuild().lastStatus());
  }

  /** (-) A mempool removal after the builds (a re-indexed held set) invalidates both variants. */
  @Test
  void bothVariantsMissWhenTheMempoolChanges() {
    Rig r = new Rig();
    r.body.prebuild().prebuildNow(SLOT);
    r.certifying.arm(SLOT);
    r.mempool.remove(List.of(r.x.id()));
    assertEquals("miss(mempool)", r.certifying.take(SLOT, PARENT).status());
    r.body.supplier().apply(SLOT);
    assertEquals("miss(mempool)", r.body.prebuild().lastStatus());
  }

  /**
   * (+/-) The certifying variant's key leaves out the RB body's packing limits and certificate
   * budget (a certificate becoming ready is what makes the slot certify), and keeps everything
   * else.
   */
  @Test
  void theCertifyingKeyIgnoresOnlyTheRbBodyInputs() {
    com.zw3rk.bean.node.forge.ForgeBodyKey k =
        new com.zw3rk.bean.node.forge.ForgeBodyKey(
            SLOT, "t", "r", 1, 2, 3, 4, 5, 10, "pp", "limits", 0L, 7L, null, 0L);
    com.zw3rk.bean.node.forge.ForgeBodyKey withCert =
        new com.zw3rk.bean.node.forge.ForgeBodyKey(
            SLOT, "t", "r", 1, 2, 3, 4, 5, 10, "pp", "other", 600L, 7L, null, 0L);
    assertEquals("limits", k.firstDifference(withCert), "the plain variant misses");
    assertEquals(k.forEbOnly(), withCert.forEbOnly(), "the certifying variant does not");
    com.zw3rk.bean.node.forge.ForgeBodyKey otherCap =
        new com.zw3rk.bean.node.forge.ForgeBodyKey(
            SLOT, "t", "r", 1, 2, 3, 4, 5, 10, "pp", "limits", 0L, 8L, null, 0L);
    assertEquals("eb-cap", k.forEbOnly().firstDifference(otherCap.forEbOnly()));
  }

  /**
   * (-) A candidate parent that is not the tip the build would extend (the tip moved between the
   * ahead check and the build) builds nothing.
   */
  @Test
  void aCandidateThatIsNotTheTipBuildsNothing() {
    Rig r = new Rig();
    r.tip.set("tip-2");
    r.certifying.arm(SLOT);
    assertFalse(r.certifying.cachedForTest());
    assertEquals(0, r.decodes.get(), "not even decoded");
  }

  /**
   * (+) The EB composition record of a slot (what the announced EB's {@code eb-announced} line
   * reads) is written by the variant the slot USES, at the slot: a pre-build only defers it, so two
   * variants built for one slot cannot overwrite each other's record.
   */
  @Test
  void onlyTheUsedVariantWritesTheSlotsEbRecord() {
    String key = com.zw3rk.bean.node.forge.ForgeEbComposition.COUNT_PROPERTY;
    String saved = System.getProperty(key);
    // A one-point range: the drawn tx target is always 9000, so the record's keptTxs is the
    // variant's whole share. A wider range (it was 1-9000, unseeded) draws the target 1 with
    // p = ln 1.5 / ln 9000 ~ 4.5% and legitimately caps the EB at one tx.
    System.setProperty(key, "9000-9000");
    try {
      com.zw3rk.bean.node.forge.ForgeEbComposition comp =
          com.zw3rk.bean.node.forge.ForgeEbComposition.shared();
      Rig r = new Rig();
      long slot = 7_777L; // a slot no other test touches in this JVM
      r.certifying.arm(slot);
      assertTrue(r.certifying.cachedForTest());
      assertNull(comp.appliedAt(slot), "the pre-build recorded nothing yet");
      CertifyingPrebuild.Take take = r.certifying.take(slot, PARENT);
      assertNotNull(take.hit());
      stdout(() -> r.body.certifyingEb().replay(take.hit().built()));
      assertNotNull(comp.appliedAt(slot), "the used variant records at the slot");
      assertEquals(2, comp.appliedAt(slot).keptTxs(), "its own share: B and Z");
    } finally {
      if (saved == null) {
        System.clearProperty(key);
      } else {
        System.setProperty(key, saved);
      }
    }
  }

  /** (-) Another parent at the slot (the tip was replaced by a sibling) is a miss. */
  @Test
  void anotherParentAtTheSlotIsAMiss() {
    Rig r = new Rig();
    r.certifying.arm(SLOT);
    assertEquals("miss(parent)", r.certifying.take(SLOT, filled(32, 0x78)).status());
  }

  /**
   * (+) A slot the ahead predicate says will not certify builds nothing: the worker is never used
   * and the closure never decoded; the slot, should it certify after all, reports not-armed.
   */
  @Test
  void aSlotThatWillNotCertifyBuildsNothing() {
    Rig r = new Rig();
    r.skip.set("no-quorum");
    r.certifying.arm(SLOT);
    assertFalse(r.certifying.cachedForTest());
    assertEquals(0, r.decodes.get());
    assertEquals("miss(not-armed)", r.certifying.take(SLOT, PARENT).status());
  }

  /**
   * (+/-) The slot reuses the pre-decoded closure only when it is the closure it holds now: the
   * same parent, protocol major, prototype and entry bytes (copies are fine); anything else is
   * decoded again.
   */
  @Test
  void thePreDecodedClosureIsUsedOnlyForTheSameBytes() {
    Rig r = new Rig();
    LeiosProducerService.PreparedClosure p = r.prepared(PARENT, r.closureBytes);
    List<byte[]> copies = new ArrayList<>();
    for (byte[] e : r.closureBytes) {
      copies.add(e.clone());
    }
    LeiosPrototype gen = LeiosPrototype.active();
    assertTrue(LeiosProducerService.preparedMatches(p, PARENT, r.closureBytes, 10, gen));
    assertTrue(LeiosProducerService.preparedMatches(p, PARENT, copies, 10, gen), "by content");
    List<byte[]> changed = new ArrayList<>(copies);
    changed.set(1, r.z.standalone());
    assertFalse(LeiosProducerService.preparedMatches(p, PARENT, changed, 10, gen));
    assertFalse(
        LeiosProducerService.preparedMatches(p, PARENT, copies.subList(0, 1), 10, gen), "size");
    assertFalse(LeiosProducerService.preparedMatches(p, PARENT, copies, 11, gen), "major");
    assertFalse(
        LeiosProducerService.preparedMatches(p, filled(32, 0x78), copies, 10, gen), "parent");
    assertFalse(LeiosProducerService.preparedMatches(null, PARENT, copies, 10, gen));
  }

  /**
   * (+) Each variant has its own lead (the trigger tests are in ProducerServiceAdaptiveLeadTest):
   * the certifying lead never raises the plain one.
   */
  @Test
  void theVariantsHaveTheirOwnLeads() {
    Rig r = new Rig();
    r.body.prebuild().useLeadForTest(new ForgePrebuildLead(400, 1000, true));
    assertEquals(0, r.body.prebuild().certifyingLeadMs(), "none wired");
    r.body.prebuild().onCertifyingArm((s, st, c) -> {}, () -> 1000L);
    assertEquals(400, r.body.prebuild().leadMs());
    assertEquals(1000, r.body.prebuild().certifyingLeadMs());
  }

  /**
   * (+) The certifying EB budget leaves out the time the pending-block and reconcile gates held the
   * slot (reconcileWait=600 ms on darwin-2): a build that starts 600 ms after the slot start after
   * a 550 ms gate wait has spent 50 ms of its 400 ms budget, not 600.
   */
  @Test
  void theBudgetLeavesOutTheGateWaitsOfTheSlot() {
    ForgeSlotWait waits = new ForgeSlotWait();
    waits.add(SLOT, 300_000_000L);
    waits.add(SLOT, 250_000_000L);
    assertEquals(550_000_000L, waits.nanosFor(SLOT));
    assertEquals(0L, waits.nanosFor(SLOT + 1), "another slot waited nothing");
    waits.add(SLOT + 1, 5L);
    assertEquals(0L, waits.nanosFor(SLOT), "only the latest slot is kept");

    Rig r = new Rig();
    String saved = System.getProperty(ForgeCertifyingEbBudget.PROPERTY);
    try {
      System.setProperty(ForgeCertifyingEbBudget.PROPERTY, "400");
      java.time.Instant slotStart = java.time.Instant.now().minusMillis(600);
      List<Mempool.Tx> closure = r.prepared(PARENT, r.closureBytes).decoded();
      ProducerWiring.CertifyingShare counted =
          r.body.certifyingEb().share(SLOT, closure, slotStart);
      assertTrue(counted.budgetCut(), "600 ms from the slot start with the wait counted");
      ProducerWiring.CertifyingShare excluded =
          r.body.certifyingEb().share(SLOT, closure, slotStart.plusNanos(550_000_000L));
      assertFalse(excluded.budgetCut(), "the 550 ms gate wait is not the build's");
      assertEquals(List.of(r.b.hex(), r.z.hex()), ids(excluded.overflow()));
    } finally {
      if (saved == null) {
        System.clearProperty(ForgeCertifyingEbBudget.PROPERTY);
      } else {
        System.setProperty(ForgeCertifyingEbBudget.PROPERTY, saved);
      }
    }
  }

  /** (+) The reconcile wait records what it waited for its slot (the budget's exclusion). */
  @Test
  void theReconcileWaitRecordsItsSlotWait() {
    com.zw3rk.bean.node.forge.ForgeReconcileWait.Stats stats =
        new com.zw3rk.bean.node.forge.ForgeReconcileWait.Stats();
    long[] now = {0L};
    com.zw3rk.bean.node.forge.ForgePendingWait.Readiness never =
        new com.zw3rk.bean.node.forge.ForgePendingWait.Readiness() {
          @Override
          public boolean ready(
              java.util.Optional<com.zw3rk.bean.storage.ImmutableDb.StoredBlock> tip) {
            return false;
          }

          @Override
          public long version() {
            return 0L;
          }

          @Override
          public void await(long lastSeen, java.time.Duration timeout) {
            now[0] += timeout.toNanos();
          }
        };
    com.zw3rk.bean.node.forge.ForgeReconcileWait.await(
        new com.zw3rk.bean.node.forge.ForgeReconcileWait.Config(
            never, 100L, s -> 0L, s -> 1_000_000_000L, () -> 0L, () -> now[0], null, stats),
        SLOT,
        java.util.Optional.empty());
    assertEquals(100_000_000L, stats.slotWait().nanosFor(SLOT), "the whole 100 ms bound");
  }

  /** What {@code action} logs: standard output and standard error. */
  private static String stdout(Runnable action) {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    java.io.PrintStream savedOut = System.out;
    java.io.PrintStream savedErr = System.err;
    try {
      java.io.PrintStream both =
          new java.io.PrintStream(out, true, java.nio.charset.StandardCharsets.UTF_8);
      System.setOut(both);
      System.setErr(both);
      action.run();
    } finally {
      System.setOut(savedOut);
      System.setErr(savedErr);
    }
    return out.toString(java.nio.charset.StandardCharsets.UTF_8);
  }
}
