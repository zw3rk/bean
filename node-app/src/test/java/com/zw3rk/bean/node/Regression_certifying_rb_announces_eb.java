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
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.forge.ForgeBodyPrebuild;
import com.zw3rk.bean.node.forge.ForgeCertifyingEbBudget;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A certifying RB also announces an EB (magic-164, 2026-11-02/03: all 52 of bean's certifying RBs
 * announced none, while all 1,131 of the Haskell producers' did). Upstream forges the certificate
 * into an otherwise empty body and announces a fresh EB from the mempool rebased onto the certified
 * closure (ouroboros-consensus leios-prototype eb760ad93, NodeKernel/Forge.hs:794-836).
 *
 * <p>The forge body's {@code certifyingEb} is that EB share: no RB body, so every candidate is the
 * EB's whatever the RB limit; the closure's own transactions leave (their children stay); an input
 * conflict with the closure leaves; a transaction another EB reserves stays out, as on every RB.
 *
 * <p>Held, in order: {@code A} (in the certified closure), {@code B} (spends A's output), {@code X}
 * (spends the input the closure-only {@code Y} spends), {@code R} (reserved by another EB) and
 * {@code Z} (unrelated).
 */
final class Regression_certifying_rb_announces_eb {

  private static String savedBudget;

  /**
   * These builds judge the EB's content, not its timing: the certifying EB budget (400 ms of wall
   * clock by default) is off, so a slow CI host can never cut an EB here.
   */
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

  private record Fixture(
      Mempool mempool, Built a, Built b, Built x, Built r, Built z, List<Mempool.Tx> closure) {}

  private static Fixture fixture() {
    byte[] inA = filled(32, 0x21);
    byte[] inX = filled(32, 0x22);
    byte[] inR = filled(32, 0x23);
    byte[] inZ = filled(32, 0x24);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] in : List.of(inA, inX, inR, inZ)) {
      tip.put(
          new Transaction.Input(in, 0),
          new UtxoEntry(1_000, Credential.keyHash(Blake2b.hash224(VKEY)), MultiAsset.EMPTY));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setProtocolMajor(10);
    Built a = tx(inA, 1_000);
    Built b = tx(a.id(), 1_000);
    Built x = tx(inX, 1_000);
    Built r = tx(inR, 1_000);
    Built z = tx(inZ, 1_000);
    for (Built t : List.of(a, b, x, r, z)) {
      assertTrue(mempool.admit(t.standalone()) instanceof Mempool.Accepted, "fixture admits");
    }
    Built y = tx(inX, 999); // the closure's spend of X's input; never held here
    List<Mempool.Tx> closure =
        List.of(Mempool.Tx.decode(a.standalone()), Mempool.Tx.decode(y.standalone()));
    return new Fixture(mempool, a, b, x, r, z, closure);
  }

  private static ProducerWiring.ForgeBody forgeBody(
      Fixture f, long rbLimit, AtomicReference<List<Mempool.Tx>> captured) {
    return forgeBody(
        f.mempool(), Set.of(f.r().hex()), rbLimit, captured, null, Era.CONWAY.protocolMajorLow());
  }

  private static ProducerWiring.ForgeBody forgeBody(
      Mempool mempool,
      Set<String> reserved,
      long rbLimit,
      AtomicReference<List<Mempool.Tx>> captured,
      java.util.function.LongUnaryOperator ebRefScriptCap,
      int major) {
    return ProducerWiring.productionForgeBody(
        mempool,
        new AtomicBoolean(),
        () -> new BlockPacker.Limits(rbLimit, 0, 0),
        () -> major,
        null,
        (txId, slot) -> reserved.contains(HexFormat.of().formatHex(txId)),
        captured,
        new AtomicReference<>(ForgeTelemetrySink.DIRECT),
        null,
        ebRefScriptCap,
        null,
        () -> "tip",
        () -> "token",
        0L,
        new ForgeBodyPrebuild.Stats(),
        null);
  }

  private static List<String> ids(List<Mempool.Tx> txs) {
    List<String> ids = new ArrayList<>();
    for (Mempool.Tx tx : txs) {
      ids.add(HexFormat.of().formatHex(tx.transaction().txId()));
    }
    return ids;
  }

  /**
   * (+) The certifying EB is the held set rebased onto the closure, with no RB body: B and Z, even
   * though the RB limit fits a single transaction. The per-tick overflow capture is untouched.
   */
  @Test
  void aCertifyingRbAnnouncesTheHeldSetRebasedOntoTheCertifiedClosure() {
    Fixture f = fixture();
    long oneTx =
        ProducerWiring.packMempoolSnapshotForForge(
                f.mempool().forgeSnapshot().subList(0, 1), BlockPacker.Limits.UNBOUNDED)
            .bodySize();
    AtomicReference<List<Mempool.Tx>> captured = new AtomicReference<>(List.of());
    ProducerWiring.ForgeBody body = forgeBody(f, oneTx, captured);
    assertNotNull(body.certifyingEb(), "the production forge body builds the certifying EB");

    List<Mempool.Tx> eb = body.certifyingEb().overflowOnto(10, f.closure());

    assertEquals(
        List.of(f.b().hex(), f.z().hex()),
        ids(eb),
        "A is applied by the closure, B spends its output, X conflicts with Y, R is reserved");
    assertTrue(captured.get().isEmpty(), "the certifying build never feeds the plain announce");
    assertEquals(5, f.mempool().size(), "an EB share drains nothing");
  }

  /**
   * (-) Control: the plain RB on the same tip packs A into its body and leaves the overflow B, X, Z
   * for its EB; no closure is applied, so A is a body candidate and X has no conflict.
   */
  @Test
  void aPlainRbOnTheSameTipKeepsTheBodyPlusOverflowSplit() {
    Fixture f = fixture();
    long oneTx =
        ProducerWiring.packMempoolSnapshotForForge(
                f.mempool().forgeSnapshot().subList(0, 1), BlockPacker.Limits.UNBOUNDED)
            .bodySize();
    AtomicReference<List<Mempool.Tx>> captured = new AtomicReference<>(List.of());

    List<RawTx> rb = forgeBody(f, oneTx, captured).supplier().apply(10);

    assertEquals(1, rb.size(), "the RB body carries A");
    assertEquals(List.of(f.b().hex(), f.x().hex(), f.z().hex()), ids(captured.get()));
  }

  /** (+) An empty closure leaves the whole unreserved held set to the certifying EB. */
  @Test
  void anEmptyClosureRebasesNothingAway() {
    Fixture f = fixture();
    AtomicReference<List<Mempool.Tx>> captured = new AtomicReference<>(List.of());

    List<Mempool.Tx> eb = forgeBody(f, 1, captured).certifyingEb().overflowOnto(10, List.of());

    assertEquals(List.of(f.a().hex(), f.b().hex(), f.x().hex(), f.z().hex()), ids(eb));
  }

  /** A native all-of script over {@code n} key hashes, as a script_ref {@code [0, script]}. */
  private static byte[] nativeRefScript(int n) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(0);
    w.writeArrayHeader(2).writeUInt(1).writeArrayHeader(n);
    for (int i = 0; i < n; i++) {
      byte[] keyHash = filled(28, 0x30);
      keyHash[27] = (byte) i;
      w.writeArrayHeader(2).writeUInt(0).writeBytes(keyHash);
    }
    return w.toByteArray();
  }

  /**
   * (-) Review item 1: a held child spending an output the certified closure creates resolves that
   * output's reference script against the EB's own cap (key 48). Without the closure in the tally
   * the child read as 0 bytes, so the EB could carry more reference-script bytes than its peers
   * accept. Held: {@code Z} (plain), {@code A} (in the closure, its output carries a ~3.2 kB native
   * reference script), {@code B} (spends A's output).
   *
   * <p>The pack is a coherent Dijkstra pack (ledger and forge at 12): from 11 the tally resolves
   * in-block outputs, so B reads the closure's ~3.2 kB.
   */
  @Test
  void aChildOfTheClosureCountsTheClosuresReferenceScriptAgainstTheEbCap() {
    byte[] inZ = filled(32, 0x31);
    byte[] inA = filled(32, 0x32);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] in : List.of(inZ, inA)) {
      tip.put(
          new Transaction.Input(in, 0),
          new UtxoEntry(1_000, Credential.keyHash(Blake2b.hash224(VKEY)), MultiAsset.EMPTY));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setProtocolMajor(Era.DIJKSTRA.protocolMajorLow());
    Built z = tx(inZ, 1_000);
    Built a = tx(inA, 1_000, nativeRefScript(100));
    Built b = tx(a.id(), 1_000);
    for (Built t : List.of(z, a, b)) {
      Mempool.Result admitted = mempool.admit(t.standalone());
      assertTrue(admitted instanceof Mempool.Accepted, "fixture admits: " + admitted);
    }
    List<Mempool.Tx> closure = List.of(Mempool.Tx.decode(a.standalone()));

    List<Mempool.Tx> underCap =
        forgeBody(
                mempool,
                Set.of(),
                1 << 20,
                new AtomicReference<>(List.of()),
                slot -> 1_000L,
                Era.DIJKSTRA.protocolMajorLow())
            .certifyingEb()
            .overflowOnto(10, closure);
    List<Mempool.Tx> uncapped =
        forgeBody(
                mempool,
                Set.of(),
                1 << 20,
                new AtomicReference<>(List.of()),
                null,
                Era.DIJKSTRA.protocolMajorLow())
            .certifyingEb()
            .overflowOnto(10, closure);

    assertEquals(List.of(z.hex()), ids(underCap), "B reads ~3.2 kB of script: past a 1 kB cap");
    assertEquals(List.of(z.hex(), b.hex()), ids(uncapped), "control: no cap, B rides the EB");
  }

  /**
   * (-) WB-11: a forge-major override never moves the EB tally. The ledger here is Conway (major
   * 10, parent-only tally) while the forge stamps 12: B reads the closure's output as 0 bytes and
   * rides a 1 kB cap it would bust under Dijkstra tally rules. The tally mirrors the ledger the
   * block is judged under, not the header version.
   */
  @Test
  void anOverrideStampNeverMovesTheEbTally() {
    byte[] inZ = filled(32, 0x41);
    byte[] inA = filled(32, 0x42);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] in : List.of(inZ, inA)) {
      tip.put(
          new Transaction.Input(in, 0),
          new UtxoEntry(1_000, Credential.keyHash(Blake2b.hash224(VKEY)), MultiAsset.EMPTY));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setProtocolMajor(10);
    Built z = tx(inZ, 1_000);
    Built a = tx(inA, 1_000, nativeRefScript(100));
    Built b = tx(a.id(), 1_000);
    for (Built t : List.of(z, a, b)) {
      Mempool.Result admitted = mempool.admit(t.standalone());
      assertTrue(admitted instanceof Mempool.Accepted, "fixture admits: " + admitted);
    }
    List<Mempool.Tx> closure = List.of(Mempool.Tx.decode(a.standalone()));

    List<Mempool.Tx> underCap =
        forgeBody(
                mempool,
                Set.of(),
                1 << 20,
                new AtomicReference<>(List.of()),
                slot -> 1_000L,
                Era.DIJKSTRA.protocolMajorLow())
            .certifyingEb()
            .overflowOnto(10, closure);

    assertEquals(
        List.of(z.hex(), b.hex()), ids(underCap), "parent-only tally: B reads 0 and rides");
  }

  /**
   * (-) Review item 7: at a slot whose epoch the ledger has not reached, the certifying EB is empty
   * (as on a plain RB), but the RB-body empty-body counter, flag and "EMPTY body" line are not
   * touched; the tick line of a certifying build is tagged {@code mode=certify+eb}.
   */
  @Test
  void theCertifyingBuildLeavesTheEmptyBodyStateAloneAndTagsItsTickLine() {
    Fixture f = fixture();
    f.mempool().setEpochOfSlot(slot -> slot / 100);
    f.mempool().setLedgerEpochSource(() -> 0L);
    ProducerWiring.CertifyingEb eb =
        forgeBody(f, 1 << 20, new AtomicReference<>(List.of())).certifyingEb();

    @SuppressWarnings("unchecked")
    List<Mempool.Tx>[] atBoundary = new List[1];
    String boundaryOut = stdout(() -> atBoundary[0] = eb.overflowOnto(100, f.closure()));
    assertTrue(atBoundary[0].isEmpty(), "no EB from E-1 verdicts");
    assertEquals(0L, f.mempool().registrationRefusals().boundaryEmptyBodies());
    assertFalse(boundaryOut.contains("EMPTY body"), boundaryOut);

    String inEpochOut = stdout(() -> eb.overflowOnto(10, f.closure()));
    assertTrue(inEpochOut.contains("🌿 forge tick slot=10 "), inEpochOut);
    assertTrue(inEpochOut.contains("mode=certify+eb"), inEpochOut);
  }

  private static String stdout(Runnable action) {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    java.io.PrintStream saved = System.out;
    try {
      System.setOut(new java.io.PrintStream(out, true, java.nio.charset.StandardCharsets.UTF_8));
      action.run();
    } finally {
      System.setOut(saved);
    }
    return out.toString(java.nio.charset.StandardCharsets.UTF_8);
  }
}
