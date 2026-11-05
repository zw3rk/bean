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
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.forge.ForgeCertifyingEbBudget;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;

/**
 * The certifying RB's EB build has a wall-time budget ({@link ForgeCertifyingEbBudget}), a safety
 * net for the one-shot certificate: on darwin-2 (2026-11-03) that build ran 247-947 ms before the
 * RB was signed, and 2 of 32 certifying RBs were displaced by a rival's same-slot block while it
 * ran. A build past its budget announces no EB, so the RB forges the certificate alone; its
 * candidates stay held for the next block.
 *
 * <p>Held, in order: {@code A} (in the certified closure), {@code B} (spends A's output), {@code X}
 * (spends the input the closure-only {@code Y} spends) and {@code Z} (unrelated).
 */
final class Regression_certifying_eb_budget {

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

  private record Fixture(Mempool mempool, Built b, Built z, List<Mempool.Tx> closure) {}

  private static Fixture fixture() {
    byte[] inA = filled(32, 0x31);
    byte[] inX = filled(32, 0x32);
    byte[] inZ = filled(32, 0x34);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] in : List.of(inA, inX, inZ)) {
      tip.put(
          new Transaction.Input(in, 0),
          new UtxoEntry(1_000, Credential.keyHash(Blake2b.hash224(VKEY)), MultiAsset.EMPTY));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setProtocolMajor(10);
    Built a = tx(inA, 1_000);
    Built b = tx(a.id(), 1_000);
    Built x = tx(inX, 1_000);
    Built z = tx(inZ, 1_000);
    for (Built t : List.of(a, b, x, z)) {
      assertTrue(mempool.admit(t.standalone()) instanceof Mempool.Accepted, "fixture admits");
    }
    Built y = tx(inX, 999); // the closure's spend of X's input; never held here
    List<Mempool.Tx> closure =
        List.of(Mempool.Tx.decode(a.standalone()), Mempool.Tx.decode(y.standalone()));
    return new Fixture(mempool, b, z, closure);
  }

  private static ProducerWiring.BodyBuilder builder(Mempool mempool) {
    return ProducerWiring.forgeBodyBuilder(
        mempool,
        new AtomicBoolean(),
        () -> new BlockPacker.Limits(1 << 20, 0, 0),
        () -> Era.CONWAY.protocolMajorLow(),
        null,
        null,
        null,
        slot -> Long.MAX_VALUE,
        null);
  }

  /** A clock that reads {@code 0} at the context's creation and {@code later} ever after. */
  private static LongSupplier steppingTo(long later) {
    AtomicLong reads = new AtomicLong();
    return () -> reads.getAndIncrement() == 0 ? 0L : later;
  }

  private static List<Mempool.Tx> build(Fixture f, long budgetMs, LongSupplier clock) {
    return ProducerWiring.certifyingEbOverflow(
        builder(f.mempool()),
        SLOT,
        ProducerWiring.BodyCtx.liveCertifying(
            ForgeTelemetrySink.DIRECT, f.closure(), budgetMs, clock));
  }

  private static List<String> ids(List<Mempool.Tx> txs) {
    List<String> ids = new ArrayList<>();
    for (Mempool.Tx tx : txs) {
      ids.add(HexFormat.of().formatHex(tx.transaction().txId()));
    }
    return ids;
  }

  /** (+) Within its budget the certifying EB is the rebased held set, as without a budget. */
  @Test
  void withinTheBudgetTheCertifyingEbIsTheRebasedHeldSet() {
    Fixture f = fixture();
    String out =
        stdout(() -> assertEquals(List.of(f.b().hex(), f.z().hex()), ids(build(f, 400, () -> 7L))));
    assertFalse(out.contains("budget"), out);
  }

  /**
   * (-) A build whose budget is spent announces no EB: the RB forges cert-only, the WARNING names
   * the budget and the property, and nothing leaves the mempool.
   */
  @Test
  void aBuildPastItsBudgetAnnouncesNoEbAndKeepsTheHeldSet() {
    Fixture f = fixture();
    @SuppressWarnings("unchecked")
    List<Mempool.Tx>[] eb = new List[1];
    String out = stdout(() -> eb[0] = build(f, 400, steppingTo(401_000_000L)));
    assertTrue(eb[0].isEmpty(), "no EB past the budget");
    assertTrue(out.contains("passed its 400 ms budget after snapshot"), out);
    assertTrue(out.contains("the RB forges the certificate alone"), out);
    assertTrue(out.contains(ForgeCertifyingEbBudget.PROPERTY), out);
    assertTrue(out.contains("mode=certify+eb"), "the tick line still reports the build: " + out);
    assertEquals(4, f.mempool().size(), "the candidates stay held");
  }

  /** (+) Exactly at the budget is not past it; a budget of 0 is off, however late the clock. */
  @Test
  void theBudgetIsExclusiveAndZeroTurnsItOff() {
    Fixture f = fixture();
    assertEquals(List.of(f.b().hex(), f.z().hex()), ids(build(f, 400, steppingTo(400_000_000L))));
    assertEquals(
        List.of(f.b().hex(), f.z().hex()), ids(build(f, 0, steppingTo(Long.MAX_VALUE / 2))));
  }

  /** The build's checkpoints, in order; each reads the clock once. */
  private static final List<String> CHECKPOINTS =
      List.of(
          "snapshot",
          "rebase",
          "forgeState",
          "rulesForSlot",
          "descendants",
          "ebShare",
          "ebRefScriptCap",
          "ebCompose");

  /** A clock at {@code 0} for its first {@code n} reads (the creation is the first), then late. */
  private static LongSupplier lateAfter(int n, AtomicLong reads) {
    return () -> reads.getAndIncrement() < n ? 0L : 401_000_000L;
  }

  /**
   * (-) Every checkpoint ends a build past its budget, and it is the one the WARNING names: a clock
   * that turns late on its k-th reading after the creation trips the k-th check. Deleting or
   * reordering a check fails here.
   */
  @Test
  void eachCheckpointEndsABuildPastItsBudget() {
    for (int k = 1; k <= CHECKPOINTS.size(); k++) {
      Fixture f = fixture();
      AtomicLong reads = new AtomicLong();
      LongSupplier clock = lateAfter(k, reads);
      @SuppressWarnings("unchecked")
      List<Mempool.Tx>[] eb = new List[1];
      String out = stdout(() -> eb[0] = build(f, 400, clock));
      String phase = CHECKPOINTS.get(k - 1);
      assertTrue(eb[0].isEmpty(), "no EB when the budget is found spent after " + phase);
      assertTrue(out.contains("passed its 400 ms budget after " + phase + " "), phase + ": " + out);
      assertEquals(k + 1, reads.get(), "the build stops at the check that found it spent");
    }
  }

  /**
   * (+) A build that stays within its budget reads the clock once per checkpoint and no more: there
   * is no check after the EB cut, so a clock late only after all of them still announces the EB.
   */
  @Test
  void aBuildWithinItsBudgetPassesEveryCheckpoint() {
    Fixture f = fixture();
    AtomicLong reads = new AtomicLong();
    List<Mempool.Tx> eb = build(f, 400, lateAfter(CHECKPOINTS.size() + 1, reads));
    assertEquals(List.of(f.b().hex(), f.z().hex()), ids(eb));
    assertEquals(CHECKPOINTS.size() + 1, reads.get(), "the creation plus one read per check");
  }

  /**
   * (-) The budget counts from the slot start: time spent before the build (the certify decision,
   * the closure decode, an earlier forge of the same slot) is spent budget, so the build is cut at
   * its first check, and the production share reports the cut.
   */
  @Test
  void theBudgetCountsFromTheSlotStart() {
    Fixture f = fixture();
    List<Mempool.Tx> spent =
        ProducerWiring.certifyingEbOverflow(
            builder(f.mempool()),
            SLOT,
            ProducerWiring.BodyCtx.liveCertifying(
                ForgeTelemetrySink.DIRECT, f.closure(), 400, () -> 0L, 401_000_000L));
    assertTrue(spent.isEmpty(), "401 ms spent before the build of a 400 ms budget");

    String saved = System.getProperty(ForgeCertifyingEbBudget.PROPERTY);
    try {
      System.clearProperty(ForgeCertifyingEbBudget.PROPERTY); // the 400 ms default
      ProducerWiring.CertifyingShare[] late = new ProducerWiring.CertifyingShare[1];
      String out =
          stdout(
              () ->
                  late[0] =
                      ProducerWiring.certifyingEbShare(
                          builder(f.mempool()),
                          SLOT,
                          f.closure(),
                          null,
                          java.time.Instant.now().minusSeconds(1)));
      assertTrue(late[0].budgetCut(), "a slot that started a second ago has spent 400 ms");
      assertTrue(late[0].overflow().isEmpty());
      assertTrue(out.contains("budget after snapshot "), out);
      // A generous budget, so the in-time half cannot flake on a slow host.
      System.setProperty(ForgeCertifyingEbBudget.PROPERTY, "60000");
      ProducerWiring.CertifyingShare onTime =
          ProducerWiring.certifyingEbShare(
              builder(f.mempool()), SLOT, f.closure(), null, java.time.Instant.now());
      assertFalse(onTime.budgetCut());
      assertEquals(List.of(f.b().hex(), f.z().hex()), ids(onTime.overflow()));
    } finally {
      if (saved == null) {
        System.clearProperty(ForgeCertifyingEbBudget.PROPERTY);
      } else {
        System.setProperty(ForgeCertifyingEbBudget.PROPERTY, saved);
      }
    }
  }

  /** (+) A huge budget saturates instead of wrapping its deadline into the past. */
  @Test
  void aHugeBudgetSaturatesInsteadOfCuttingEveryEb() {
    Fixture f = fixture();
    assertEquals(ForgeCertifyingEbBudget.MAX_MS, ForgeCertifyingEbBudget.saturate(Long.MAX_VALUE));
    assertEquals(
        List.of(f.b().hex(), f.z().hex()),
        ids(build(f, Long.MAX_VALUE, steppingTo(1_000_000_000L))));
    String saved = System.getProperty(ForgeCertifyingEbBudget.PROPERTY);
    try {
      System.setProperty(ForgeCertifyingEbBudget.PROPERTY, Long.toString(Long.MAX_VALUE));
      assertEquals(ForgeCertifyingEbBudget.MAX_MS, ForgeCertifyingEbBudget.configuredMs());
    } finally {
      if (saved == null) {
        System.clearProperty(ForgeCertifyingEbBudget.PROPERTY);
      } else {
        System.setProperty(ForgeCertifyingEbBudget.PROPERTY, saved);
      }
    }
  }

  /** (+) The property sets the budget; 0 is off; an unparsable value keeps the default. */
  @Test
  void theDefaultBudgetIsReadFromTheProperty() {
    String saved = System.getProperty(ForgeCertifyingEbBudget.PROPERTY);
    try {
      System.clearProperty(ForgeCertifyingEbBudget.PROPERTY);
      assertEquals(ForgeCertifyingEbBudget.DEFAULT_MS, ForgeCertifyingEbBudget.configuredMs());
      System.setProperty(ForgeCertifyingEbBudget.PROPERTY, "250");
      assertEquals(250L, ForgeCertifyingEbBudget.configuredMs());
      System.setProperty(ForgeCertifyingEbBudget.PROPERTY, "0");
      assertEquals(0L, ForgeCertifyingEbBudget.configuredMs());
      System.setProperty(ForgeCertifyingEbBudget.PROPERTY, "nonsense");
      assertEquals(ForgeCertifyingEbBudget.DEFAULT_MS, ForgeCertifyingEbBudget.configuredMs());
    } finally {
      if (saved == null) {
        System.clearProperty(ForgeCertifyingEbBudget.PROPERTY);
      } else {
        System.setProperty(ForgeCertifyingEbBudget.PROPERTY, saved);
      }
    }
  }

  /** What {@code action} logs: standard output and standard error (WARNINGs go to the latter). */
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
