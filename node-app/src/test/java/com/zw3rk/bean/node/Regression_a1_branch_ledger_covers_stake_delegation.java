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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Mainnet {@code bp-de} ADOPT-STUCK at height {@code 14294172}: a 1-block reorg whose branch
 * carried a standalone {@code Cert.DelegStaking} (tag 2, no withdrawal) was refused with
 * {@code reward-account state does not cover key:…} on every candidate, while the forward path
 * adopted the same blocks.
 *
 * <p>{@code AnchoredBranchLedger.collectAccounts} resolved only withdrawals, {@code RegStaking} /
 * {@code RegDeleg} / {@code UnRegStaking} and proposal return accounts at the anchor, but the
 * fork's block path judges a delegation against its delegator's registration
 * ({@code requireStakeRegistrations}, {@code StakeKeyNotRegisteredDELEG}), which fails closed
 * when the anchor snapshot never resolved that credential ({@code covers}). The forward path
 * never had this gap: {@code LedgerValidator.openAccountsPass} unions
 * {@code collectStakeCredentials} (which names {@code DelegStaking}) plus direct deposits and
 * account reads.
 *
 * <p>These tests pin the branch union to that forward union: the branch must resolve at least
 * everything the forward pass resolves, so a candidate is never refused for state the live tip
 * would have supplied.
 */
final class Regression_a1_branch_ledger_covers_stake_delegation {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential stake(int b) {
    return Credential.keyHash(filled(28, b));
  }

  /** A 29-byte type-14 (key) reward account for {@code credential} on mainnet. */
  private static byte[] rewardAccount(Credential credential) {
    byte[] hash = credential.hash();
    byte[] account = new byte[29];
    account[0] = (byte) 0xE1;
    System.arraycopy(hash, 0, account, 1, 28);
    return account;
  }

  private static Transaction tx(
      List<Cert> certs,
      List<Transaction.Withdrawal> withdrawals,
      List<Transaction.DirectDeposit> deposits,
      List<Credential> reads,
      List<Governance.ProposalProcedure> proposals,
      int id) {
    return new Transaction(
        filled(32, id),
        List.of(),
        List.of(),
        0L,
        0L,
        0L,
        new Certificates(0, 0, false, 0L, 0L, certs),
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        1,
        -1L,
        List.of(),
        withdrawals,
        List.of(),
        !proposals.isEmpty(),
        new Governance.TxGovernance(proposals, Map.of()),
        false,
        deposits,
        reads);
  }

  private static Transaction certTx(Cert cert, int id) {
    return tx(List.of(cert), List.of(), List.of(), List.of(), List.of(), id);
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(8, 0x1A), new WitnessSet(List.of()), filled(8, 0x1B), null, valid);
  }

  /** Plain Conway levels: every decoded transaction judges as itself, no hierarchy. */
  private static TxLevelProjection levels() {
    return new TxLevelProjection() {
      @Override
      public boolean isHierarchy(byte[] rawBody) {
        return false;
      }

      @Override
      public List<TxLevel> levelsOf(byte[] rawBody) {
        throw new UnsupportedOperationException("no hierarchies in this test");
      }

      @Override
      public boolean claimsRawParts(byte[] rawBody, byte[] rawWitnessSet) {
        return false;
      }
    };
  }

  private static Set<Credential> collect(List<ConwayBlockBody> bodies) {
    return AnchoredBranchLedger.collectAccounts(bodies, levels(), LeiosPrototype.active());
  }

  /** A view that resolves nothing as registered and records what it was asked about. */
  private static final class RecordingView implements RewardAccountView {
    final Set<Credential> asked = new HashSet<>();

    @Override
    public Accounts lookup(Collection<Credential> credentials) {
      asked.addAll(credentials);
      return new Accounts(Set.copyOf(credentials), Map.of(), 1L);
    }

    @Override
    public long accountsVersion() {
      return 1L;
    }
  }

  // ── The production case ──────────────────────────────────────────────────────────

  /**
   * A branch whose block carries a standalone delegation — no withdrawal beside it, exactly the
   * mainnet {@code 39b934…} / {@code 536a69…} shape — resolves the delegator's account at the
   * anchor, so the fork's {@code requireStakeRegistrations} can judge it instead of failing
   * closed on coverage.
   */
  @Test
  void standaloneDelegationsResolveTheirDelegatorAtTheAnchor() {
    Credential staker = stake(0x44);
    Credential voter = stake(0x45);
    Transaction delegating =
        certTx(new Cert.DelegStaking(staker, new Cert.Delegatee.Stake(filled(28, 0x61))), 0xD1);
    Transaction voteDelegating =
        certTx(
            new Cert.DelegStaking(voter, new Cert.Delegatee.Vote(new Cert.DRep.Cred(stake(0x46)))),
            0xD2);

    Set<Credential> union =
        collect(
            List.of(
                new ConwayBlockBody(List.of(blockTx(delegating, true))),
                new ConwayBlockBody(List.of(blockTx(voteDelegating, true)))));

    assertTrue(
        union.contains(staker), "a standalone DelegStaking must resolve its delegator: " + staker);
    assertTrue(
        union.contains(voter), "a vote-only DelegStaking must resolve its delegator: " + voter);
  }

  /**
   * Registration in one block of the branch, delegation in the next: both credentials resolve at
   * the anchor, so the candidate overlay sequences the branch's own registration exactly like the
   * forward pass does.
   */
  @Test
  void sameBranchRegistrationThenDelegationIsCovered() {
    Credential staker = stake(0x47);
    ConwayBlockBody registering =
        new ConwayBlockBody(
            List.of(
                blockTx(
                    certTx(
                        new Cert.RegStaking(staker, java.util.OptionalLong.of(2_000_000L)), 0xD3),
                    true)));
    ConwayBlockBody delegating =
        new ConwayBlockBody(
            List.of(
                blockTx(
                    certTx(
                        new Cert.DelegStaking(
                            staker, new Cert.Delegatee.Stake(filled(28, 0x62))),
                        0xD4),
                    true)));

    Set<Credential> union = collect(List.of(registering, delegating));

    assertTrue(
        union.contains(staker), "reg + deleg across one branch must resolve " + staker);
  }

  // ── No drift from the forward union ──────────────────────────────────────────────

  /**
   * The branch union covers everything the forward pass resolves: for the same transactions,
   * {@code collectAccounts} is a superset of what {@code LedgerValidator.openAccountsPass}
   * asks the view for. A future account-touching field added to the forward union but not here
   * replays the {@code bp-de} divergence, so the parity is pinned rather than implied.
   */
  @Test
  void branchUnionCoversEverythingTheForwardPassResolves() {
    Credential withdrawer = stake(0x51);
    Credential depositor = stake(0x52);
    Credential reader = stake(0x53);
    Credential proposer = stake(0x54);
    Credential delegator = stake(0x55);
    Credential registrar = stake(0x56);
    Credential unregistrar = stake(0x57);
    List<Transaction> txs =
        List.of(
            tx(
                List.of(),
                List.of(new Transaction.Withdrawal(rewardAccount(withdrawer), 1_000L)),
                List.of(),
                List.of(),
                List.of(),
                0xE1),
            certTx(new Cert.RegStaking(registrar, java.util.OptionalLong.of(2_000_000L)), 0xE2),
            certTx(
                new Cert.RegDeleg(
                    delegator, new Cert.Delegatee.Stake(filled(28, 0x63)), 2_000_000L),
                0xE3),
            certTx(
                new Cert.UnRegStaking(unregistrar, java.util.OptionalLong.of(2_000_000L)), 0xE4),
            certTx(
                new Cert.DelegStaking(delegator, new Cert.Delegatee.Stake(filled(28, 0x63))), 0xE5),
            tx(
                List.of(),
                List.of(),
                List.of(new Transaction.DirectDeposit(rewardAccount(depositor), 500L)),
                List.of(),
                List.of(),
                0xE6),
            tx(List.of(), List.of(), List.of(), List.of(reader), List.of(), 0xE7),
            tx(
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(
                    new Governance.ProposalProcedure(
                        1_000L,
                        rewardAccount(proposer),
                        new Governance.GovAction.InfoAction())),
                0xE8));

    RecordingView view = new RecordingView();
    LedgerValidator.openAccountsPass(view, txs);
    Set<Credential> branch =
        collect(
            List.of(
                new ConwayBlockBody(
                    txs.stream().map(tx -> blockTx(tx, true)).toList())));

    assertTrue(
        branch.containsAll(view.asked),
        "branch union " + branch + " must cover the forward union " + view.asked);
    for (Credential expected :
        List.of(withdrawer, depositor, reader, proposer, delegator, registrar, unregistrar)) {
      assertTrue(branch.contains(expected), "branch union must resolve " + expected);
    }
  }

  /**
   * An invalid (Phase-2-failed) transaction names nothing: its certificates are neither judged
   * nor folded on the branch, so resolving its accounts would only manufacture
   * {@code STATE_UNAVAILABLE}.
   */
  @Test
  void invalidTransactionsNameNothing() {
    Credential staker = stake(0x58);
    Transaction invalid =
        tx(
            List.of(
                new Cert.DelegStaking(staker, new Cert.Delegatee.Stake(filled(28, 0x64)))),
            List.of(new Transaction.Withdrawal(rewardAccount(staker), 1_000L)),
            List.of(),
            List.of(),
            List.of(),
            0xE9);

    Set<Credential> union =
        collect(List.of(new ConwayBlockBody(List.of(blockTx(invalid, false)))));

    assertEquals(
        Set.of(), union, "an invalid transaction must contribute no anchor lookup");
  }

  /** Sanity on the test's own plumbing: the account bytes used above read back their credential. */
  @Test
  void rewardAccountBytesReadBackTheirCredential() {
    Credential staker = stake(0x59);
    assertEquals(staker, Addresses.rewardAccountCredential(rewardAccount(staker)));
  }
}
