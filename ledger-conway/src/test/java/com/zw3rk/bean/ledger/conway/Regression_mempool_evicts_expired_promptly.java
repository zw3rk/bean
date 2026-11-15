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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Prompt TTL eviction (owner decision 2026-11-02, "fix the gap generally"). A held tx whose {@code
 * invalid_hereafter} the wall clock has passed used to stay held until the next revalidation (an
 * adoption), still spending its inputs in the working overlay: a valid new tx spending the same
 * input was refused {@code BadInputs} for up to a whole inter-block gap, and the dead tx kept being
 * diffused. Now every admission first removes what has expired, and {@link Mempool#evictExpired}
 * (the node's slot tick) does the same with no admission traffic.
 *
 * <p>The oracle is differential: the eviction must leave the mempool exactly as a revalidate at the
 * same slot leaves it (same held set, order, byte total, working overlay and later verdicts), and a
 * tx is only ever removed because it expired, or because it reads an expired tx's output. Where the
 * in-place removal cannot be proven equal (pass state, a tx already on chain) it removes nothing
 * and leaves the tx to the revalidate, as before.
 */
final class Regression_mempool_evicts_expired_promptly {

  private static final HexFormat HEX = HexFormat.of();
  private static final long COIN = 2_000_000L;
  private static final byte[] SEED = filled(32, 0x11);
  private static final long TIP = 300;
  private static final long EXPIRY = 310;

  // ── fixture ───────────────────────────────────────────────────────────────────────────────────

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Input input(int b) {
    return new Transaction.Input(filled(32, b), 0);
  }

  private static byte[] id(int n) {
    return Blake2b.hash256(new byte[] {(byte) n});
  }

  /**
   * HC29: a held tx's id is the hash of its body, so the fixture's names ({@link #D}, {@link #C1},
   * ...) are labels: each maps to the real id of the transaction last built under it.
   */
  private static final Map<String, byte[]> REAL = new java.util.concurrent.ConcurrentHashMap<>();

  /** The real id of the tx built under {@code label} (the label itself when none was built). */
  private static byte[] real(byte[] label) {
    byte[] id = REAL.get(HEX.formatHex(label));
    return id == null ? label : id;
  }

  private static Mempool.Tx labelled(byte[] label, Mempool.Tx held) {
    REAL.put(HEX.formatHex(label), held.transaction().txId());
    return held;
  }

  private static Transaction.Input outputOf(byte[] txId) {
    return new Transaction.Input(real(txId), 0);
  }

  /** An enterprise key-hash address owned by {@link #SEED}, so a child's spend can be witnessed. */
  private static byte[] ownedAddress() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, addr, 1, 28);
    return addr;
  }

  private static WitnessSet witnessed(byte[] txId) {
    return new WitnessSet(
        List.of(
            new WitnessSet.VkeyWitness(Ed25519.derivePublicKey(SEED), Ed25519.sign(SEED, txId))));
  }

  private static Transaction.ValidityInterval until(long slot) {
    return new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.of(slot));
  }

  private static Mempool.Tx tx(byte[] txId, Transaction.Input in) {
    return tx(txId, in, Transaction.ValidityInterval.ALWAYS);
  }

  private static Mempool.Tx tx(
      byte[] txId, Transaction.Input in, Transaction.ValidityInterval validity) {
    Transaction t =
        new Transaction(
            txId,
            List.of(in),
            List.of(new Transaction.Output(ownedAddress(), Transaction.Value.ada(COIN))),
            0L,
            0L,
            0L,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            validity,
            MultiAsset.EMPTY);
    return labelled(
        txId, MempoolTxs.signed(t, Regression_mempool_evicts_expired_promptly::witnessed));
  }

  /**
   * The reward account the withdrawals drain, the test-ring key 0xAA (so the withdrawal carries its
   * real witness), seeded with exactly 5,000.
   */
  private static byte[] account() {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    System.arraycopy(MempoolTxs.keyHash(0xAA), 0, a, 1, 28);
    return a;
  }

  private static LedgerState rewards() {
    LedgerState ls = new LedgerState();
    Credential cred = Credential.keyHash(MempoolTxs.keyHash(0xAA));
    ls.seedDelegations(Map.of(cred, new byte[28]));
    ls.seedRewards(Map.of(cred, 5_000L));
    return ls;
  }

  /** A pass-state tx: spends {@code in} and drains the reward account exactly. */
  private static Mempool.Tx withdrawal(
      byte[] txId, Transaction.Input in, Transaction.ValidityInterval validity) {
    Transaction t =
        new Transaction(
            txId,
            List.of(in),
            List.of(new Transaction.Output(ownedAddress(), Transaction.Value.ada(COIN + 5_000L))),
            0L,
            5_000L,
            0L,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            validity,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1, // current_treasury_value: none (0 would declare one, G3)
            List.of(),
            List.of(new Transaction.Withdrawal(account(), 5_000L)));
    return labelled(
        txId,
        MempoolTxs.builder(t).witnesses(witnessed(MempoolTxs.txId(t))).signRequired().build());
  }

  private static final byte[] D = id(4); // expires at EXPIRY
  private static final byte[] C1 = id(41); // spends D#0
  private static final byte[] C2 = id(42); // spends C1#0
  private static final byte[] E = id(6); // unrelated, never expires
  private static final byte[] F = id(61); // spends E#0
  private static final byte[] W = id(5); // a withdrawal, never expires

  private static Map<Transaction.Input, UtxoEntry> base() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (int b = 0x0A; b <= 0x0F; b++) {
      base.put(input(b), UtxoEntry.ofCoin(COIN));
    }
    return base;
  }

  /** A mempool with a wall clock read from {@code clock}, at tip {@link #TIP}. */
  private static Mempool mempool(Map<Transaction.Input, UtxoEntry> base, AtomicLong clock) {
    Mempool mempool = new Mempool(base, new ProtocolParams(0, 0), 0, 1 << 20);
    mempool.setRewardAccounts(rewards());
    mempool.setCurrentSlot(TIP);
    mempool.setWallClockSlot(clock::get);
    return mempool;
  }

  /** Held, in arrival order: D (expires), its chain C1 then C2, E, W (withdrawal), F on E. */
  private static Mempool chained(Map<Transaction.Input, UtxoEntry> base, AtomicLong clock) {
    Mempool mempool = mempool(base, clock);
    assertTrue(mempool.add(tx(D, input(0x0C), until(EXPIRY))), "D");
    assertTrue(mempool.add(tx(C1, outputOf(D))), "C1 on held D");
    assertTrue(mempool.add(tx(C2, outputOf(C1))), "C2 on held C1");
    assertTrue(mempool.add(tx(E, input(0x0E))), "E");
    assertTrue(mempool.add(withdrawal(W, input(0x0D), Transaction.ValidityInterval.ALWAYS)), "W");
    assertTrue(mempool.add(tx(F, outputOf(E))), "F on held E");
    return mempool;
  }

  private static List<String> ids(Mempool mempool) {
    List<String> out = new ArrayList<>();
    for (Mempool.Tx t : mempool.snapshot()) {
      out.add(HEX.formatHex(t.transaction().txId()));
    }
    return out;
  }

  private static List<String> ids(byte[]... txIds) {
    List<String> out = new ArrayList<>();
    for (byte[] t : txIds) {
      out.add(HEX.formatHex(real(t)));
    }
    return out;
  }

  /** Everything a later admission can observe: the held set, its bytes, and the overlay keys. */
  private record Observed(List<String> held, long bytes, List<Boolean> resolves) {}

  private static Observed observe(Mempool mempool) {
    List<Boolean> resolves = new ArrayList<>();
    for (Transaction.Input in :
        List.of(
            input(0x0C),
            input(0x0D),
            input(0x0E),
            outputOf(D),
            outputOf(C1),
            outputOf(C2),
            outputOf(E),
            outputOf(F),
            outputOf(W))) {
      resolves.add(mempool.resolvesInWorking(in));
    }
    return new Observed(ids(mempool), mempool.byteSize(), resolves);
  }

  /** Later admissions, in order: the expired input, an expired output, a survivor's output. */
  private static List<Boolean> laterVerdicts(Mempool mempool) {
    return List.of(
        mempool.add(tx(id(90), input(0x0C))),
        mempool.add(tx(id(91), outputOf(D))),
        mempool.add(tx(id(92), outputOf(F))));
  }

  // ── between adoptions: the first admission after expiry frees the input ───────────────────────

  @Test
  @DisplayName("(-) one slot before expiry the held D still owns its input: the spend is refused")
  void theSlotBeforeExpiryStillRefusesTheSpend() {
    AtomicLong clock = new AtomicLong(EXPIRY - 1);
    Mempool mempool = chained(base(), clock);
    assertFalse(mempool.add(tx(id(80), input(0x0C))), "D is valid until EXPIRY (exclusive)");
    assertTrue(mempool.hasTx(real(D)), "D held");
    assertEquals(0, mempool.evictExpired(), "nothing expired: the tick removes nothing");
    assertEquals(0, mempool.expiryEvictions());
  }

  @Test
  @DisplayName("(+) at expiry the first admission evicts D and its chain, then admits the spend")
  void theFirstAdmissionAfterExpiryAdmitsTheSpend() {
    AtomicLong clock = new AtomicLong(EXPIRY - 1);
    Mempool mempool = chained(base(), clock);
    long passes = mempool.revalidationPasses();
    clock.set(EXPIRY); // invalid_hereafter is exclusive: D is dead at EXPIRY itself
    assertTrue(mempool.add(tx(id(80), input(0x0C))), "the input D held is free again");
    assertEquals(ids(E, W, F, id(80)), ids(mempool), "D, C1, C2 gone; order kept");
    assertEquals(1, mempool.expiryEvictions());
    assertEquals(3, mempool.expiryEvictedTxs());
    assertEquals(passes, mempool.revalidationPasses(), "not a revalidation pass");
  }

  @Test
  @DisplayName("(+) admit(): the raw-CBOR admission path evicts first too")
  void theRawAdmissionPathEvictsFirst() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(input(0x0C), UtxoEntry.ofCoin(COIN));
    AtomicLong clock = new AtomicLong(EXPIRY - 1);
    Mempool mempool = new Mempool(base, null, -1, 1 << 22);
    mempool.setCurrentSlot(TIP);
    mempool.setWallClockSlot(clock::get);
    byte[] dead = rawTx(input(0x0C), 1, EXPIRY);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(dead, false));
    byte[] rival = rawTx(input(0x0C), 2, -1);
    assertInstanceOf(Mempool.Rejected.class, mempool.admit(rival, false), "before expiry");
    clock.set(EXPIRY);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(rival, false), "after expiry");
    assertFalse(mempool.hasTx(Mempool.Tx.decode(dead).transaction().txId()), "the dead tx left");
    // The duplicate fast path must not re-accept an expired held copy either.
    byte[] dup = rawTx(input(0x0D), 3, EXPIRY + 5);
    base.put(input(0x0D), UtxoEntry.ofCoin(COIN));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(dup, false));
    clock.set(EXPIRY + 5);
    assertInstanceOf(
        Mempool.Rejected.class, mempool.admit(dup, false), "expired: no idempotent re-accept");
  }

  // ── the differential: the eviction is the revalidate's removal ────────────────────────────────

  @Test
  @DisplayName("(+) the tick at expiry leaves exactly what a revalidate at that slot leaves")
  void tickEvictionMatchesAnIncrementalRevalidate() {
    AtomicLong clock = new AtomicLong(EXPIRY - 1);
    Mempool fast = chained(base(), clock);
    Mempool full = chained(base(), clock);
    full.setEvictExpiredPromptly(false);
    clock.set(EXPIRY);

    assertEquals(3, fast.evictExpired(), "D plus its two dependents, with no admission at all");
    full.revalidate();

    assertEquals(ids(E, W, F), ids(full), "fixture: the revalidate drops D's chain only");
    assertEquals(observe(full), observe(fast), "same held set, order, bytes and overlay");
    assertEquals(laterVerdicts(full), laterVerdicts(fast), "same verdicts afterwards");
  }

  @Test
  @DisplayName("(+) with a full rebuild owed the eviction still removes only what it would drop")
  void tickEvictionMatchesAFullRebuild() {
    AtomicLong clock = new AtomicLong(EXPIRY - 1);
    Mempool fast = chained(base(), clock);
    Mempool full = chained(base(), clock);
    full.setEvictExpiredPromptly(false);
    for (Mempool m : List.of(fast, full)) {
      // Leave a pparams change owed, so the next revalidate is the full rebuild, not PERF-8's.
      m.failNextRebuild(new IllegalStateException("injected"));
      try {
        m.setProtocolParams(new ProtocolParams(0, 0));
      } catch (IllegalStateException expected) {
        // the injected failure; the rebuild stays owed
      }
      assertFalse(m.rollbackRevalidateDeferrable(), "fixture: a full rebuild is owed");
    }
    clock.set(EXPIRY);

    assertEquals(3, fast.evictExpired());
    full.revalidate(); // the full rebuild: every survivor re-judged from scratch

    assertEquals(ids(full), ids(fast), "same held set and order");
    assertEquals(full.byteSize(), fast.byteSize());
    assertEquals(observe(full).resolves(), observe(fast).resolves(), "same overlay");
  }

  // ── never on a guess: what cannot be proven equal is left to the revalidate ───────────────────

  @Test
  @DisplayName("(-) an expired withdrawal is pass state: left to the revalidate, which drops it")
  void anExpiredPassStateTxIsLeftToTheRevalidate() {
    AtomicLong clock = new AtomicLong(EXPIRY - 1);
    Mempool mempool = mempool(base(), clock);
    assertTrue(mempool.add(withdrawal(W, input(0x0D), until(EXPIRY))), "W, expiring");
    assertTrue(mempool.add(tx(E, input(0x0E))), "E");
    clock.set(EXPIRY);

    assertEquals(0, mempool.evictExpired(), "its removal could flip verdicts outside the graph");
    assertTrue(mempool.hasTx(real(W)), "kept: the old behaviour, never a wrong removal");
    assertEquals(1, mempool.expiryDeferredRoots());
    assertEquals(0, mempool.evictExpired(), "deferred once: not rescanned on every call");
    assertEquals(1, mempool.expiryDeferredRoots(), "the floor held");

    mempool.revalidate();
    assertEquals(ids(E), ids(mempool), "the revalidate drops it");
  }

  @Test
  @DisplayName("(-) an expired tx whose dependent withdraws is left whole to the revalidate")
  void aClosureWithAPassStateDependentIsLeftToTheRevalidate() {
    AtomicLong clock = new AtomicLong(EXPIRY - 1);
    Mempool mempool = mempool(base(), clock);
    assertTrue(mempool.add(tx(D, input(0x0C), until(EXPIRY))), "D");
    assertTrue(
        mempool.add(withdrawal(W, outputOf(D), Transaction.ValidityInterval.ALWAYS)), "W on D");
    clock.set(EXPIRY);

    assertEquals(0, mempool.evictExpired());
    assertEquals(ids(D, W), ids(mempool), "nothing removed");

    mempool.revalidate();
    assertEquals(List.of(), ids(mempool), "the revalidate drops D and the cascade");
  }

  @Test
  @DisplayName("(-) an expired tx already on chain (folded, not yet drained) is left to the drain")
  void anExpiredTxAlreadyOnChainIsLeftToTheDrain() {
    Map<Transaction.Input, UtxoEntry> base = base();
    AtomicLong clock = new AtomicLong(EXPIRY - 1);
    Mempool mempool = chained(base, clock);
    // A block that carried D has been folded into the live base; the prune has not run yet.
    base.remove(input(0x0C));
    base.put(outputOf(D), UtxoEntry.ofCoin(COIN));
    clock.set(EXPIRY);

    assertEquals(0, mempool.evictExpired(), "C1 now spends an on-chain output: it stays valid");
    assertTrue(
        mempool.hasTx(real(D)) && mempool.hasTx(real(C1)) && mempool.hasTx(real(C2)), "all kept");
    assertEquals(1, mempool.expiryDeferredRoots());
  }

  @Test
  @DisplayName("(-) relaxed mode judges no interval on revalidate, so it evicts nothing either")
  void relaxedModeEvictsNothing() {
    AtomicLong clock = new AtomicLong(EXPIRY - 1);
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.setCurrentSlot(TIP);
    mempool.setWallClockSlot(clock::get);
    assertTrue(mempool.add(tx(D, input(0x0C), until(EXPIRY))), "D");
    clock.set(EXPIRY);
    assertEquals(0, mempool.evictExpired());
    mempool.revalidate();
    assertTrue(mempool.hasTx(real(D)), "the relaxed revalidate keeps it too");
  }

  @Test
  @DisplayName("(-) kill switch off: the expired D keeps its input until the next revalidate")
  void killSwitchRestoresTheOldBehaviour() {
    AtomicLong clock = new AtomicLong(EXPIRY - 1);
    Mempool mempool = chained(base(), clock);
    mempool.setEvictExpiredPromptly(false);
    clock.set(EXPIRY);

    assertFalse(mempool.add(tx(id(80), input(0x0C))), "BadInputs: D still spends it");
    assertEquals(0, mempool.evictExpired(), "the tick is off too");
    assertTrue(mempool.hasTx(real(D)));
    assertEquals(0, mempool.expiryEvictions());

    mempool.revalidate();
    assertTrue(mempool.add(tx(id(80), input(0x0C))), "the revalidate frees it, as before");
  }

  // ── review follow-ups (2026-11-02) ────────────────────────────────────────────────────────────

  @Test
  @DisplayName("(-) no wall clock (mainnet): nothing is evicted promptly; the revalidate does it")
  void withoutAWallClockNothingIsEvictedPromptly() {
    Mempool mempool = new Mempool(base(), new ProtocolParams(0, 0), 0, 1 << 20);
    mempool.setCurrentSlot(TIP);
    assertTrue(mempool.add(tx(D, input(0x0C), until(EXPIRY))), "D");
    assertFalse(mempool.wallClockWired());
    mempool.setCurrentSlot(EXPIRY); // the tip itself reaches D's bound, as a block would move it

    assertFalse(mempool.add(tx(id(80), input(0x0C))), "the old behaviour: D still spends it");
    assertEquals(0, mempool.evictExpired(), "the tick is inert too");
    assertTrue(mempool.hasTx(real(D)));
    assertEquals(0, mempool.expiryScansForTest(), "not even a scan");

    mempool.revalidate();
    assertFalse(mempool.hasTx(real(D)), "the block's revalidate drops it, as before");
  }

  @Test
  @DisplayName("(-) buckets that promise an expiry the held set does not have: one scan, not many")
  void aFruitlessScanSetsTheFloor() {
    AtomicLong clock = new AtomicLong(EXPIRY - 1);
    Mempool mempool = mempool(base(), clock);
    assertTrue(mempool.add(tx(E, input(0x0E))), "E, no bound");
    mempool.driftExpiryBucketForTest(EXPIRY); // drift: a bound no held tx carries
    clock.set(EXPIRY);

    assertEquals(0, mempool.evictExpired());
    assertEquals(1, mempool.expiryScansForTest(), "scanned once");
    assertTrue(mempool.add(tx(id(81), input(0x0A))));
    assertTrue(mempool.add(tx(id(82), input(0x0B))));
    assertEquals(0, mempool.evictExpired());
    assertEquals(1, mempool.expiryScansForTest(), "the floor stops a rescan per admission");

    mempool.driftExpiryBucketForTest(EXPIRY + 2);
    clock.set(EXPIRY + 2);
    assertEquals(0, mempool.evictExpired());
    assertEquals(2, mempool.expiryScansForTest(), "a newer bucket is let through");
  }

  @Test
  @DisplayName("(+) the floor lets a NEW expiry through while a deferred root stays held")
  void theFloorLetsANewExpiryThrough() {
    AtomicLong clock = new AtomicLong(EXPIRY - 1);
    Mempool mempool = mempool(base(), clock);
    assertTrue(mempool.add(withdrawal(W, input(0x0D), until(EXPIRY))), "W, pass state");
    assertTrue(mempool.add(tx(D, input(0x0C), until(EXPIRY + 2))), "D, expiring later");
    clock.set(EXPIRY);
    assertEquals(0, mempool.evictExpired(), "W is deferred");
    assertEquals(1, mempool.expiryScansForTest());

    clock.set(EXPIRY + 1);
    assertEquals(0, mempool.evictExpired());
    assertEquals(1, mempool.expiryScansForTest(), "no new bucket expired: no rescan");

    clock.set(EXPIRY + 2);
    assertEquals(1, mempool.evictExpired(), "D's bucket expired: scanned and removed");
    assertEquals(ids(W), ids(mempool), "the deferred W stays for the revalidate");
    assertTrue(mempool.add(tx(id(80), input(0x0C))), "D's input is free");
  }

  @Test
  @DisplayName("(+) an expired child of a surviving parent: the parent's output is spendable again")
  void anExpiredChildReleasesItsParentsOutput() {
    AtomicLong clock = new AtomicLong(EXPIRY - 1);
    byte[] child = id(7);
    Mempool fast = mempool(base(), clock);
    Mempool full = mempool(base(), clock);
    full.setEvictExpiredPromptly(false);
    for (Mempool m : List.of(fast, full)) {
      assertTrue(m.add(tx(E, input(0x0E))), "E, the parent, never expires");
      assertTrue(m.add(tx(child, outputOf(E), until(EXPIRY))), "the child spends E#0");
      assertFalse(m.resolvesInWorking(outputOf(E)), "fixture: E#0 is spent in the overlay");
    }
    clock.set(EXPIRY);

    assertEquals(1, fast.evictExpired(), "the child only");
    full.revalidate();

    assertEquals(ids(E), ids(fast));
    assertEquals(ids(full), ids(fast));
    assertTrue(fast.resolvesInWorking(outputOf(E)), "E#0 restored from the surviving parent");
    assertEquals(full.resolvesInWorking(outputOf(E)), fast.resolvesInWorking(outputOf(E)));
    assertFalse(fast.resolvesInWorking(outputOf(child)), "the child's output is gone");
    assertTrue(fast.add(tx(id(83), outputOf(E))), "E#0 is spendable again");
    assertTrue(full.add(tx(id(83), outputOf(E))));
  }

  @Test
  @DisplayName("(+) a sub-level's invalid_hereafter expires the whole held hierarchy")
  void aSubLevelExpiryEvictsTheHierarchy() {
    AtomicLong clock = new AtomicLong(EXPIRY - 1);
    Mempool mempool = mempool(base(), clock);
    Transaction sub = tx(id(70), input(0x0B), until(EXPIRY)).transaction();
    Transaction top = tx(id(71), input(0x0A)).transaction();
    Mempool.Tx hierarchy =
        new Mempool.Tx(
            top,
            witnessed(top.txId()),
            MempoolTxs.of(top).rawBody(),
            MempoolTxs.of(top).rawWitnessSet(),
            null,
            null,
            true,
            400,
            LedgerValidator.WithdrawalRule.EXACT_DRAIN,
            List.of(
                new TxLevelProjection.TxLevel(sub.txId(), null, sub, List.of(), false),
                new TxLevelProjection.TxLevel(top.txId(), null, top, List.of(), true)));
    assertTrue(mempool.add(hierarchy), "fixture: the top level is valid, unbounded");
    assertTrue(mempool.add(tx(E, input(0x0E))), "E");
    clock.set(EXPIRY - 1);
    assertEquals(0, mempool.evictExpired(), "the sub level is still valid");
    clock.set(EXPIRY);

    assertEquals(1, mempool.evictExpired(), "the sub level's bound expired the hierarchy");
    assertEquals(ids(E), ids(mempool));
    assertFalse(mempool.resolvesInWorking(outputOf(id(70))), "no level's output lingers");
    assertFalse(mempool.resolvesInWorking(outputOf(id(71))));
  }

  @Test
  @DisplayName("(+) re-admit after a rollback: an expired held rival no longer drops the candidate")
  void reAdmitEvictsAnExpiredRivalFirst() {
    for (boolean prompt : new boolean[] {true, false}) {
      AtomicLong clock = new AtomicLong(EXPIRY - 1);
      Mempool mempool = mempool(base(), clock);
      mempool.setEvictExpiredPromptly(prompt);
      byte[] x = id(84);
      assertTrue(mempool.add(tx(x, input(0x0C))), "X");
      mempool.remove(List.of(real(x)), 305); // drained by a block at 305 the base never folded
      assertTrue(mempool.add(tx(D, input(0x0C), until(EXPIRY))), "D takes the released input");
      clock.set(EXPIRY);

      int readmitted = mempool.reAdmitDrainedAbove(300); // the block at 305 is rolled back
      if (prompt) {
        assertEquals(1, readmitted, "D expired and left first; X is back");
        assertTrue(mempool.hasTx(real(x)));
        assertFalse(mempool.hasTx(real(D)));
      } else {
        assertEquals(0, readmitted, "kill switch: the expired D still owns the input");
        assertFalse(mempool.hasTx(real(x)));
        assertEquals(List.of(), mempool.drainedBufferForTest(), "and X is lost from the buffer");
      }
    }
  }

  // ── raw-CBOR helper ───────────────────────────────────────────────────────────────────────────

  /**
   * A standalone Conway tx spending {@code in} into one no-credential output; {@code ttl} >= 0 sets
   * {@code invalid_hereafter}. {@code salt} varies the fee so two spends of one input differ.
   */
  private static byte[] rawTx(Transaction.Input in, int salt, long ttl) {
    CborWriter body =
        new CborWriter()
            .writeMapHeader(ttl >= 0 ? 4 : 3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(in.txId())
            .writeUInt(in.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.noCredential()) // no-credential output: spendable with no witness
            .writeUInt(1)
            .writeUInt(COIN - salt)
            .writeUInt(2)
            .writeUInt(salt);
    if (ttl >= 0) {
      body.writeUInt(3).writeUInt(ttl);
    }
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body.toByteArray())
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }
}
