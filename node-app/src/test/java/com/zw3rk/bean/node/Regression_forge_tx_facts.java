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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.node.forge.ForgePhaseTimers;
import com.zw3rk.bean.node.forge.ForgeTxFacts;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Plan item 1 (per-transaction forge facts, {@code -Dcardano.bean.forge.txFacts}). The contract is
 * exactness: with the flag on, every selection, order and cap cut of the forge's reference-script
 * walks and every forged body is identical to the flag-off build for the same mempool and parent
 * state. These tests check that over randomized mempools (chained and unchained transactions,
 * reference scripts, unresolvable inputs, invalid transactions with a collateral return, protocol
 * majors 10 and 12, caps that cut mid-list), that a fact is not read once the availability it
 * rested on can have changed, that "unavailable" is never remembered as 0, and that the cache
 * really removes the lookups.
 */
final class Regression_forge_tx_facts {

  private static final long SLOT = 1_000L;
  private static final int BASE_ENTRIES = 40;
  private static final String SCRIPT_REF = "d8185811" + "82014e" + "4d01000033222220051200120011";

  /** Script sizes by scenario weight: none, light (whole lists fit) and heavy (caps bite). */
  private static final int[][] SCRIPT_SIZES = {
    {0}, {0, 0, 700, 3_000, 12_000}, {0, 0, 0, 700, 12_000, 150_000, 400_000}
  };

  private static final int[] MAJORS = {10, 12, 10};

  @AfterEach
  void restore() {
    System.clearProperty(ForgeTxFacts.PROPERTY);
    ForgePhaseTimers.resetForTest();
  }

  // ── randomized exactness of the two reference-script walks ───────────────────────────────────

  @Test
  void randomizedReferenceScriptWalksMatchWithAndWithoutFacts() {
    int cut = 0;
    int whole = 0;
    int ebCut = 0;
    int withReferenceInputs = 0;
    for (long seed = 1; seed <= 300; seed++) {
      Scenario sc = Scenario.generate(seed);
      Random r = new Random(seed * 31);
      for (int major : MAJORS) {
        ProtocolParams pp = new ProtocolParams(0, 0);
        if (major >= 12) {
          // a governed, smaller block cap so the RB walk cuts mid-list under Dijkstra as well
          pp = pp.withRefScriptCaps(1L << 30, 100_000L + r.nextInt(1_500_000));
        }
        Mempool.ForgeValidationState state =
            new Mempool.ForgeValidationState(sc.base, pp, null, false, null, false, -1);
        long gen = 7L;
        ProducerWiring.RefScriptFacts facts = new ProducerWiring.RefScriptFacts(sc.base, gen);

        List<Mempool.Tx> off =
            ProducerWiring.retainWithinRefScriptBudget(
                sc.txs, major, state, SLOT, null, new HashMap<>(), null);
        List<Mempool.Tx> cold =
            ProducerWiring.retainWithinRefScriptBudget(
                sc.txs, major, state, SLOT, null, new HashMap<>(), facts);
        List<Mempool.Tx> warm =
            ProducerWiring.retainWithinRefScriptBudget(
                sc.txs, major, state, SLOT, null, new HashMap<>(), facts);
        assertSameTxs(off, cold, "RB cold seed=" + seed + " major=" + major);
        assertSameTxs(off, warm, "RB warm seed=" + seed + " major=" + major);
        if (off.size() < sc.txs.size()) {
          cut++;
        } else {
          whole++;
        }

        // The EB walk over the rest, under a cap that cuts mid-overflow.
        List<Mempool.Tx> overflow = sc.txs.subList(off.size(), sc.txs.size());
        long ebCap = 1_000L + r.nextInt(900_000);
        List<Mempool.Tx> ebOff =
            ProducerWiring.retainWithinEbRefScriptBudget(
                overflow, off, major, state, ebCap, SLOT, null, new HashMap<>(), null);
        List<Mempool.Tx> ebCold =
            ProducerWiring.retainWithinEbRefScriptBudget(
                overflow, off, major, state, ebCap, SLOT, null, new HashMap<>(), facts);
        List<Mempool.Tx> ebWarm =
            ProducerWiring.retainWithinEbRefScriptBudget(
                overflow, off, major, state, ebCap, SLOT, null, new HashMap<>(), facts);
        assertSameTxs(ebOff, ebCold, "EB cold seed=" + seed + " major=" + major);
        assertSameTxs(ebOff, ebWarm, "EB warm seed=" + seed + " major=" + major);
        if (ebOff.size() < overflow.size()) {
          ebCut++;
        }
        // The invariant itself: a fact exists only for a transaction whose every input is in the
        // parent, and then it is the parent-only measure. Nothing "unavailable" is ever recorded.
        for (Mempool.Tx t : sc.txs) {
          withReferenceInputs += t.transaction().referenceInputs().isEmpty() ? 0 : 1;
          long fact = t.forgeFacts().parentOnlyRefScriptSize(sc.base, gen);
          if (fact >= 0) {
            assertTrue(sc.parentOnly(t), "seed " + seed + ": a fact for a tx with a missing input");
            assertEquals(
                new LedgerValidator.BlockRefScriptTally(10, sc.base::get).sizeOf(t.transaction()),
                fact,
                "seed " + seed + ": the recorded measure");
          }
        }
      }
    }
    // the generator must exercise both sides of every cap, or the equivalence proves nothing
    assertTrue(cut > 50, "RB walk cut mid-list in only " + cut + " runs");
    assertTrue(whole > 50, "RB walk kept everything in only " + whole + " runs");
    assertTrue(ebCut > 50, "EB walk cut mid-overflow in only " + ebCut + " runs");
    assertTrue(
        withReferenceInputs > 5_000,
        "the generator emitted reference inputs on only " + withReferenceInputs + " tx walks");
  }

  @Test
  void warmFactsRemoveTheLookupsOfParentOnlyTransactions() {
    Scenario sc = Scenario.generate(98);
    Mempool.ForgeValidationState state =
        new Mempool.ForgeValidationState(
            sc.base,
            new ProtocolParams(0, 0).withRefScriptCaps(1L << 30, 1L << 40),
            null,
            false,
            null,
            false,
            -1);
    ProducerWiring.RefScriptFacts facts = new ProducerWiring.RefScriptFacts(sc.base, 1L);

    sc.base.gets = 0;
    ProducerWiring.retainWithinRefScriptBudget(
        sc.txs, 12, state, SLOT, null, new HashMap<>(), null);
    long off = sc.base.gets;
    sc.base.gets = 0;
    ProducerWiring.retainWithinRefScriptBudget(
        sc.txs, 12, state, SLOT, null, new HashMap<>(), facts);
    long cold = sc.base.gets;
    sc.base.gets = 0;
    ProducerWiring.retainWithinRefScriptBudget(
        sc.txs, 12, state, SLOT, null, new HashMap<>(), facts);
    long warm = sc.base.gets;

    assertEquals(off, cold, "the first walk with facts looks up exactly what the old walk does");
    assertTrue(off > 30, "fixture: the walk does lookups: " + off);
    // Only transactions with an input outside the parent (chained, unresolvable) look anything up
    // again; for every other the fact answers. A lookup that returned nothing is still a lookup.
    long parentOnly = sc.txs.stream().filter(t -> sc.parentOnly(t)).count();
    assertTrue(parentOnly > 10, "fixture: parent-only transactions exist: " + parentOnly);
    assertTrue(
        warm < off - parentOnly,
        "warm walk made " + warm + " lookups; the old walk " + off + "; parent-only " + parentOnly);
  }

  // ── "unavailable" is never remembered ─────────────────────────────────────────────────────────

  @Test
  void anUnresolvedInputIsNeverCachedAsZeroAndResolvesWhenItAppears() {
    CountingBase base = new CountingBase();
    Transaction.Input held = new Transaction.Input(filled(32, 0x01), 0);
    Transaction.Input later = new Transaction.Input(filled(32, 0x02), 0);
    base.put(held, new UtxoEntry(5_000L, null, MultiAsset.EMPTY, 1_000));
    Mempool.Tx tx =
        decode(buildTx(List.of(held, later), List.of(), List.of(), false, false, true, 1));
    Mempool.ForgeValidationState state =
        new Mempool.ForgeValidationState(
            base, new ProtocolParams(0, 0), null, false, null, false, -1);
    ProducerWiring.RefScriptFacts facts = new ProducerWiring.RefScriptFacts(base, 1L);

    // 'later' is not in the parent (it is the output of a not-yet-confirmed parent): the measure
    // counts only 'held', and must not be remembered as the transaction's measure.
    LedgerValidator.BlockRefScriptTally t0 = new LedgerValidator.BlockRefScriptTally(12, base::get);
    assertEquals(1_000L, t0.sizeOf(tx.transaction(), new HashMap<>(), tx.forgeFacts(), base, 1L));
    assertEquals(-1L, tx.forgeFacts().parentOnlyRefScriptSize(base, 1L), "nothing was recorded");

    // The parent now confirms: the next walk sees both inputs, like a fresh walk.
    base.put(later, new UtxoEntry(5_000L, null, MultiAsset.EMPTY, 20_000));
    List<Mempool.Tx> one = List.of(tx);
    long expected = new LedgerValidator.BlockRefScriptTally(12, base::get).sizeOf(tx.transaction());
    assertEquals(21_000L, expected);
    LedgerValidator.BlockRefScriptTally t1 = new LedgerValidator.BlockRefScriptTally(12, base::get);
    assertEquals(expected, t1.sizeOf(tx.transaction(), new HashMap<>(), tx.forgeFacts(), base, 1L));
    assertEquals(expected, tx.forgeFacts().parentOnlyRefScriptSize(base, 1L));
    assertSameTxs(
        ProducerWiring.retainWithinRefScriptBudget(
            one, 12, state, SLOT, null, new HashMap<>(), null),
        ProducerWiring.retainWithinRefScriptBudget(
            one, 12, state, SLOT, null, new HashMap<>(), facts),
        "single");
  }

  // ── invalidation: availability can change ─────────────────────────────────────────────────────

  @Test
  void aFactIsIgnoredForAnotherBaseOrGeneration() {
    CountingBase base = new CountingBase();
    Transaction.Input in = new Transaction.Input(filled(32, 0x03), 0);
    base.put(in, new UtxoEntry(5_000L, null, MultiAsset.EMPTY, 9_000));
    Mempool.Tx tx = decode(buildTx(List.of(in), List.of(), List.of(), false, false, true, 1));
    LedgerValidator.BlockRefScriptTally t = new LedgerValidator.BlockRefScriptTally(12, base::get);
    assertEquals(9_000L, t.sizeOf(tx.transaction(), new HashMap<>(), tx.forgeFacts(), base, 5L));

    // The output is gone from the parent: a different generation or base must re-measure (0), not
    // answer 9_000 from the fact.
    base.remove(in);
    assertEquals(
        0L,
        new LedgerValidator.BlockRefScriptTally(12, base::get)
            .sizeOf(tx.transaction(), new HashMap<>(), tx.forgeFacts(), base, 6L));
    CountingBase other = new CountingBase();
    assertEquals(
        0L,
        new LedgerValidator.BlockRefScriptTally(12, other::get)
            .sizeOf(tx.transaction(), new HashMap<>(), tx.forgeFacts(), other, 6L));
  }

  /**
   * The mempool side of the proof: a referenced output becomes unavailable between admission and
   * the forge. A rollback (the reconciled point withdrawn, a reorg in flight) moves the facts
   * generation, so the build re-measures and matches the flag-off build; a forward reconcile drops
   * the transaction that lost its input.
   */
  @Test
  void aReferencedOutputThatBecomesUnavailableIsNotReadFromACachedMeasure() {
    for (int variant = 0; variant < 3; variant++) {
      CountingBase base = new CountingBase();
      List<Transaction.Input> ins = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        Transaction.Input in = new Transaction.Input(filled(32, 0x40 + i), 0);
        ins.add(in);
        base.put(in, UtxoEntry.ofCoin(5_000));
      }
      Transaction.Input script = new Transaction.Input(filled(32, 0x70), 0);
      base.put(script, new UtxoEntry(5_000L, null, MultiAsset.EMPTY, 30_000));
      Mempool mempool = new Mempool(base, new ProtocolParams(0, 0), -1, 1 << 20);
      for (int i = 0; i < 8; i++) {
        byte[] raw =
            buildTx(List.of(ins.get(i)), List.of(script), List.of(), false, false, true, i);
        assertTrue(mempool.add(decode(raw)), "fixture: admitted " + i);
      }
      List<Mempool.Tx> held = mempool.forgeSnapshot();
      assertEquals(8, held.size());
      Mempool.ForgeValidationState state = mempool.forgeValidationState(SLOT);
      assertTrue(state != null, "fixture: the mempool is armed");

      // Stamp facts under the generation in force.
      long gen0 = mempool.forgeFactsGeneration();
      ProducerWiring.RefScriptFacts at0 = new ProducerWiring.RefScriptFacts(base, gen0);
      ProducerWiring.retainWithinRefScriptBudget(held, 12, state, SLOT, null, new HashMap<>(), at0);
      for (Mempool.Tx t : held) {
        assertEquals(30_000L, t.forgeFacts().parentOnlyRefScriptSize(base, gen0));
      }

      // The reference script's output is consumed behind the mempool's back, and a rollback event
      // follows (the reconciled point is withdrawn / a reorg is in flight / drained re-admit).
      base.remove(script);
      switch (variant) {
        case 0 -> mempool.publishRevalidatedAt(null);
        case 1 -> mempool.publishReorgInFlight(true);
        default -> mempool.reAdmitDrainedAbove(0L);
      }
      long gen1 = mempool.forgeFactsGeneration();
      assertTrue(gen1 != gen0, "variant " + variant + ": the generation moved");

      ProducerWiring.RefScriptFacts at1 = new ProducerWiring.RefScriptFacts(base, gen1);
      List<Mempool.Tx> off =
          ProducerWiring.retainWithinRefScriptBudget(
              held, 12, state, SLOT, null, new HashMap<>(), null);
      // a tight cap: with the stale 30_000 per tx the cut would land after 3 txs; fresh it is none
      ProtocolParams tight = new ProtocolParams(0, 0).withRefScriptCaps(1L << 30, 100_000L);
      Mempool.ForgeValidationState tightState = state.under(tight, 12);
      List<Mempool.Tx> offTight =
          ProducerWiring.retainWithinRefScriptBudget(
              held, 12, tightState, SLOT, null, new HashMap<>(), null);
      List<Mempool.Tx> onTight =
          ProducerWiring.retainWithinRefScriptBudget(
              held, 12, tightState, SLOT, null, new HashMap<>(), at1);
      assertEquals(8, offTight.size(), "the script is gone: nothing counts against the cap");
      assertSameTxs(offTight, onTight, "variant " + variant);
      assertSameTxs(
          off,
          ProducerWiring.retainWithinRefScriptBudget(
              held, 12, state, SLOT, null, new HashMap<>(), at1),
          "variant " + variant + " (default cap)");
    }
  }

  @Test
  void aForwardReconcileDropsTheTransactionThatLostAnInputAndKeepsTheRestsFacts() {
    CountingBase base = new CountingBase();
    Transaction.Input a = new Transaction.Input(filled(32, 0x51), 0);
    Transaction.Input b = new Transaction.Input(filled(32, 0x52), 0);
    Transaction.Input script = new Transaction.Input(filled(32, 0x71), 0);
    base.put(a, UtxoEntry.ofCoin(5_000));
    base.put(b, UtxoEntry.ofCoin(5_000));
    base.put(script, new UtxoEntry(5_000L, null, MultiAsset.EMPTY, 30_000));
    Mempool mempool = new Mempool(base, new ProtocolParams(0, 0), -1, 1 << 20);
    assertTrue(
        mempool.add(
            decode(buildTx(List.of(a), List.of(script), List.of(), false, false, true, 1))));
    assertTrue(
        mempool.add(
            decode(buildTx(List.of(b), List.of(script), List.of(), false, false, true, 2))));
    List<Mempool.Tx> held = mempool.forgeSnapshot();
    Mempool.ForgeValidationState state = mempool.forgeValidationState(SLOT);
    long gen = mempool.forgeFactsGeneration();
    ProducerWiring.retainWithinRefScriptBudget(
        held, 12, state, SLOT, null, new HashMap<>(), new ProducerWiring.RefScriptFacts(base, gen));

    base.remove(a); // a block spent a's input
    mempool.revalidate(); // the forward reconcile
    List<Mempool.Tx> after = mempool.forgeSnapshot();
    assertEquals(1, after.size(), "the transaction that lost its input is gone");
    assertSame(held.get(1), after.get(0), "the survivor is the very value that carries the fact");
    assertEquals(gen, mempool.forgeFactsGeneration(), "forward adoption keeps the facts valid");
    assertEquals(30_000L, after.get(0).forgeFacts().parentOnlyRefScriptSize(base, gen));
  }

  @Test
  void aForwardReconcileDropsTheTransactionThatLostAReferenceInput() {
    CountingBase base = new CountingBase();
    Transaction.Input a = new Transaction.Input(filled(32, 0x53), 0);
    Transaction.Input b = new Transaction.Input(filled(32, 0x54), 0);
    Transaction.Input scriptA = new Transaction.Input(filled(32, 0x72), 0);
    Transaction.Input scriptB = new Transaction.Input(filled(32, 0x73), 0);
    base.put(a, UtxoEntry.ofCoin(5_000));
    base.put(b, UtxoEntry.ofCoin(5_000));
    base.put(scriptA, new UtxoEntry(5_000L, null, MultiAsset.EMPTY, 30_000));
    base.put(scriptB, new UtxoEntry(5_000L, null, MultiAsset.EMPTY, 40_000));
    Mempool mempool = new Mempool(base, new ProtocolParams(0, 0), -1, 1 << 20);
    assertTrue(
        mempool.add(
            decode(buildTx(List.of(a), List.of(scriptA), List.of(), false, false, true, 1))));
    assertTrue(
        mempool.add(
            decode(buildTx(List.of(b), List.of(scriptB), List.of(), false, false, true, 2))));
    List<Mempool.Tx> held = mempool.forgeSnapshot();
    Mempool.ForgeValidationState state = mempool.forgeValidationState(SLOT);
    long gen = mempool.forgeFactsGeneration();
    ProducerWiring.retainWithinRefScriptBudget(
        held, 12, state, SLOT, null, new HashMap<>(), new ProducerWiring.RefScriptFacts(base, gen));
    assertEquals(30_000L, held.get(0).forgeFacts().parentOnlyRefScriptSize(base, gen));

    base.remove(scriptA); // a block spent the script output the first transaction only references
    mempool.revalidate(); // the forward reconcile
    List<Mempool.Tx> after = mempool.forgeSnapshot();
    assertEquals(1, after.size(), "the transaction that lost its reference input is gone");
    assertSame(held.get(1), after.get(0), "the survivor is the very value that carries the fact");
    assertEquals(gen, mempool.forgeFactsGeneration(), "forward adoption keeps the facts valid");
    assertEquals(40_000L, after.get(0).forgeFacts().parentOnlyRefScriptSize(base, gen));
  }

  /**
   * The window the generation cannot see: a block consumed a referenced script output and the
   * mempool has not reconciled yet (no generation bump). The recorded measure is then stale, but
   * stale only upward (the output counted 30_000, it now counts 0), so a tight cap can only cut
   * earlier. The body that comes out stays within the cap by the block rule's own tally.
   */
  @Test
  void theUnreconciledWindowNeverOvershootsTheCapAndNeverPacksTheTxThatLostItsReference() {
    long cap = 100_000L;
    ProtocolParams pp = new ProtocolParams(0, 0).withRefScriptCaps(1L << 30, cap);
    CountingBase base = new CountingBase();
    Transaction.Input script1 = new Transaction.Input(filled(32, 0x74), 0);
    Transaction.Input script2 = new Transaction.Input(filled(32, 0x75), 0);
    base.put(script1, new UtxoEntry(5_000L, null, MultiAsset.EMPTY, 30_000));
    base.put(script2, new UtxoEntry(5_000L, null, MultiAsset.EMPTY, 30_000));
    Mempool mempool = new Mempool(base, pp, -1, 1 << 20);
    for (int i = 0; i < 6; i++) {
      Transaction.Input in = new Transaction.Input(filled(32, 0x80 + i), 0);
      base.put(in, UtxoEntry.ofCoin(5_000));
      // transaction 1 is the one that references script2; every other references script1
      Transaction.Input ref = i == 1 ? script2 : script1;
      Mempool.Tx tx = decode(buildTx(List.of(in), List.of(ref), List.of(), false, false, true, i));
      assertTrue(mempool.add(tx), "fixture: admitted " + i);
    }
    List<Mempool.Tx> admitted = new ArrayList<>(mempool.forgeSnapshot());
    assertEquals(6, admitted.size());
    Mempool.Tx lost = admitted.get(1);

    System.setProperty(ForgeTxFacts.PROPERTY, "true");
    java.util.function.LongFunction<List<RawTx>> supplier =
        ProducerWiring.productionForgeBodySupplier(
            mempool,
            new java.util.concurrent.atomic.AtomicBoolean(),
            () -> new com.zw3rk.bean.consensus.BlockPacker.Limits(1 << 20, 0, 0),
            () -> com.zw3rk.bean.network.protocols.era.Era.DIJKSTRA.protocolMajorLow(),
            null,
            null,
            new java.util.concurrent.atomic.AtomicReference<>(List.of()),
            new java.util.concurrent.atomic.AtomicReference<>(
                com.zw3rk.bean.consensus.ForgeTelemetrySink.DIRECT));
    supplier.apply(SLOT); // stamps a fact on the walked transactions (cold build)
    long gen = mempool.forgeFactsGeneration();
    assertEquals(30_000L, lost.forgeFacts().parentOnlyRefScriptSize(base, gen), "stamped");

    base.remove(script2); // consumed behind the mempool's back; NO reconcile, NO generation bump
    assertEquals(gen, mempool.forgeFactsGeneration());
    List<Mempool.Tx> on = packedOf(supplier.apply(SLOT), admitted);
    System.setProperty(ForgeTxFacts.PROPERTY, "false");
    List<Mempool.Tx> off = packedOf(supplier.apply(SLOT), admitted);

    assertTrue(!on.isEmpty(), "fixture: something is packed");
    // Both bodies stay within the block rule's cap, measured against the live base as it is now.
    for (List<Mempool.Tx> body : List.of(on, off)) {
      LedgerValidator.BlockRefScriptTally tally =
          new LedgerValidator.BlockRefScriptTally(12, base::get);
      for (Mempool.Tx t : body) {
        tally.add(t.transaction(), t.valid());
      }
      assertTrue(
          tally.total() <= cap, "block rule's ref-script total " + tally.total() + " > cap " + cap);
    }
    // The stale measure only ever cuts earlier: the facts build packs nothing the old build would
    // not have packed.
    assertTrue(off.containsAll(on), "the facts build packed a tx the old build did not");
    // E26: the pre-sign re-check resolves reference inputs against the parent's base, so the tx
    // that lost its reference input is out of the body, with and without the facts, and every
    // reference input of every packed tx resolves (the body is valid for BadInputsUTxO).
    assertTrue(!off.contains(lost), "E26: the tx that lost its reference input is not packed");
    assertTrue(!on.contains(lost), "E26: nor with the facts");
    for (List<Mempool.Tx> body : List.of(on, off)) {
      for (Mempool.Tx t : body) {
        for (Transaction.Input ref : t.transaction().referenceInputs()) {
          assertTrue(base.containsKey(ref), "a packed tx references a missing input");
        }
      }
    }
  }

  /**
   * E26, in-block chaining: a reference input is resolved against the UTxO <em>before</em> the
   * transaction (cardano-ledger a8202cd7f3, Babbage/Rules/Utxo.hs:388-390), so a transaction that
   * references an output an earlier transaction of the same body spends is a BadInputsUTxO block.
   * The reverse order (read first, spend after) is valid, and so is spending your own reference
   * input (the disjointness rule covers protocol 9 and 10 only).
   */
  @Test
  void aReferenceInputSpentEarlierInTheSameBodyIsDroppedButReadThenSpendIsKept() {
    CountingBase base = new CountingBase();
    Transaction.Input shared = new Transaction.Input(filled(32, 0x91), 0);
    Transaction.Input inB = new Transaction.Input(filled(32, 0x93), 0);
    base.put(shared, UtxoEntry.ofCoin(5_000));
    base.put(inB, UtxoEntry.ofCoin(5_000));
    Mempool mempool = new Mempool(base, new ProtocolParams(0, 0), -1, 1 << 20);
    Mempool.Tx reader =
        decode(buildTx(List.of(inB), List.of(shared), List.of(), false, false, true, 1));
    Mempool.Tx spender =
        decode(buildTx(List.of(shared), List.of(), List.of(), false, false, true, 2));
    assertTrue(mempool.add(reader), "fixture: reader admitted");
    assertTrue(mempool.add(spender), "fixture: spender admitted after the reader");
    List<Mempool.Tx> held = mempool.forgeSnapshot();
    Mempool.ForgeValidationState state = mempool.forgeValidationState(SLOT);

    List<Mempool.Tx> spendFirst =
        Mempool.retainForgeable(held, List.of(spender, reader), null, state);
    assertEquals(
        List.of(spender), spendFirst, "the reader of an output spent earlier in the body is out");
    List<Mempool.Tx> readFirst =
        Mempool.retainForgeable(held, List.of(reader, spender), null, state);
    assertEquals(List.of(reader, spender), readFirst, "read-then-spend is a valid order");

    Mempool.Tx selfRef =
        decode(buildTx(List.of(shared), List.of(shared), List.of(), false, false, true, 3));
    assertEquals(
        List.of(selfRef),
        Mempool.retainForgeable(List.of(selfRef), List.of(selfRef), null, state),
        "a tx may spend its own reference input (protocol >= 11)");
  }

  private static List<Mempool.Tx> packedOf(List<RawTx> body, List<Mempool.Tx> held) {
    List<Mempool.Tx> packed = new ArrayList<>();
    for (RawTx raw : body) {
      for (Mempool.Tx t : held) {
        if (Arrays.equals(t.rawBody(), raw.body())) {
          packed.add(t);
        }
      }
    }
    assertEquals(body.size(), packed.size(), "every packed tx is a held one");
    return packed;
  }

  // ── whole-body equivalence on the production builder ─────────────────────────────────────────

  @Test
  void forgedBodiesAndOverflowAreIdenticalWithAndWithoutFactsAndTheWorkBoundsHold() {
    Regression_forge_work_budget.Rig rig = new Regression_forge_work_budget.Rig(0L);
    ForgePhaseTimers.configureForTest(true, null, null);
    List<String> lines = new ArrayList<>();
    ForgePhaseTimers.tapLinesForTest(lines::add);

    System.setProperty(ForgeTxFacts.PROPERTY, "false");
    List<RawTx> off = rig.body.supplier().apply(SLOT);
    List<Mempool.Tx> offOverflow = rig.overflow.get();
    long offRb = lookups(lines, "rbLookups");
    long offEb = lookups(lines, "ebLookups");

    System.setProperty(ForgeTxFacts.PROPERTY, "true");
    lines.clear();
    List<RawTx> cold = rig.body.supplier().apply(SLOT);
    List<Mempool.Tx> coldOverflow = rig.overflow.get();
    long coldRb = lookups(lines, "rbLookups");
    lines.clear();
    List<RawTx> warm = rig.body.supplier().apply(SLOT);
    List<Mempool.Tx> warmOverflow = rig.overflow.get();
    long warmRb = lookups(lines, "rbLookups");
    long warmEb = lookups(lines, "ebLookups");

    assertSameBodies(off, cold, "cold");
    assertSameBodies(off, warm, "warm");
    assertSameTxs(offOverflow, coldOverflow, "overflow cold");
    assertSameTxs(offOverflow, warmOverflow, "overflow warm");
    assertTrue(off.size() > 100 && offOverflow.size() > 100, "fixture: a body and an EB share");

    // The old bounds are upper bounds and still hold; the warm build is far below them.
    assertEquals(offRb, coldRb, "the first build with facts does the old walk's lookups");
    assertTrue(
        warmRb <= rig.fx.chained,
        "warm RB lookups " + warmRb + " > chained " + rig.fx.chained + " (old walk " + offRb + ")");
    assertTrue(warmEb <= offEb, "warm EB lookups " + warmEb + " <= old " + offEb);
    assertTrue(offRb - warmRb > 2_000, "far fewer lookups: " + offRb + " -> " + warmRb);
    System.out.printf(
        "txFacts: rb lookups off=%d cold=%d warm=%d; eb lookups off=%d warm=%d%n",
        offRb, coldRb, warmRb, offEb, warmEb);
  }

  @Test
  void theExistingWalkBudgetHoldsWithFactsOn() {
    System.setProperty(ForgeTxFacts.PROPERTY, "true");
    Regression_forge_work_budget.runAndAssertWalkBudget(new Regression_forge_work_budget.Rig(0L));
  }

  @Test
  void theFlagIsOnByDefaultAndFalseRestoresTheOldPath() {
    System.clearProperty(ForgeTxFacts.PROPERTY);
    assertEquals(true, ForgeTxFacts.enabled());
    assertEquals("on(default)", ForgeTxFacts.describe(true));
    assertEquals("off(no mempool)", ForgeTxFacts.describe(false));
    System.setProperty(ForgeTxFacts.PROPERTY, "true");
    assertEquals(true, ForgeTxFacts.enabled());
    assertEquals("on(explicit)", ForgeTxFacts.describe(true));
    System.setProperty(ForgeTxFacts.PROPERTY, "false");
    assertEquals(false, ForgeTxFacts.enabled());
    assertEquals("off(txFacts=false)", ForgeTxFacts.describe(true));
    System.setProperty(ForgeTxFacts.PROPERTY, " FALSE ");
    assertEquals(false, ForgeTxFacts.enabled());
    // Strict parse (F6): anything but true/false is the default, never a silent "on" by accident
    // of spelling and never a silent "off" either.
    for (String other : new String[] {"0", "off", "no", "1", ""}) {
      System.setProperty(ForgeTxFacts.PROPERTY, other);
      assertEquals(true, ForgeTxFacts.enabled(), other);
      assertEquals("on(default)", ForgeTxFacts.describe(true), other);
    }
  }

  // ── helpers ───────────────────────────────────────────────────────────────────────────────────

  private static long lookups(List<String> lines, String field) {
    assertEquals(1, lines.size(), lines.toString());
    Matcher m = Pattern.compile(" " + field + "=(\\d+)").matcher(lines.get(0));
    assertTrue(m.find(), field + " in " + lines.get(0));
    return Long.parseLong(m.group(1));
  }

  static void assertSameTxs(List<Mempool.Tx> expected, List<Mempool.Tx> actual, String ctx) {
    assertEquals(expected.size(), actual.size(), ctx + ": size");
    for (int i = 0; i < expected.size(); i++) {
      assertSame(expected.get(i), actual.get(i), ctx + ": tx " + i);
    }
  }

  private static void assertSameBodies(List<RawTx> expected, List<RawTx> actual, String ctx) {
    assertEquals(expected.size(), actual.size(), ctx + ": size");
    for (int i = 0; i < expected.size(); i++) {
      assertArrayEquals(expected.get(i).body(), actual.get(i).body(), ctx + ": body " + i);
      assertArrayEquals(
          expected.get(i).witnessSet(), actual.get(i).witnessSet(), ctx + ": witnesses " + i);
      assertArrayEquals(
          expected.get(i).auxiliaryData(), actual.get(i).auxiliaryData(), ctx + ": aux " + i);
      assertEquals(expected.get(i).valid(), actual.get(i).valid(), ctx + ": valid " + i);
    }
  }

  /** A UTxO map that counts {@code get}: the walks read the parent only through it. */
  static final class CountingBase extends HashMap<Transaction.Input, UtxoEntry> {
    long gets;

    @Override
    public UtxoEntry get(Object key) {
      gets++;
      return super.get(key);
    }
  }

  /** A randomized walk input: a parent UTxO and the candidate list in mempool order. */
  static final class Scenario {
    final CountingBase base = new CountingBase();
    final List<Mempool.Tx> txs = new ArrayList<>();

    /** Whether every distinct input and reference input of {@code t} is in the parent. */
    boolean parentOnly(Mempool.Tx t) {
      for (Transaction.Input in : t.transaction().inputs()) {
        if (!base.containsKey(in)) {
          return false;
        }
      }
      for (Transaction.Input in : t.transaction().referenceInputs()) {
        if (!base.containsKey(in)) {
          return false;
        }
      }
      return true;
    }

    static Scenario generate(long seed) {
      Random r = new Random(seed);
      Scenario sc = new Scenario();
      List<Transaction.Input> pool = new ArrayList<>();
      for (int i = 0; i < BASE_ENTRIES; i++) {
        Transaction.Input in = new Transaction.Input(filled(32, i + 1), 0);
        pool.add(in);
        int[] sizes = SCRIPT_SIZES[(int) (seed % SCRIPT_SIZES.length)];
        sc.base.put(
            in, new UtxoEntry(5_000L, null, MultiAsset.EMPTY, sizes[r.nextInt(sizes.length)]));
      }
      List<Transaction.Input> produced = new ArrayList<>();
      int n = 25 + r.nextInt(25);
      for (int i = 0; i < n; i++) {
        List<Transaction.Input> ins = new ArrayList<>();
        int nIn = 1 + r.nextInt(2);
        for (int k = 0; k < nIn; k++) {
          int roll = r.nextInt(100);
          Transaction.Input pick =
              roll < 60 || (roll < 85 && produced.isEmpty())
                  ? pool.get(r.nextInt(pool.size()))
                  : roll < 85
                      ? produced.get(r.nextInt(produced.size()))
                      : new Transaction.Input(filled(32, 0xE0 + r.nextInt(8)), r.nextInt(2));
          if (!ins.contains(pick)) {
            ins.add(pick);
          }
        }
        List<Transaction.Input> refs = new ArrayList<>();
        int nRef = r.nextInt(3);
        for (int k = 0; k < nRef; k++) {
          int roll = r.nextInt(10);
          Transaction.Input pick =
              roll < 5 || produced.isEmpty()
                  ? pool.get(r.nextInt(pool.size()))
                  : roll < 8 ? produced.get(r.nextInt(produced.size())) : ins.get(0);
          if (!refs.contains(pick)) {
            refs.add(pick);
          }
        }
        boolean invalid = r.nextInt(5) == 0;
        List<Transaction.Input> collateral =
            invalid || r.nextInt(8) == 0 ? List.of(pool.get(r.nextInt(pool.size()))) : List.of();
        boolean collateralReturn = !collateral.isEmpty() && r.nextInt(3) != 0;
        boolean scripted = r.nextInt(5) < 2;
        Mempool.Tx tx =
            decode(buildTx(ins, refs, collateral, collateralReturn, scripted, !invalid, i + 1));
        sc.txs.add(tx);
        byte[] id = tx.transaction().txId();
        if (tx.valid()) {
          for (int k = 0; k < tx.transaction().outputs().size(); k++) {
            produced.add(new Transaction.Input(id, k));
          }
        } else if (tx.transaction().collateral().returnOutput() != null) {
          produced.add(new Transaction.Input(id, tx.transaction().outputs().size()));
        }
      }
      return sc;
    }
  }

  private static Mempool.Tx decode(byte[] raw) {
    return Mempool.Tx.decode(raw);
  }

  /**
   * A standalone transaction: {@code ins} spent, {@code refs} read, optional {@code collateral}
   * inputs with an optional collateral return, one output (scripted or not) plus a second plain
   * one, fee {@code fee} so each id is unique, and the given {@code valid} flag.
   */
  static byte[] buildTx(
      List<Transaction.Input> ins,
      List<Transaction.Input> refs,
      List<Transaction.Input> collateral,
      boolean collateralReturn,
      boolean scripted,
      boolean valid,
      long fee) {
    byte[] address = new byte[29];
    address[0] = 0x60;
    int keys =
        3 + (collateral.isEmpty() ? 0 : 1) + (collateralReturn ? 1 : 0) + (refs.isEmpty() ? 0 : 1);
    CborWriter w = new CborWriter().writeMapHeader(keys);
    w.writeUInt(0).writeArrayHeader(ins.size());
    for (Transaction.Input in : ins) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    // 4_000 - fee + 1_000 + fee = 5_000: conserves a 5_000-lovelace input, so a mempool admits it
    w.writeUInt(1).writeArrayHeader(2);
    output(w, address, scripted, 4_000 - fee);
    output(w, address, false, 1_000);
    w.writeUInt(2).writeUInt(fee);
    if (!collateral.isEmpty()) {
      w.writeUInt(13).writeArrayHeader(collateral.size());
      for (Transaction.Input in : collateral) {
        w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
      }
    }
    if (collateralReturn) {
      w.writeUInt(16);
      output(w, address, true, 5_000);
    }
    if (!refs.isEmpty()) {
      w.writeUInt(18).writeArrayHeader(refs.size());
      for (Transaction.Input in : refs) {
        w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
      }
    }
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(w.toByteArray())
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(valid)
        .writeNull()
        .toByteArray();
  }

  private static void output(CborWriter w, byte[] address, boolean scripted, long coin) {
    w.writeMapHeader(scripted ? 3 : 2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin);
    if (scripted) {
      w.writeUInt(3).writeEncoded(HexFormat.of().parseHex(SCRIPT_REF));
    }
  }

  static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
