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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * #204 — a Dijkstra transaction carrying {@code sub_transactions} (body key 23) must not accept a
 * withdrawal <b>unchecked</b>.
 *
 * <p>{@code validateWithSubTransactions} is a separate path: it runs {@code
 * requireInputsAndWitnesses} per level and aggregates conservation itself, so it never reaches
 * Conway's {@code applyTransaction} and therefore never reached the withdrawal drain rule at all.
 * Withdrawals at either level were accepted without ever being checked — an accept-unchecked hole,
 * the precise defect class #204 exists to close, and strictly worse than a rejection.
 *
 * <p>Getting the hierarchical semantics <em>right</em> needs the parent and its sub-transactions to
 * share one atomic account snapshot with a pass-local overlay sequenced across levels, and bean has
 * not pinned down upstream's ordering for nested withdrawals. Until it has, the path fails closed.
 * These tests pin that: both levels refused (-), and withdrawal-free hierarchies — every
 * sub-transaction bean has observed on the Leios testnet — completely unaffected (+).
 *
 * <p><b>Teeth:</b> delete either {@code requireNoUncheckedWithdrawals} call in {@code
 * validateWithSubTransactions} and the corresponding negative test below stops failing.
 */
final class Regression_204_subtx_withdrawal_fails_closed {

  private static final byte[] SEED = filled(32, 0x42);
  private static final byte[] ADDRESS = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);

  // ---- (-) a withdrawal on the PARENT of a sub-tx hierarchy is refused -------

  @Test
  void parentWithdrawalWithSubTransactionsIsRefusedWithoutAccountState() {
    byte[] parentIn = filled(32, 0xA1);
    byte[] subIn = filled(32, 0xB2);

    byte[] subBody = subBody(subIn, ADDRESS, 400_000);
    byte[] sub = tx3(subBody, vkeyWitnessSet(vkey(), bodyId(subBody)));

    // consumed = 1_000_000 parent in + 400_000 sub in + 250_000 withdrawal = 1_650_000
    // produced = 950_000 parent out + 400_000 sub out + 300_000 fee            = 1_650_000
    byte[] rawBody = parentBody(parentIn, ADDRESS, 950_000, 300_000, 250_000, List.of(sub));
    byte[] tx = tx3(rawBody, vkeyWitnessSet(vkey(), bodyId(rawBody)));

    ValidationException refused =
        assertThrows(ValidationException.class, () -> validator(parentIn, subIn).validate(decode(tx)));
    // BEAN-AR-20260818-28 changed WHY this is refused, not WHETHER. It used to be a blanket
    // "hierarchies with withdrawals are refused"; the parent's withdrawal is now put through the
    // real drain rule, which fails closed when no reward-account state is wired. The safety property
    // this test exists for — never admitted unchecked — is unchanged and still asserted.
    assertTrue(
        refused.getMessage().contains("no reward-account state is wired")
            && refused.getMessage().contains("unchecked"),
        "the refusal must say WHY, so it is not mistaken for a rule verdict: "
            + refused.getMessage());
  }

  // ---- (+) a PARENT withdrawal IS validated once the account state is wired --

  @Test
  void parentWithdrawalWithSubTransactionsIsValidatedWhenAccountsAreWired() {
    // The fix. Upstream's ordering is pinned (cardano-ledger 9edd1c66,
    // Dijkstra/Rules/Ledger.hs `dijkstraLedgerTransition`): sub-transactions run first via a
    // sequential SUBLEDGERS fold, but the parent's drain rule is evaluated against
    // `let LedgerState _ certState = ledgerState` — the accounts as of the START of the hierarchy,
    // NOT certStateAfterSubLedgers. So the parent needs no pass-local overlay at all, which is
    // exactly what bean said it had not pinned down.
    byte[] parentIn = filled(32, 0xA1);
    byte[] subIn = filled(32, 0xB2);

    byte[] subBody = subBody(subIn, ADDRESS, 400_000);
    byte[] sub = tx3(subBody, vkeyWitnessSet(vkey(), bodyId(subBody)));
    byte[] rawBody = parentBody(parentIn, ADDRESS, 950_000, 300_000, 250_000, List.of(sub));
    byte[] tx = tx3(rawBody, vkeyWitnessSet(vkey(), bodyId(rawBody)));

    DijkstraLedgerValidator validator = validator(parentIn, subIn);
    // Registered with exactly the withdrawn amount: the drain rule requires a withdrawal to empty
    // its account, so this is the one balance that satisfies it.
    validator.setRewardAccounts(registeredAccounts(Map.of(payCred(), 250_000L)));

    assertDoesNotThrow(
        () -> validator.validate(decode(tx)),
        "a parent withdrawal that drains its account exactly must now be ACCEPTED — refusing it was"
            + " the #204 residual, and the ordering it waited on is pinned");
  }

  @Test
  void aParentWithdrawalThatDoesNotDrainIsStillRejected() {
    // The rule has teeth, not just a pass: the same hierarchy against an account holding MORE than
    // the withdrawal must fail, or "validated" would mean "waved through".
    byte[] parentIn = filled(32, 0xA1);
    byte[] subIn = filled(32, 0xB2);

    byte[] subBody = subBody(subIn, ADDRESS, 400_000);
    byte[] sub = tx3(subBody, vkeyWitnessSet(vkey(), bodyId(subBody)));
    byte[] rawBody = parentBody(parentIn, ADDRESS, 950_000, 300_000, 250_000, List.of(sub));
    byte[] tx = tx3(rawBody, vkeyWitnessSet(vkey(), bodyId(rawBody)));

    DijkstraLedgerValidator validator = validator(parentIn, subIn);
    validator.setRewardAccounts(registeredAccounts(Map.of(payCred(), 999_999L)));

    assertThrows(
        ValidationException.class,
        () -> validator.validate(decode(tx)),
        "a withdrawal that leaves a balance behind must be rejected by the drain rule");
  }

  /** A fixed {@link RewardAccountView}: listed credentials are registered, anything else is not. */
  private static RewardAccountView registeredAccounts(Map<Credential, Long> balances) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(java.util.Collection<Credential> credentials) {
        java.util.Set<Credential> queried = new java.util.LinkedHashSet<>();
        Map<Credential, Long> resolved = new HashMap<>();
        for (Credential c : credentials) {
          if (c == null) {
            continue;
          }
          queried.add(c);
          Long b = balances.get(c);
          if (b != null) {
            resolved.put(c, b);
          }
        }
        return new Accounts(queried, resolved, 1L);
      }

      @Override
      public long accountsVersion() {
        return 1L; // constant: this fixture never advances the ledger under the validator
      }
    };
  }

  // ---- (-) a withdrawal on a SUB-TRANSACTION is refused ---------------------

  @Test
  void subTransactionWithdrawalIsRefused() {
    byte[] parentIn = filled(32, 0xA1);
    byte[] subIn = filled(32, 0xB2);

    // consumed = 1_000_000 + 400_000 + 250_000 withdrawal = 1_650_000
    // produced = 700_000 + 650_000 + 300_000 fee          = 1_650_000
    byte[] subBody = subBodyWithWithdrawal(subIn, ADDRESS, 650_000, 250_000);
    byte[] sub = tx3(subBody, vkeyWitnessSet(vkey(), bodyId(subBody)));

    byte[] rawBody = parentBody(parentIn, ADDRESS, 700_000, 300_000, 0, List.of(sub));
    byte[] tx = tx3(rawBody, vkeyWitnessSet(vkey(), bodyId(rawBody)));

    ValidationException refused =
        assertThrows(ValidationException.class, () -> validator(parentIn, subIn).validate(decode(tx)));
    assertTrue(
        refused.getMessage().contains("sub-transaction")
            && refused.getMessage().contains("refused rather than admitted unchecked"),
        "a sub-tx withdrawal is refused at its own level: " + refused.getMessage());
  }

  // ---- (+) withdrawal-free hierarchies are completely unaffected -------------

  @Test
  void withdrawalFreeHierarchyStillValidates() {
    byte[] parentIn = filled(32, 0xA1);
    byte[] subIn = filled(32, 0xB2);

    byte[] subBody = subBody(subIn, ADDRESS, 400_000);
    byte[] sub = tx3(subBody, vkeyWitnessSet(vkey(), bodyId(subBody)));

    // consumed = 1_000_000 + 400_000 = 1_400_000 ; produced = 700_000 + 400_000 + 300_000
    byte[] rawBody = parentBody(parentIn, ADDRESS, 700_000, 300_000, 0, List.of(sub));
    byte[] tx = tx3(rawBody, vkeyWitnessSet(vkey(), bodyId(rawBody)));

    assertDoesNotThrow(
        () -> validator(parentIn, subIn).validate(decode(tx)),
        "the fail-closed guard must not cost the case bean actually sees on the Leios testnet");
  }

  // ---- fixtures --------------------------------------------------------------

  private static DijkstraTx.DecodedTransaction decode(byte[] tx) {
    return DijkstraTx.decodeTransaction(tx);
  }

  private static DijkstraLedgerValidator validator(byte[] parentIn, byte[] subIn) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(parentIn, 0), new UtxoEntry(1_000_000, payCred(), MultiAsset.EMPTY));
    utxo.put(new Transaction.Input(subIn, 0), new UtxoEntry(400_000, payCred(), MultiAsset.EMPTY));
    return new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo.get(input)));
  }

  private static byte[] vkey() {
    return Ed25519.derivePublicKey(SEED);
  }

  private static Credential payCred() {
    return Credential.keyHash(Blake2b.hash224(vkey()));
  }

  private static byte[] bodyId(byte[] rawBody) {
    return Blake2b.hash256(rawBody);
  }

  private static byte[] tx3(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  /** {@code sub_transaction_body} {0: inputs, 1: outputs} — no fee key at this level. */
  private static byte[] subBody(byte[] input, byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(input)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(txOut(address, coin))
        .toByteArray();
  }

  /** As {@link #subBody}, plus a withdrawal (key 5) — permitted by the CDDL, hence reachable. */
  private static byte[] subBodyWithWithdrawal(
      byte[] input, byte[] address, long coin, long withdrawal) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(input)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(txOut(address, coin))
        .writeUInt(5)
        .writeMapHeader(1)
        .writeBytes(rewardAddress())
        .writeUInt(withdrawal)
        .toByteArray();
  }

  /** A parent body with key 23, and (when {@code withdrawal > 0}) a key-5 withdrawal of its own. */
  private static byte[] parentBody(
      byte[] input, byte[] address, long coin, long fee, long withdrawal, List<byte[]> subTxs) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(withdrawal > 0 ? 5 : 4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(txOut(address, coin))
            .writeUInt(2)
            .writeUInt(fee);
    if (withdrawal > 0) {
      w.writeUInt(5).writeMapHeader(1).writeBytes(rewardAddress()).writeUInt(withdrawal);
    }
    w.writeUInt(23).writeTag(258).writeArrayHeader(subTxs.size());
    for (byte[] subTx : subTxs) {
      w.writeEncoded(subTx);
    }
    return w.toByteArray();
  }

  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** {@code 0xE0 || stake key hash} — a testnet key-hash reward account. */
  /**
   * The withdrawal's reward account, over the SIGNING key's hash.
   *
   * <p>It used to be an arbitrary constant, which was fine while every withdrawal here was refused
   * before witnesses were ever examined. Now that a parent withdrawal is actually validated
   * (BEAN-AR-20260818-28), the reward-account credential must authorize it — so it has to be a key
   * this fixture can sign with, or the tests measure a missing witness instead of the drain rule.
   */
  private static byte[] rewardAddress() {
    byte[] addr = new byte[29];
    addr[0] = (byte) 0xE0;
    System.arraycopy(Blake2b.hash224(vkey()), 0, addr, 1, 28);
    return addr;
  }
}
