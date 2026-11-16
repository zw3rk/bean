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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>I6 — the at-cap incremental shed ({@code -Dcardano.bean.mempool.atCapShedOldest}): admit a new
 * transaction at the tx-count cap by evicting the oldest sheddable transaction (plus its dependent
 * closure) in time bounded by the closure, not the pool.</b>
 *
 * <p>Why: the legacy at-cap shed ({@code admitWithEviction}) pays an O(pool) scratch replay —
 * re-resolving every held input through the live off-heap base — plus an O(pool) commit rebuild,
 * measured at 60&nbsp;ms / 89&nbsp;MB per admission at 10&nbsp;k depth (410&times; the below-cap
 * cost), which convoys the mempool monitor and starves the adopt-path reconcile (the 2026-08-29
 * 51&ndash;55&nbsp;s forge-readiness windows). The I5 reject policy fixed the convoy but stops the
 * pool churning entirely: on a network where confirmations run at ~5&nbsp;tx/s a full pool never
 * drains, and the TTL backstop expires whole arrival cohorts at once (measured: {@code kept=2465}
 * &rarr; {@code kept=0 dropped=2498} in one pass), making diffusion bursty. Incremental
 * oldest-first eviction keeps the pool AT the cap and churning at the inflow rate.
 *
 * <p>Soundness: removing a held transaction can only invalidate its <em>dependents</em> — the
 * transactions that (transitively) read its outputs, found in O(closure) via the R1 watched-input
 * index — because the working overlay layers exactly the held transactions' tombstones and outputs.
 * The eviction undoes exactly the closure's overlay contributions (journaled, so a rejected
 * candidate restores the overlay bit-for-bit). Account/cert/gov coupling is excluded by
 * construction: a transaction touching pass-replayed state (withdrawals, certificates, governance)
 * is never chosen as a shed root, and a closure containing one aborts to the bounded reject.
 *
 * <p>Composition: when both this policy and I5 {@code atCapReject} are armed, <b>shed-oldest
 * wins</b>; wherever it cannot shed within its bounds it degrades to the same O(1) reject I5
 * produces — never to the O(pool) legacy shed. Default OFF: today's behaviour byte-for-byte.
 */
final class Regression_at_cap_shed_oldest_is_bounded_and_incremental {

  private static final HexFormat HEX = HexFormat.of();
  private static final long COIN = 2_000_000L;

  // ---- (-) the heart of the fix: at-cap admission cost is bounded by the closure, not the pool --

  @Test
  @DisplayName("(-) armed: an at-cap admission sheds the oldest with O(closure) base work")
  void armedShedsTheOldestWithBoundedBaseWork() {
    int held = 64;
    AtomicLong baseLookups = new AtomicLong();
    Map<Transaction.Input, UtxoEntry> base = countingBase(baseLookups, held + 2);
    Mempool mempool = new Mempool(base, null, -1, 1 << 22);
    mempool.setMaxTxCount(held);
    mempool.setAtCapShedOldest(true);
    List<byte[]> ids = new ArrayList<>();
    for (int i = 0; i < held; i++) {
      byte[] cbor = stx(baseInput(i));
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(cbor, false));
      ids.add(txidOf(cbor));
    }
    assertEquals(held, mempool.size(), "pool at the cap");

    baseLookups.set(0);
    byte[] fresh = stx(baseInput(held));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(fresh, false), "at-cap admit succeeds");
    assertEquals(held, mempool.size(), "the cap still pins the pool");
    assertFalse(mempool.hasTx(ids.get(0)), "the OLDEST was shed");
    assertTrue(mempool.hasTx(ids.get(1)), "the second-oldest survives");
    assertTrue(mempool.hasTx(txidOf(fresh)), "the new tx is held");
    // The legacy shed replays every held tx against the base (>= 64 lookups here); the incremental
    // shed touches only the candidate + the single-victim closure. A generous constant bound keeps
    // the assertion robust while still failing the O(pool) path by an order of magnitude.
    // NDC-5 O1: admission resolves the candidate's inputs once more for the reference-script cap,
    // which precedes the fee shortfall; that mandated lookup is counted here, not pool work.
    assertTrue(
        baseLookups.get() <= 17,
        "at-cap admission cost must be O(closure), not O(pool): " + baseLookups.get() + " lookups");
  }

  @Test
  @DisplayName("(-) armed wins over atCapReject: at the cap the tx is admitted, not rejected")
  void armedShedOldestTakesPrecedenceOverAtCapReject() {
    Mempool mempool = new Mempool(baseOf(4), null, -1, 1 << 22);
    mempool.setMaxTxCount(3);
    mempool.setAtCapReject(true); // I5 armed too — the shed policy must win, explicitly
    mempool.setAtCapShedOldest(true);
    List<byte[]> ids = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      byte[] cbor = stx(baseInput(i));
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(cbor, false));
      ids.add(txidOf(cbor));
    }

    byte[] fresh = stx(baseInput(3));
    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(fresh, false),
        "with both policies armed the shed-oldest policy governs the pure count-cap case");
    assertFalse(mempool.hasTx(ids.get(0)), "the oldest was shed for it");
    assertTrue(mempool.hasTx(txidOf(fresh)));
  }

  @Test
  @DisplayName("(-) armed, relaxed mode: sheds the oldest even with atCapReject armed")
  void armedRelaxedTwinShedsTheOldest() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    mempool.setMaxTxCount(2);
    mempool.setAtCapReject(true);
    mempool.setAtCapShedOldest(true);
    byte[] a = stx(baseInput(0));
    byte[] b = stx(baseInput(1));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(a, false));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(b, false));

    byte[] fresh = stx(baseInput(2));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(fresh, false));
    assertEquals(2, mempool.size());
    assertFalse(mempool.hasTx(txidOf(a)), "the oldest was shed");
    assertTrue(mempool.hasTx(txidOf(b)));
    assertTrue(mempool.hasTx(txidOf(fresh)));
  }

  // ---- (-) account/cert/gov coupling: never shed on a premise the indices cannot check ----------

  @Test
  @DisplayName("(-) armed: a withdrawal-bearing oldest is never a shed root — the next one is")
  void withdrawalBearingOldestIsSkippedAsShedRoot() {
    Map<Transaction.Input, UtxoEntry> base = baseOf(5);
    Mempool mempool = new Mempool(base, null, -1, 1 << 22);
    long withdrawal = 1_000L;
    mempool.setRewardAccounts(fundedAccountView(withdrawal));
    byte[] wd = withdrawalTx(baseInput(0), withdrawal);
    assertInstanceOf(
        Mempool.Accepted.class, mempool.admit(wd, false), "the withdrawal tx admits normally");
    byte[] plain = stx(baseInput(1));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(plain, false));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(stx(baseInput(2)), false));
    mempool.setMaxTxCount(3);
    mempool.setAtCapShedOldest(true);

    byte[] fresh = stx(baseInput(3));
    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(fresh, false),
        "the shed walks past the pass-state-coupled oldest to the next sheddable root");
    assertTrue(
        mempool.hasTx(txidOf(wd)),
        "the withdrawal tx is NOT shed — its removal could flip other verdicts");
    assertFalse(mempool.hasTx(txidOf(plain)), "the oldest CLEAN tx was shed instead");
    assertTrue(mempool.hasTx(txidOf(fresh)));
  }

  @Test
  @DisplayName("(-) armed: a closure containing a withdrawal-bearing dependent aborts to reject")
  void closureWithPassStateDependentAbortsToReject() {
    Map<Transaction.Input, UtxoEntry> base = baseOf(4);
    Mempool mempool = new Mempool(base, null, -1, 1 << 22);
    long withdrawal = 1_000L;
    mempool.setRewardAccounts(fundedAccountView(withdrawal));
    // parent (clean) <- child (withdraws): the only shed root's closure carries pass state.
    byte[] parent = stx(baseInput(0));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(parent, false));
    byte[] child = withdrawalTx(new Transaction.Input(txidOf(parent), 0), withdrawal);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(child, false));
    mempool.setMaxTxCount(2);
    mempool.setAtCapShedOldest(true);

    byte[] fresh = stx(baseInput(1));
    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(fresh, false),
            "shedding the parent would drop the withdrawal child — abort to the bounded reject");
    assertTrue(rejected.reason().contains("atCapShedOldest"), rejected.reason());
    assertEquals(2, mempool.size(), "nothing was shed");
    assertTrue(mempool.hasTx(txidOf(parent)));
    assertTrue(mempool.hasTx(txidOf(child)));
  }

  // ---- (-) infeasible shed rejects with the policy named ----------------------------------------

  @Test
  @DisplayName("(-) armed: an all-local pool with no reserve rejects, naming the policy")
  void allLocalPoolWithoutReserveRejectsNamingThePolicy() {
    Mempool mempool = new Mempool(baseOf(4), null, -1, 1 << 22);
    mempool.setMaxTxCount(2);
    mempool.setAtCapShedOldest(true);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(stx(baseInput(0)), true));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(stx(baseInput(1)), true));

    Mempool.Rejected rejected =
        assertInstanceOf(Mempool.Rejected.class, mempool.admit(stx(baseInput(2)), false));
    assertTrue(rejected.reason().contains("atCapShedOldest"), rejected.reason());
    assertEquals(2, mempool.size(), "nothing was shed");
  }

  // ---- (+) semantics parity with the legacy shed ------------------------------------------------

  @Test
  @DisplayName("(+) armed: shedding a parent cascades its dependents and frees its spent input")
  void shedCascadesDependentsAndRestoresTheSpentInput() {
    Map<Transaction.Input, UtxoEntry> base = baseOf(6);
    Mempool mempool = new Mempool(base, null, -1, 1 << 22);
    mempool.setAtCapShedOldest(true);
    // parent <- child <- grandchild, plus one unrelated tx.
    byte[] parent = stx(baseInput(0));
    byte[] child = stx(new Transaction.Input(txidOf(parent), 0));
    byte[] grandchild = stx(new Transaction.Input(txidOf(child), 0));
    byte[] unrelated = stx(baseInput(1));
    for (byte[] cbor : List.of(parent, child, grandchild, unrelated)) {
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(cbor, false));
    }
    mempool.setMaxTxCount(4);

    byte[] fresh = stx(baseInput(2));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(fresh, false));
    assertFalse(mempool.hasTx(txidOf(parent)), "the oldest (parent) was shed");
    assertFalse(mempool.hasTx(txidOf(child)), "its dependent cascaded out");
    assertFalse(mempool.hasTx(txidOf(grandchild)), "transitively");
    assertTrue(mempool.hasTx(txidOf(unrelated)), "the unrelated tx is untouched");
    assertTrue(mempool.hasTx(txidOf(fresh)));
    assertEquals(2, mempool.size(), "4 held - closure(3) + 1 admitted");
    // Overlay invariant working == replay(held): the shed parent's spent base input is free again,
    // its (and its descendants') outputs no longer resolve, the unrelated tx's output still does.
    assertTrue(mempool.resolvesInWorking(baseInput(0)), "the shed parent's input is free again");
    assertFalse(mempool.resolvesInWorking(new Transaction.Input(txidOf(parent), 0)));
    assertFalse(mempool.resolvesInWorking(new Transaction.Input(txidOf(child), 0)));
    assertFalse(mempool.resolvesInWorking(new Transaction.Input(txidOf(grandchild), 0)));
    assertTrue(mempool.resolvesInWorking(new Transaction.Input(txidOf(unrelated), 0)));
    // And the freed input is genuinely spendable: a new tx over it admits (below the cap now).
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(stx(baseInput(0)), false));
  }

  @Test
  @DisplayName("(+) armed: a rejected candidate restores the overlay bit-for-bit")
  void rejectedCandidateRestoresTheOverlay() {
    Map<Transaction.Input, UtxoEntry> base = baseOf(4);
    Mempool mempool = new Mempool(base, null, -1, 1 << 22);
    mempool.setAtCapShedOldest(true);
    byte[] parent = stx(baseInput(0));
    byte[] child = stx(new Transaction.Input(txidOf(parent), 0));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(parent, false));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(child, false));
    mempool.setMaxTxCount(2);

    // Invalid candidate (absent input): rejected AFTER the tentative shed — everything restored.
    byte[] invalid = stx(new Transaction.Input(filled(32, 0x7E), 0));
    assertInstanceOf(Mempool.Rejected.class, mempool.admit(invalid, false));
    assertEquals(2, mempool.size(), "nothing was shed for a rejected candidate");
    assertTrue(mempool.hasTx(txidOf(parent)));
    assertTrue(mempool.hasTx(txidOf(child)));
    assertFalse(mempool.resolvesInWorking(baseInput(0)), "parent's spend is still in force");
    assertFalse(
        mempool.resolvesInWorking(new Transaction.Input(txidOf(parent), 0)),
        "parent's output is still spent by the held child");
    assertTrue(
        mempool.resolvesInWorking(new Transaction.Input(txidOf(child), 0)),
        "the child's unspent output still resolves");
    assertTrue(mempool.resolvesInWorking(baseInput(1)), "untouched base entries stay visible");
  }

  @Test
  @DisplayName("(+) armed: a candidate depending on the victim is hard-rejected, pool intact")
  void candidateDependingOnTheVictimIsRejected() {
    Map<Transaction.Input, UtxoEntry> base = baseOf(4);
    Mempool mempool = new Mempool(base, null, -1, 1 << 22);
    mempool.setAtCapShedOldest(true);
    byte[] oldest = stx(baseInput(0));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(oldest, false));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(stx(baseInput(1)), false));
    mempool.setMaxTxCount(2);

    // The candidate spends the victim's output: room could only come from evicting its own
    // ancestor, so it must fail input resolution against the reduced pool and change nothing —
    // the same prefer-hard-reject-over-displacing-a-dependency semantics as the legacy shed.
    byte[] dependent = stx(new Transaction.Input(txidOf(oldest), 0));
    assertInstanceOf(Mempool.Rejected.class, mempool.admit(dependent, false));
    assertEquals(2, mempool.size());
    assertTrue(mempool.hasTx(txidOf(oldest)), "the tentative victim was restored");
  }

  @Test
  @DisplayName("(+) armed: a local head within the reserve is skipped; the oldest relayed is shed")
  void protectedLocalHeadIsWalkedPast() {
    Mempool mempool = new Mempool(baseOf(5), null, -1, 1 << 22);
    mempool.setAtCapShedOldest(true);
    byte[] local = stx(baseInput(0));
    byte[] relayedOld = stx(baseInput(1));
    byte[] relayedNew = stx(baseInput(2));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(local, true)); // oldest, local
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(relayedOld, false));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(relayedNew, false));
    mempool.setMaxTxCount(3);

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(stx(baseInput(3)), false));
    assertTrue(mempool.hasTx(txidOf(local)), "the protected local head survives");
    assertFalse(mempool.hasTx(txidOf(relayedOld)), "the oldest RELAYED tx was shed");
    assertTrue(mempool.hasTx(txidOf(relayedNew)));
  }

  @Test
  @DisplayName("(+) armed with the I1 reserve: locals beyond the reserve are shed oldest-first")
  void localsBeyondTheReserveAreShedOldestFirst() {
    Mempool mempool = new Mempool(baseOf(5), null, -1, 1 << 22);
    mempool.setAtCapShedOldest(true);
    mempool.setLocalShedReserve(1);
    byte[] oldestLocal = stx(baseInput(0));
    byte[] newerLocal = stx(baseInput(1));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(oldestLocal, true));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(newerLocal, true));
    mempool.setMaxTxCount(2);

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(stx(baseInput(2)), false));
    assertFalse(mempool.hasTx(txidOf(oldestLocal)), "the oldest local beyond the reserve is shed");
    assertTrue(mempool.hasTx(txidOf(newerLocal)), "the reserve floor holds");
  }

  @Test
  @DisplayName("(+) default off: the legacy at-cap shed path is untouched")
  void defaultOffKeepsTheLegacyShed() {
    AtomicLong baseLookups = new AtomicLong();
    Map<Transaction.Input, UtxoEntry> base = countingBase(baseLookups, 8);
    Mempool mempool = new Mempool(base, null, -1, 1 << 22);
    mempool.setMaxTxCount(3);
    List<byte[]> ids = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      byte[] cbor = stx(baseInput(i));
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(cbor, false));
      ids.add(txidOf(cbor));
    }

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(stx(baseInput(3)), false));
    assertEquals(3, mempool.size());
    assertFalse(mempool.hasTx(ids.get(0)), "legacy: the oldest is shed");
  }

  @Test
  @DisplayName("(+) the -D property arms the policy at construction")
  void systemPropertyArmsThePolicy() {
    System.setProperty("cardano.bean.mempool.atCapShedOldest", "true");
    try {
      Mempool mempool = new Mempool(baseOf(4), null, -1, 1 << 22);
      mempool.setMaxTxCount(2);
      mempool.setAtCapReject(true); // must lose to the property-armed shed policy
      byte[] oldest = stx(baseInput(0));
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(oldest, false));
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(stx(baseInput(1)), false));
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(stx(baseInput(2)), false));
      assertFalse(mempool.hasTx(txidOf(oldest)), "the property-armed policy shed the oldest");
    } finally {
      System.clearProperty("cardano.bean.mempool.atCapShedOldest");
    }
  }

  // ---- helpers ----------------------------------------------------------------------------------

  private static Transaction.Input baseInput(int i) {
    byte[] id = new byte[32];
    id[0] = (byte) i;
    id[1] = (byte) (i >> 8);
    return new Transaction.Input(id, 0);
  }

  private static Map<Transaction.Input, UtxoEntry> baseOf(int n) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (int i = 0; i < n; i++) {
      base.put(baseInput(i), UtxoEntry.ofCoin(COIN));
    }
    return base;
  }

  /** An on-heap base of {@code n} outputs whose reads bump {@code lookups}. */
  private static Map<Transaction.Input, UtxoEntry> countingBase(AtomicLong lookups, int n) {
    Map<Transaction.Input, UtxoEntry> entries = baseOf(n);
    return new java.util.AbstractMap<>() {
      @Override
      public UtxoEntry get(Object key) {
        lookups.incrementAndGet();
        return entries.get(key);
      }

      @Override
      public boolean containsKey(Object key) {
        lookups.incrementAndGet();
        return entries.containsKey(key);
      }

      @Override
      public java.util.Set<Entry<Transaction.Input, UtxoEntry>> entrySet() {
        return entries.entrySet();
      }
    };
  }

  private static byte[] txidOf(byte[] cbor) {
    return Mempool.Tx.decode(cbor).transaction().txId();
  }

  /** A standalone Conway tx spending {@code input} into one no-credential output, fee 0. */
  private static byte[] stx(Transaction.Input input) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input.txId())
            .writeUInt(input.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(MempoolTxs.spenderAddress()) // spent later: the spender signs (F4)
            .writeUInt(1)
            .writeUInt(COIN)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    return standalone(body);
  }

  /** The staking key behind {@link #rewardAccount()} — a real key so its witness verifies. */
  private static final byte[] STAKE_SEED = filled(32, 0x42);

  /** The 29-byte testnet key-hash reward account every withdrawal test uses. */
  private static byte[] rewardAccount() {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0; // reward account, key-hash credential, testnet
    System.arraycopy(
        com.zw3rk.bean.crypto.Blake2b.hash224(
            com.zw3rk.bean.crypto.Ed25519.derivePublicKey(STAKE_SEED)),
        0,
        account,
        1,
        28);
    return account;
  }

  /**
   * A tx spending {@code input} AND withdrawing {@code amount} from {@link #rewardAccount()} —
   * value conserves ({@code in + withdrawal = out}, fee 0), witnessed by the staking key (H-2).
   * Pass-state-relevant by construction.
   */
  private static byte[] withdrawalTx(Transaction.Input input, long amount) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input.txId())
            .writeUInt(input.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(MempoolTxs.spenderAddress()) // spent later: the spender signs (F4)
            .writeUInt(1)
            .writeUInt(COIN + amount)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(5)
            .writeMapHeader(1)
            .writeBytes(rewardAccount())
            .writeUInt(amount)
            .toByteArray();
    byte[] vkey = com.zw3rk.bean.crypto.Ed25519.derivePublicKey(STAKE_SEED);
    byte[] sig =
        com.zw3rk.bean.crypto.Ed25519.sign(
            STAKE_SEED, com.zw3rk.bean.crypto.Blake2b.hash256(body));
    WitnessSet.VkeyWitness spender =
        MempoolTxs.spender().sign(com.zw3rk.bean.crypto.Blake2b.hash256(body));
    byte[] wits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeBytes(vkey)
            .writeBytes(sig)
            .writeArrayHeader(2) // the input may be a fixture output: its spender signs (F4)
            .writeBytes(spender.vkey())
            .writeBytes(spender.signature())
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /** A reward-account view where {@link #rewardAccount()} is registered with {@code balance}. */
  private static RewardAccountView fundedAccountView(long balance) {
    Credential cred = Addresses.rewardAccountCredential(rewardAccount());
    return new RewardAccountView() {
      @Override
      public Accounts lookup(java.util.Collection<Credential> credentials) {
        return new Accounts(Set.copyOf(credentials), Map.of(cred, balance), 1);
      }

      @Override
      public long accountsVersion() {
        return 1;
      }
    };
  }

  private static byte[] standalone(byte[] body) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(MempoolTxs.spenderWitnessSet(body))
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
