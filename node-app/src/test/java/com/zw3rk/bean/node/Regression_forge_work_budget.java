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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.forge.ForgeBodyPrebuild;
import com.zw3rk.bean.node.forge.ForgePhaseTimers;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Work-count safeguards for the forge fast paths. Nothing here asserts wall-clock time: it counts
 * UTxO lookups and builder invocations, which is what regressed live (the reference-script walks
 * resolved each input four times; the pre-build was silently off). A realistic mempool: a few
 * thousand transactions, 10 % chained onto an earlier mempool transaction, 5 % carrying a reference
 * input with a script, the rest plain.
 *
 * <p>Lookup bound asserted per build, with {@code I(tx)} = inputs + reference inputs of a walked tx
 * and {@code C} = the chained txs (their single input is an in-mempool output):
 *
 * <ul>
 *   <li>RB walk: base lookups {@code <= sum I(tx)} over the RB-walked txs (one per input
 *       occurrence; the former sizeOf-then-add walk did two);
 *   <li>EB walk: base lookups {@code <= C} (parent-only txs hit the memo and look nothing up);
 * </ul>
 */
final class Regression_forge_work_budget {

  private static final int N = 3_000;
  private static final long SLOT = 1_000L;
  private static final int REF_SCRIPT_BYTES = 2_000;
  private static final Pattern RB_LOOKUPS = Pattern.compile(" rbLookups=(\\d+)");
  private static final Pattern EB_LOOKUPS = Pattern.compile(" ebLookups=(\\d+)");
  private static final Pattern RB_TXS = Pattern.compile(" rbWalkTxs=(\\d+)");
  private static final Pattern EB_TXS = Pattern.compile(" ebWalkTxs=(\\d+)");

  /** PlutusV1 reference script, as in {@link Regression_refscript_walk_dedupe}. */
  private static final String SCRIPT_REF = "d8185811" + "82014e" + "4d01000033222220051200120011";

  @AfterEach
  void restoreTimers() {
    ForgePhaseTimers.resetForTest();
  }

  /**
   * A UTxO map that counts every read path ({@code get}, {@code containsKey}, {@code getOrDefault};
   * the overlay and the validators use all three), so no lookup is invisible. The walks read it
   * through {@code get}.
   */
  static final class CountingMap extends HashMap<Transaction.Input, UtxoEntry> {
    long gets;

    @Override
    public UtxoEntry get(Object key) {
      gets++;
      return super.get(key);
    }

    @Override
    public boolean containsKey(Object key) {
      gets++;
      return super.containsKey(key);
    }

    @Override
    public UtxoEntry getOrDefault(Object key, UtxoEntry fallback) {
      gets++;
      return super.getOrDefault(key, fallback);
    }
  }

  /** The mempool fixture: counting parent UTxO, the mempool over it, and its txs in order. */
  static final class Fixture {
    final CountingMap base = new CountingMap();
    final Mempool mempool;
    final List<Mempool.Tx> txs = new ArrayList<>();
    final int chained;
    final int withRefs;

    Fixture() {
      int ch = 0;
      int refs = 0;
      List<byte[]> raw = new ArrayList<>();
      Mempool.Tx prev = null;
      for (int i = 0; i < N; i++) {
        byte[] bytes;
        if (i % 10 == 9) {
          // chained: spends output #0 of the previous mempool tx (its scripted output)
          bytes = tx(prev.transaction().txId(), -1, false, true);
          ch++;
        } else {
          base.put(
              new Transaction.Input(id(i), 0), new UtxoEntry(5_000L, null, MultiAsset.EMPTY, 0));
          int ref = -1;
          if (i % 20 == 3) {
            ref = i;
            base.put(
                new Transaction.Input(refId(i), 0),
                new UtxoEntry(5_000L, null, MultiAsset.EMPTY, REF_SCRIPT_BYTES));
            refs++;
          }
          // the parent of a chained tx carries a script output so the child's size is non-zero
          bytes = tx(id(i), ref, i % 10 == 8, false);
        }
        prev = Mempool.Tx.decode(bytes);
        raw.add(bytes);
      }
      chained = ch;
      withRefs = refs;
      mempool = new Mempool(base, new ProtocolParams(0, 0), -1, 64L << 20);
      for (int i = 0; i < raw.size(); i++) {
        Mempool.Tx t = Mempool.Tx.decode(raw.get(i));
        boolean ok = mempool.add(t);
        assertTrue(ok, "fixture: the mempool admits candidate " + i);
        txs.add(t);
      }
    }
  }

  /** One production body builder over a fixture, plus the tallies a test reads. */
  static final class Rig {
    final Fixture fx = new Fixture();
    final AtomicInteger packingTxChecks = new AtomicInteger();
    final AtomicReference<List<Mempool.Tx>> overflow = new AtomicReference<>(List.of());
    final List<String> phaseLines = new ArrayList<>();
    final ForgeBodyPrebuild.Stats stats = new ForgeBodyPrebuild.Stats();
    final ProducerWiring.ForgeBody body;

    Rig(long prebuildMs) {
      this(prebuildMs, true);
    }

    /** {@code withBench}: wire a poison bench into the body filter, as the live producer does. */
    Rig(long prebuildMs, boolean withBench) {
      long bodyLimit = 150_000L; // roughly a third of the mempool; the rest overflows to the EB
      body =
          ProducerWiring.productionForgeBody(
              fx.mempool,
              new AtomicBoolean(),
              () -> new BlockPacker.Limits(bodyLimit, 0, 0),
              () -> Era.CONWAY.protocolMajorLow(),
              null,
              (txId, slot) -> {
                packingTxChecks.incrementAndGet(); // only the packing computation asks this
                return false;
              },
              overflow,
              new AtomicReference<>(ForgeTelemetrySink.DIRECT),
              // the live producer runs with a poison bench wired (-Dcardano.bean.forge.poisonBench)
              withBench ? new ForgePoisonBench(n -> OptionalLong.of(100_000L), line -> {}) : null,
              slot -> 150_000L, // the EB cap: cuts the EB walk mid-overflow
              null,
              () -> "tipA",
              () -> "token",
              prebuildMs,
              stats);
    }
  }

  // ── (a) the walks' lookup budget ──────────────────────────────────────────────────────────────

  @Test
  void walksLookUpEachInputAtMostOnceAndTheEbWalkOnlyForChainedTxs() {
    runAndAssertWalkBudget(new Rig(0L));
  }

  /**
   * Builds one body on {@code rig} (no pre-build) with the phase timers on and asserts the lookup
   * budget in the class comment. Leaves the timers on; callers restore them.
   */
  static void runAndAssertWalkBudget(Rig rig) {
    ForgePhaseTimers.configureForTest(true, null, null);
    ForgePhaseTimers.tapLinesForTest(rig.phaseLines::add);

    rig.fx.base.gets = 0;
    List<RawTx> body = rig.body.supplier().apply(SLOT);
    long totalGets = rig.fx.base.gets;

    assertTrue(body.size() > 100 && body.size() < N, "fixture: a body and an EB overflow");
    assertTrue(rig.overflow.get().size() > 100, "fixture: the EB share is not trivial");
    assertEquals(1, rig.phaseLines.size(), rig.phaseLines.toString());
    String line = rig.phaseLines.get(0);
    long rbLookups = num(RB_LOOKUPS, line);
    long ebLookups = num(EB_LOOKUPS, line);
    long rbTxs = num(RB_TXS, line);
    long ebTxs = num(EB_TXS, line);

    // The RB walk covers the whole snapshot here (the 1 MiB cap is not reached).
    assertEquals(N, rbTxs, line);
    long rbBound = 0;
    for (Mempool.Tx t : rig.fx.txs) {
      rbBound += t.transaction().inputs().size() + t.transaction().referenceInputs().size();
    }
    assertTrue(rbLookups > 0, "the counter is wired: " + line);
    assertTrue(rbLookups <= rbBound, "RB lookups " + rbLookups + " > one per input " + rbBound);

    // The EB walk re-adds the RB body (ebTxs includes it) and walks the overflow; only chained
    // txs may look anything up, and each has one input.
    assertTrue(ebTxs > 0, line);
    assertTrue(
        ebLookups <= rig.fx.chained,
        "EB lookups " + ebLookups + " > chained txs " + rig.fx.chained + ": " + line);

    System.out.printf(
        "forge work budget: txs=%d chained=%d withRefs=%d rbWalkTxs=%d rbLookups=%d (bound %d)"
            + " ebWalkTxs=%d ebLookups=%d (bound %d) totalBaseGets=%d%n",
        N,
        rig.fx.chained,
        rig.fx.withRefs,
        rbTxs,
        rbLookups,
        rbBound,
        ebTxs,
        ebLookups,
        rig.fx.chained,
        totalGets);
    // Reads outside the two walks come from the pre-sign re-check of each PACKED tx
    // (ForgeRetention.retainForgeable -> requireParentStateRules: LedgerValidator.coinSides and
    // assetMismatch resolve each input through OverlayUtxoMap.get -> base.get). Counted separately
    // and bounded at 3 base reads per packed input; the walks keep their own bounds above. E26 adds
    // one existence probe per distinct spend, reference and collateral input of a packed tx
    // (ForgeRetention.missingInput), so the bound is 4 per packed spend input plus one per
    // reference and collateral input.
    java.util.Set<String> packed = new java.util.HashSet<>();
    for (RawTx r : body) {
      packed.add(HexFormat.of().formatHex(r.body()));
    }
    long packedInputs = 0;
    long packedExtraProbes = 0;
    for (Mempool.Tx t : rig.fx.txs) {
      if (packed.contains(HexFormat.of().formatHex(t.rawBody()))) {
        packedInputs += t.transaction().inputs().size();
        packedExtraProbes +=
            t.transaction().inputs().size() + t.transaction().referenceInputs().size();
        if (t.transaction().collateral() != null) {
          packedExtraProbes += t.transaction().collateral().inputs().size();
        }
      }
    }
    long recheckGets = totalGets - rbLookups - ebLookups;
    System.out.printf(
        "forge work budget: recheck reads=%d for %d packed inputs (bound %d)%n",
        recheckGets, packedInputs, 3 * packedInputs + packedExtraProbes);
    assertTrue(packedInputs > 0, "fixture: some txs are packed");
    assertTrue(
        recheckGets <= 3 * packedInputs + packedExtraProbes,
        "re-check reads "
            + recheckGets
            + " > 3 per packed input plus the E26 probes ("
            + packedInputs
            + ", "
            + packedExtraProbes
            + ")");
  }

  // ── (b) a pre-build hit does no slot-time work ────────────────────────────────────────────────

  @Test
  void aPrebuildHitRunsNoBuilderAndNoLookupAtTheSlot() {
    Rig rig = new Rig(400L);
    assertTrue(rig.body.prebuild().enabled(), "the pre-build is on with a poison bench wired");

    rig.fx.base.gets = 0;
    rig.body.prebuild().prebuildNow(SLOT);
    assertTrue(rig.fx.base.gets > 0, "the counters see the pre-build's work");
    assertTrue(rig.packingTxChecks.get() > 0);

    rig.fx.base.gets = 0;
    int checks = rig.packingTxChecks.get();
    List<RawTx> got = rig.body.supplier().apply(SLOT);

    assertEquals("hit", rig.body.prebuild().lastStatus());
    assertEquals(0L, rig.fx.base.gets, "no UTxO lookup at the slot");
    assertEquals(checks, rig.packingTxChecks.get(), "the packing builder did not run at the slot");
    assertEquals(1L, rig.stats.hits());

    // and it is the body a fresh build gives
    Rig fresh = new Rig(0L);
    List<RawTx> expected = fresh.body.supplier().apply(SLOT);
    assertEquals(expected.size(), got.size());
    for (int i = 0; i < expected.size(); i++) {
      assertArrayEquals(expected.get(i).body(), got.get(i).body(), "tx " + i);
    }
  }

  private static long num(Pattern p, String line) {
    Matcher m = p.matcher(line);
    assertTrue(m.find(), p + " in " + line);
    return Long.parseLong(m.group(1));
  }

  private static byte[] id(int i) {
    return ByteBuffer.allocate(32).putInt(0x11110000).putInt(i).array();
  }

  private static byte[] refId(int i) {
    return ByteBuffer.allocate(32).putInt(0x22220000).putInt(i).array();
  }

  /** Spends {@code in}#0, optionally references ref UTxO {@code refIdx}; one output #0. */
  private static byte[] tx(byte[] in, int refIdx, boolean scriptedOutput, boolean witnessed) {
    // Every output pays an always-true native script (`all []`); a chained tx that spends one
    // carries that script as its witness, so the mempool admits it without a signature.
    byte[] address = new byte[29];
    address[0] = 0x70;
    System.arraycopy(Blake2b.hash224(NATIVE_SCRIPT_PREIMAGE), 0, address, 1, 28);
    CborWriter w =
        new CborWriter()
            .writeMapHeader(refIdx < 0 ? 3 : 4)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(in)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(scriptedOutput ? 3 : 2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(5_000);
    if (scriptedOutput) {
      w.writeUInt(3).writeEncoded(HexFormat.of().parseHex(SCRIPT_REF));
    }
    w.writeUInt(2).writeUInt(0);
    if (refIdx >= 0) {
      w.writeUInt(18)
          .writeArrayHeader(1)
          .writeArrayHeader(2)
          .writeBytes(refId(refIdx))
          .writeUInt(0);
    }
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(w.toByteArray())
        .writeEncoded(witnessed ? NATIVE_WITNESS : new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static final byte[] NATIVE_SCRIPT_PREIMAGE = {0x00, (byte) 0x82, 0x01, (byte) 0x80};

  /** Witness set {1: [[1, []]]}: the native script {@code all []}. */
  private static final byte[] NATIVE_WITNESS = {
    (byte) 0xa1, 0x01, (byte) 0x81, (byte) 0x82, 0x01, (byte) 0x80
  };
}
