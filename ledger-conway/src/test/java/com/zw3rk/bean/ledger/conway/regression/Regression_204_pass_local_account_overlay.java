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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Regression for #204, part two — a mempool/forge pass needs a <b>pass-local account overlay</b>,
 * not merely one atomic snapshot of the live chain.
 *
 * <p>The first part of #204 made the withdrawal drain rule enforceable and gave a pass one
 * consistent instant to judge against. That is necessary but not sufficient, and the gap is a way
 * to build an invalid block out of individually-valid transactions:
 *
 * <ol>
 *   <li>held tx A and candidate tx B both withdraw the same funded reward account;
 *   <li>each is judged against the same live snapshot, so each looks like a complete drain;
 *   <li>both are admitted, both are packed;
 *   <li>A lands first and empties the account, so B's non-zero withdrawal is {@code
 *       IncompleteWithdrawals} — and the whole block is rejected.
 * </ol>
 *
 * <p>The snapshot supplies <em>atomicity</em> (no followed block is seen half-applied); the overlay
 * supplies <em>sequencing</em> (transaction N+1 sees what N did). Both are required, at admission,
 * on every revalidation pass, and again over the packed subset before signing.
 *
 * @see RewardAccountView.Overlay
 */
class Regression_204_pass_local_account_overlay {

  private static final long FUNDED = 100_000_000L;
  private static final long FEE = 200_000L;
  private static final long INPUT_COIN = 2_000_000L;

  private static Credential key(int b) {
    // A test-ring key (HC29): what it authorises carries a real witness.
    return Credential.keyHash(MempoolTxs.keyHash(b));
  }

  /** The testnet stake-key reward account (CIP-19 type 14) of {@link #key}. */
  private static byte[] rewardAccount(int b) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    System.arraycopy(MempoolTxs.keyHash(b), 0, a, 1, 28);
    return a;
  }

  private static byte[] txId(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A withdrawal-bearing transaction spending {@code input}, declaring {@code declared} from {@code
   * account}, and optionally expiring at {@code invalidHereafter}. Value-conserving for any {@code
   * declared} by construction — which is exactly why conservation cannot catch a short withdrawal.
   */
  private static Mempool.Tx withdrawTx(
      int id,
      Transaction.Input input,
      byte[] account,
      long declared,
      OptionalLong invalidHereafter) {
    byte[] outAddr = new byte[29];
    outAddr[0] = 0x60;
    Transaction t =
        new Transaction(
            txId(id),
            List.of(input),
            List.of(
                new Transaction.Output(
                    outAddr, Transaction.Value.ada(INPUT_COIN + declared - FEE))),
            FEE,
            declared,
            0L,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), invalidHereafter),
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1, // current_treasury_value: none (0 would declare one, G3)
            List.of(),
            List.of(new Transaction.Withdrawal(account, declared)));
    return MempoolTxs.signedOf(t);
  }

  private static Mempool.Tx withdrawTx(
      int id, Transaction.Input in, byte[] account, long declared) {
    return withdrawTx(id, in, account, declared, OptionalLong.empty());
  }

  private static Transaction.Input input(int b) {
    return new Transaction.Input(txId(b), 0);
  }

  /** A tip UTxO funding each of {@code inputs} with {@link #INPUT_COIN}. */
  private static Map<Transaction.Input, UtxoEntry> baseWith(Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (Transaction.Input in : inputs) {
      base.put(in, new UtxoEntry(INPUT_COIN, null, MultiAsset.EMPTY));
    }
    return base;
  }

  /** A registered account holding {@code balance}. */
  private static LedgerState stateWith(int accountByte, long balance) {
    LedgerState ls = new LedgerState();
    ls.seedDelegations(Map.of(key(accountByte), new byte[28])); // registers the credential
    if (balance != 0L) {
      ls.seedRewards(Map.of(key(accountByte), balance));
    }
    return ls;
  }

  private static Mempool armedMempool(LedgerState ls, Transaction.Input... funded) {
    Mempool mempool = new Mempool(baseWith(funded), new ProtocolParams(0, 0), 0, 1 << 20);
    mempool.setRewardAccounts(ls);
    return mempool;
  }

  // -----------------------------------------------------------------------------------------
  // (1) ADMISSION — two mempool transactions, not two calls against a mutated LedgerState.
  // -----------------------------------------------------------------------------------------

  @Test
  @DisplayName("(−) a second held tx may not also 'drain' an account the first already drains")
  void twoHeldTransactionsCannotBothDrainTheSameAccount() {
    LedgerState ls = stateWith(0xAA, FUNDED);
    Mempool mempool = armedMempool(ls, input(0x01), input(0x02));

    // A drains the account exactly as the live chain reports it — correctly admitted.
    assertTrue(
        mempool.add(withdrawTx(0x11, input(0x01), rewardAccount(0xAA), FUNDED)),
        "the first drain is valid against live state");

    // B declares the SAME full balance. Against the live snapshot alone it also looks like a
    // complete drain — that is the bug. Against the held set it is not: A empties the account
    // first, so B would be IncompleteWithdrawals(supplied=FUNDED, expected=0) on-chain.
    assertFalse(
        mempool.add(withdrawTx(0x12, input(0x02), rewardAccount(0xAA), FUNDED)),
        "admitting both builds a block every stock node rejects");
    assertEquals(1, mempool.size(), "only the first drain is held");
  }

  @Test
  @DisplayName("(+) after a held tx drains it, a 0-withdrawal on the same account IS admissible")
  void zeroWithdrawalAfterAHeldDrainIsAdmitted() {
    LedgerState ls = stateWith(0xAB, FUNDED);
    Mempool mempool = armedMempool(ls, input(0x03), input(0x04));

    assertTrue(mempool.add(withdrawTx(0x13, input(0x03), rewardAccount(0xAB), FUNDED)));
    // 0 is the complete drain of an account the held tx already emptied — the positive case that a
    // blunt "reject any second withdrawal on the same account" would wrongly refuse.
    assertTrue(
        mempool.add(withdrawTx(0x14, input(0x04), rewardAccount(0xAB), 0L)),
        "0 == the post-A balance, so this genuinely drains the account");
    assertEquals(2, mempool.size(), "both are valid as an ordered pair");
  }

  // -----------------------------------------------------------------------------------------
  // (2) INCREMENTAL REVALIDATION — the held set is itself account state.
  //     A drops for a reason unrelated to reward state; the chain's accountsVersion never moves;
  //     B, which was only valid because A drained the account, must drop with it.
  // -----------------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "(−) when A expires, B (valid only because A drained the account) drops too — with no chain"
          + " account change")
  void droppingTheDrainerCascadesOntoItsDependentWithoutAnAccountVersionChange() {
    LedgerState ls = stateWith(0xAC, FUNDED);
    Mempool mempool = armedMempool(ls, input(0x05), input(0x06));
    mempool.setCurrentSlot(10L);

    // A drains the account and expires at slot 100.
    assertTrue(
        mempool.add(
            withdrawTx(0x15, input(0x05), rewardAccount(0xAC), FUNDED, OptionalLong.of(100L))));
    // B withdraws 0 — valid ONLY because A drains the account first. It never expires.
    assertTrue(mempool.add(withdrawTx(0x16, input(0x06), rewardAccount(0xAC), 0L)));
    assertEquals(2, mempool.size(), "both held");

    // Prime the mempool with a revalidation that changes nothing, so any "has the chain's account
    // version moved since we last checked?" gate is now satisfied. This is the ordinary steady
    // state — a mempool is revalidated on every adopted block — and it is what makes the pass below
    // a genuine test: a version-gated implementation skips the withdrawal re-check entirely here.
    mempool.setCurrentSlot(11L);
    mempool.revalidate();
    assertEquals(2, mempool.size(), "nothing has changed yet");

    long accountsVersionBefore = ls.accountsVersion();

    // Advance past A's invalid_hereafter and revalidate. Nothing touches the ledger's reward state:
    // A drops for TX-4 (validity interval), a purely tx-local reason.
    mempool.setCurrentSlot(101L);
    mempool.revalidate();

    assertEquals(
        accountsVersionBefore,
        ls.accountsVersion(),
        "the chain's account state never moved — a version gate would have skipped the re-check");
    assertEquals(
        0,
        mempool.size(),
        "A expired, so the account is funded again and B's 0-withdrawal no longer drains it");
  }

  @Test
  @DisplayName("(+) an unaffected withdrawal survives the same pass")
  void anIndependentWithdrawalSurvivesTheRevalidationPass() {
    LedgerState ls = stateWith(0xAD, FUNDED);
    Mempool mempool = armedMempool(ls, input(0x07));
    mempool.setCurrentSlot(10L);

    assertTrue(mempool.add(withdrawTx(0x17, input(0x07), rewardAccount(0xAD), FUNDED)));
    mempool.setCurrentSlot(11L);
    mempool.revalidate();
    assertEquals(1, mempool.size(), "the drain rule must not evict a still-correct withdrawal");
  }

  @Test
  @DisplayName("(+) a full rebuild re-validates the held pair in order and keeps both")
  void fullRebuildKeepsAnOrderedDrainerAndItsFollower() {
    LedgerState ls = stateWith(0xB5, FUNDED);
    Map<Transaction.Input, UtxoEntry> base = baseWith(input(0x0D), input(0x0E));
    Mempool mempool = armedMempool(ls, input(0x0D), input(0x0E));

    assertTrue(mempool.add(withdrawTx(0x1D, input(0x0D), rewardAccount(0xB5), FUNDED)));
    assertTrue(mempool.add(withdrawTx(0x1E, input(0x0E), rewardAccount(0xB5), 0L)));

    // A full rebuild re-runs the whole Conway phase-1 suite on every survivor, in arrival order.
    // The follower's 0-withdrawal is only correct because the drainer precedes it, so the rebuild
    // must carry the drainer's effect forward as it accepts it — otherwise the follower is judged
    // against the untouched base balance and wrongly evicted.
    mempool.revalidate(base);
    assertEquals(2, mempool.size(), "a rebuild must not evict a correctly-ordered pair");
  }

  // -----------------------------------------------------------------------------------------
  // (3) FORGE PACKING — the packed set is a SUBSET of the held set.
  // -----------------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "(−) dropping the drainer from the packed subset drops its 0-withdrawal follower too")
  void packedSubsetWithoutTheDrainerDropsTheFollower() {
    LedgerState ls = stateWith(0xAE, FUNDED);
    Mempool.Tx drainer = withdrawTx(0x18, input(0x08), rewardAccount(0xAE), FUNDED);
    Mempool.Tx follower = withdrawTx(0x19, input(0x09), rewardAccount(0xAE), 0L);

    List<Mempool.Tx> held = List.of(drainer, follower);

    // As a pair, in order, they are correct.
    assertEquals(
        2,
        Mempool.retainForgeable(held, held, ls).size(),
        "the full held set is withdrawal-consistent");

    // The packer skips a transaction that would exceed a limit and keeps considering later ones, so
    // the drainer can be dropped while the follower is kept. That subset must NOT be signed: the
    // account still holds FUNDED, so the follower's 0-withdrawal is IncompleteWithdrawals.
    assertTrue(
        Mempool.retainForgeable(held, List.of(follower), ls).isEmpty(),
        "without the drainer the follower no longer drains the account");
  }

  @Test
  @DisplayName(
      "(−) dropping a packed ancestor drops the child that spends its output (BadInputsUTxO)")
  void packedSubsetWithoutTheAncestorDropsTheChild() {
    // The UTxO twin of the case above, on the same pre-sign path: BlockPacker preserves order but
    // skips over a transaction that exceeds a limit, so it can drop a parent and keep its child.
    // The child's input then exists neither on chain nor in the body.
    Mempool.Tx parent = withdrawTx(0x20, input(0x0F), rewardAccount(0xB6), 0L);
    // The child spends the parent's first output.
    Mempool.Tx child =
        withdrawTx(
            0x21, new Transaction.Input(parent.transaction().txId(), 0), rewardAccount(0xB6), 0L);
    List<Mempool.Tx> held = List.of(parent, child);
    LedgerState ls = stateWith(0xB6, 0L); // registered, empty: both 0-withdrawals are valid

    assertEquals(
        2, Mempool.retainForgeable(held, held, ls).size(), "the full body is self-contained");
    assertTrue(
        Mempool.retainForgeable(held, List.of(child), ls).isEmpty(),
        "a child whose parent was dropped for size must not be signed into the block");
  }

  @Test
  @DisplayName(
      "(+) an input from the chain (not the mempool) is not mistaken for a dropped ancestor")
  void chainSourcedInputsAreNotTreatedAsMissingAncestors() {
    LedgerState ls = stateWith(0xB7, 0L);
    Mempool.Tx tx = withdrawTx(0x22, input(0x10), rewardAccount(0xB7), 0L);
    // input(0x10) names a txid no held transaction produced, so it comes from the chain UTxO — the
    // held set's admission already established it resolves. Dropping it would empty every block.
    assertEquals(
        1,
        Mempool.retainForgeable(List.of(tx), List.of(tx), ls).size(),
        "only mempool-produced inputs can go missing when the packer drops a transaction");
  }

  @Test
  @DisplayName(
      "fail-closed: with no account view wired, a packed withdrawal is dropped, not signed")
  void packedWithdrawalWithoutAnAccountViewIsDropped() {
    Mempool.Tx withdrawal = withdrawTx(0x1A, input(0x0A), rewardAccount(0xAF), FUNDED);
    assertTrue(
        Mempool.retainForgeable(List.of(withdrawal), List.of(withdrawal), null).isEmpty(),
        "an uncheckable withdrawal must never reach the signer");
  }

  // -----------------------------------------------------------------------------------------
  // (4) OVERLAY SEMANTICS — the unit the three paths above share.
  // -----------------------------------------------------------------------------------------

  @Test
  @DisplayName("Overlay: a validated withdrawal empties its account for the rest of the pass")
  void overlayDrainsOnValidatedWithdrawal() {
    LedgerState ls = stateWith(0xB0, FUNDED);
    RewardAccountView.Overlay overlay =
        new RewardAccountView.Overlay(ls.lookup(List.of(key(0xB0))));

    assertTrue(overlay.isRegistered(key(0xB0)));
    assertEquals(FUNDED, overlay.balanceOf(key(0xB0)), "the base snapshot's balance");

    overlay.applyValidated(
        withdrawTx(0x1B, input(0x0B), rewardAccount(0xB0), FUNDED).transaction());
    assertEquals(0L, overlay.balanceOf(key(0xB0)), "a valid withdrawal drains the account");
    assertTrue(overlay.isRegistered(key(0xB0)), "draining does not de-register");
  }

  @Test
  @DisplayName("Overlay: the base snapshot is never mutated by the pass")
  void overlayLeavesItsBaseUntouched() {
    LedgerState ls = stateWith(0xB1, FUNDED);
    RewardAccountView.Accounts base = ls.lookup(List.of(key(0xB1)));
    RewardAccountView.Overlay overlay = new RewardAccountView.Overlay(base);

    overlay.applyValidated(
        withdrawTx(0x1C, input(0x0C), rewardAccount(0xB1), FUNDED).transaction());

    assertEquals(0L, overlay.balanceOf(key(0xB1)), "the overlay sees the drain");
    assertEquals(
        FUNDED,
        base.balanceOf(key(0xB1)),
        "the immutable snapshot must be reusable — a concurrent pass shares it");
    assertEquals(base.version(), overlay.version(), "the pass records the base snapshot's instant");
  }

  @Test
  @DisplayName("Overlay: covers() distinguishes 'unregistered' from 'never asked about'")
  void overlayCoverageIsDistinctFromRegistration() {
    LedgerState ls = stateWith(0xB2, FUNDED);
    RewardAccountView.Overlay overlay =
        new RewardAccountView.Overlay(ls.lookup(List.of(key(0xB2), key(0xB3))));

    assertTrue(
        overlay.covers(key(0xB2)) && overlay.isRegistered(key(0xB2)), "resolved, registered");
    assertTrue(overlay.covers(key(0xB3)), "resolved");
    assertFalse(overlay.isRegistered(key(0xB3)), "…and genuinely unregistered");
    // Never asked about: answering "unregistered" here would be a wrong verdict dressed up as a
    // rule outcome, so the rule raises it as the caller bug it is instead.
    assertFalse(overlay.covers(key(0xB4)), "not in the pass's credential union");
  }

  @Test
  void stagedChildPublishesWithdrawalAndDeregistrationOnlyOnCommit() {
    Credential credential = key(0xB0);
    RewardAccountView.Overlay parent =
        new RewardAccountView.Overlay(stateWith(0xB0, FUNDED).lookup(List.of(credential)));
    RewardAccountView.Overlay child = new RewardAccountView.Overlay(parent);
    child.applyValidated(withdrawTx(0x1B, input(0x0B), rewardAccount(0xB0), FUNDED).transaction());
    assertEquals(FUNDED, parent.balanceOf(credential));
    parent.commitChild(child);
    assertEquals(0L, parent.balanceOf(credential));

    RewardAccountView.Overlay deregistration = new RewardAccountView.Overlay(parent);
    Certificates certs =
        new Certificates(
            0, 1, false, 0, 0, List.of(new Cert.UnRegStaking(credential, OptionalLong.empty())));
    deregistration.applyValidated(
        new Transaction(txId(0x21), List.of(), List.of(), 0, 0, 0, certs));
    assertTrue(parent.isRegistered(credential));
    parent.commitChild(deregistration);
    assertFalse(parent.isRegistered(credential));
    // The overlay no longer overrides the base after deregistration.
    assertEquals(FUNDED, parent.balanceOf(credential));
  }
}
