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
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.node.forge.ForgeEbComposition;
import com.zw3rk.bean.node.forge.ForgeEbComposition.Policy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Faithful (constructed, not wire-decoded) transactions through {@link ForgeEbComposition#select}
 * with ProducerWiring's extractors: proposals and votes, direct deposits, pass state on a
 * sub-level, a skipped UTxO parent, and reader-before-spender edges (reference inputs, collateral,
 * sub-levels). The size is set per transaction so a test controls which policy would reorder.
 */
class ForgeEbCompositionSynthTest {

  private static final Policy[] SIZE_POLICIES = {Policy.LARGEST_FIRST, Policy.SMALLEST_FIRST};

  private static byte[] id(int v) {
    byte[] b = new byte[32];
    Arrays.fill(b, (byte) v);
    return b;
  }

  private static Transaction.Input in(int txid) {
    return new Transaction.Input(id(txid), 0);
  }

  /** What a synthetic level carries. */
  private static final class B {
    final int id;
    List<Transaction.Input> spends = new ArrayList<>();
    List<Transaction.Input> refs = new ArrayList<>();
    List<Transaction.Input> collateral = new ArrayList<>();
    Governance.TxGovernance gov = Governance.TxGovernance.EMPTY;
    List<Transaction.DirectDeposit> deposits = List.of();

    B(int id) {
      this.id = id;
      spends.add(in(0x80 + id)); // a distinct, unrelated base input
    }

    B spends(int txid) {
      spends = new ArrayList<>(List.of(in(txid)));
      return this;
    }

    B reads(int txid) {
      refs.add(in(txid));
      return this;
    }

    B collateral(int txid) {
      collateral.add(in(txid));
      return this;
    }

    B proposal() {
      gov =
          new Governance.TxGovernance(
              List.of(
                  new Governance.ProposalProcedure(
                      1L,
                      new byte[29],
                      new Governance.GovAction.InfoAction(),
                      Optional.empty())),
              Map.of());
      return this;
    }

    B vote(int proposalTxId) {
      gov =
          new Governance.TxGovernance(
              List.of(),
              Map.of(
                  new Governance.Voter(Governance.Role.DREP_KEY, new byte[28]),
                  Map.of(new Governance.GovActionId(id(proposalTxId), 0), Governance.Vote.YES)));
      return this;
    }

    B deposit() {
      deposits = List.of(new Transaction.DirectDeposit(new byte[29], 1L));
      return this;
    }

    Transaction build() {
      return new Transaction(
          id(id),
          spends,
          List.of(new Transaction.Output(new byte[29], Transaction.Value.ada(5_000_000L))),
          0L,
          0L,
          0L,
          Certificates.NONE,
          collateral.isEmpty()
              ? Transaction.Collateral.NONE
              : new Transaction.Collateral(collateral, null, 1L),
          List.of(),
          Transaction.ValidityInterval.ALWAYS,
          MultiAsset.EMPTY,
          refs,
          -1,
          -1L,
          List.of(),
          List.of(),
          List.of(),
          !gov.isEmpty(),
          gov,
          false,
          deposits);
    }
  }

  private static Mempool.Tx tx(Transaction t, int size) {
    return wrap(t, List.of(new TxLevelProjection.TxLevel(t.txId(), body(t), t, List.of(), true)), size);
  }

  /** A hierarchy: {@code sub} level then the fee-bearing {@code top}. */
  private static Mempool.Tx hierarchy(Transaction sub, Transaction top, int size) {
    return wrap(
        top,
        List.of(
            new TxLevelProjection.TxLevel(sub.txId(), body(sub), sub, List.of(), false),
            new TxLevelProjection.TxLevel(top.txId(), body(top), top, List.of(), true)),
        size);
  }

  /** Tx ids from this value up model a level whose raw body carries key 26 (balance intervals). */
  private static final int INTERVAL_IDS_FROM = 0x60;

  private static byte[] body(Transaction t) {
    boolean intervals = (t.txId()[0] & 0xff) >= INTERVAL_IDS_FROM;
    CborWriter w = new CborWriter().writeMapHeader(intervals ? 2 : 1);
    w.writeUInt(0).writeBytes(t.txId());
    if (intervals) {
      w.writeUInt(26).writeMapHeader(0);
    }
    return w.toByteArray();
  }

  private static Mempool.Tx wrap(
      Transaction top, List<TxLevelProjection.TxLevel> levels, int size) {
    byte[] rawBody = body(top);
    byte[] rawWits = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] standalone =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(rawBody)
            .writeEncoded(rawWits)
            .writeBool(true)
            .writeNull()
            .toByteArray();
    return new Mempool.Tx(
        top,
        new WitnessSet(List.of()),
        rawBody,
        rawWits,
        null,
        standalone,
        true,
        size,
        LedgerValidator.WithdrawalRule.EXACT_DRAIN,
        levels);
  }

  private static List<Integer> select(List<Mempool.Tx> txs, Policy p, long maxBytes) {
    return ForgeEbComposition.select(
            txs,
            p,
            0,
            maxBytes,
            0,
            Mempool.Tx::size,
            ProducerWiring::producedKeys,
            ProducerWiring::dependencyInputKeys,
            ProducerWiring::spentInputRefs,
            ProducerWiring::readOnlyInputRefs,
            Mempool::touchesPassState)
        .items()
        .stream()
        .map(t -> t.transaction().txId()[0] & 0xff)
        .toList();
  }

  // ── F3: pass state ───────────────────────────────────────────────────────────────────────────

  @Test
  void aProposalIsTakenBeforeTheVoteOnIt() {
    // The vote names the proposal by GovActionId, which is not an input: no UTxO edge.
    Mempool.Tx proposal = tx(new B(1).proposal().build(), 100);
    Mempool.Tx vote = tx(new B(2).vote(1).build(), 900);
    Mempool.Tx free = tx(new B(3).build(), 500);
    assertTrue(Mempool.touchesPassState(proposal) && Mempool.touchesPassState(vote));
    for (Policy p : SIZE_POLICIES) {
      List<Integer> order = select(List.of(proposal, vote, free), p, 0);
      assertTrue(order.indexOf(1) < order.indexOf(2), p + " " + order);
      assertEquals(3, order.size());
    }
  }

  @Test
  void aDirectDepositKeepsItsPlaceAmongPassStateTxs() {
    Mempool.Tx first = tx(new B(1).deposit().build(), 100);
    Mempool.Tx second = tx(new B(2).deposit().build(), 900);
    Mempool.Tx plain = tx(new B(3).build(), 500);
    assertTrue(Mempool.touchesPassState(first));
    assertFalse(Mempool.touchesPassState(plain));
    for (Policy p : SIZE_POLICIES) {
      List<Integer> order = select(List.of(first, second, plain), p, 0);
      assertTrue(order.indexOf(1) < order.indexOf(2), p + " " + order);
    }
  }

  @Test
  void passStateOnlyOnASubLevelStillChains() {
    // The top level is plain; the sub-level carries a proposal. touchesPassState looks at every
    // level, so the chain holds even though Tx.transaction() shows nothing.
    Mempool.Tx sub = hierarchy(new B(11).proposal().build(), new B(1).build(), 100);
    assertTrue(sub.transaction().governance().isEmpty(), "the top level shows no pass state");
    assertTrue(Mempool.touchesPassState(sub));
    Mempool.Tx vote = tx(new B(2).vote(11).build(), 900);
    for (Policy p : SIZE_POLICIES) {
      List<Integer> order = select(List.of(sub, vote), p, 0);
      assertEquals(List.of(1, 2), order, p.toString());
    }
  }

  @Test
  void aSkippedUtxoParentDropsEveryLaterPassStateTx() {
    // P is big and does not fit; A spends P's output and is pass-state; B is pass-state too and
    // independent of P by UTxO, but follows A in the pass: it must go as well.
    Mempool.Tx parent = tx(new B(1).build(), 900);
    Mempool.Tx a = tx(new B(2).spends(1).deposit().build(), 50);
    Mempool.Tx b = tx(new B(3).deposit().build(), 60);
    Mempool.Tx plain = tx(new B(4).build(), 70);
    for (Policy p : SIZE_POLICIES) {
      assertEquals(
          List.of(4), select(List.of(parent, a, b, plain), p, 300), "policy " + p);
    }
  }

  @Test
  void anAccountBalanceIntervalTxFollowsTheDepositItReliesOn() {
    // The deposit is large, the interval tx small: smallest-first would otherwise put it first.
    Mempool.Tx deposit = tx(new B(1).deposit().build(), 900);
    Mempool.Tx intervals = tx(new B(0x61).build(), 50); // key 26 in the raw body, nothing else
    assertTrue(Mempool.touchesPassState(intervals));
    for (Policy p : SIZE_POLICIES) {
      assertEquals(List.of(1, 0x61), select(List.of(deposit, intervals), p, 0), p.toString());
    }
    // On a sub-level too.
    Mempool.Tx subIntervals = hierarchy(new B(0x6B).build(), new B(2).build(), 50);
    assertTrue(Mempool.touchesPassState(subIntervals));
    for (Policy p : SIZE_POLICIES) {
      assertEquals(List.of(1, 2), select(List.of(deposit, subIntervals), p, 0), p.toString());
    }
  }

  // ── F2: a read precedes a later spend of the same input ──────────────────────────────────────

  @Test
  void aReferenceInputReadPrecedesALaterSpendOfThatOutput() {
    // A reads O (output 0 of tx 50) as a reference input and is small; B spends O and is larger.
    Mempool.Tx reader = tx(new B(1).reads(50).build(), 100);
    Mempool.Tx spender = tx(new B(2).spends(50).build(), 900);
    for (Policy p : SIZE_POLICIES) {
      assertEquals(List.of(1, 2), select(List.of(reader, spender), p, 0), p.toString());
    }
  }

  @Test
  void aCollateralReadPrecedesALaterSpendOfThatOutput() {
    Mempool.Tx reader = tx(new B(1).collateral(50).build(), 100);
    Mempool.Tx spender = tx(new B(2).spends(50).build(), 900);
    for (Policy p : SIZE_POLICIES) {
      assertEquals(List.of(1, 2), select(List.of(reader, spender), p, 0), p.toString());
    }
  }

  @Test
  void aSubLevelSpendIsSeenToo() {
    // An oracle output read by A, then spent on the sub-level of a later hierarchy.
    Mempool.Tx reader = tx(new B(1).reads(50).build(), 100);
    Mempool.Tx updater = hierarchy(new B(12).spends(50).build(), new B(2).build(), 900);
    for (Policy p : SIZE_POLICIES) {
      assertEquals(List.of(1, 2), select(List.of(reader, updater), p, 0), p.toString());
    }
    // ...and a read on a sub-level.
    Mempool.Tx subReader = hierarchy(new B(13).reads(51).build(), new B(3).build(), 100);
    Mempool.Tx spender = tx(new B(4).spends(51).build(), 900);
    for (Policy p : SIZE_POLICIES) {
      assertEquals(List.of(3, 4), select(List.of(subReader, spender), p, 0), p.toString());
    }
  }

  @Test
  void aReaderThatIsSkippedTakesItsSpenderWithIt() {
    Mempool.Tx reader = tx(new B(1).reads(50).build(), 800);
    Mempool.Tx spender = tx(new B(2).spends(50).build(), 60);
    Mempool.Tx plain = tx(new B(3).build(), 70);
    for (Policy p : SIZE_POLICIES) {
      assertEquals(List.of(3), select(List.of(reader, spender, plain), p, 300), p.toString());
    }
  }
}
