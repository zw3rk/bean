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
import com.zw3rk.bean.ledger.conway.LedgerValidator;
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
 * BEAN-AR-20260819-19 — the residual of BEAN-AR-20260818-28: a parent withdrawal on the Dijkstra
 * <b>hierarchical</b> path was validated but never <em>sequenced</em> into the pass overlay.
 *
 * <p>{@code validateWithSubTransactions} calls {@code requireWithdrawalsDrainAccounts} against the
 * pinned overlay and returns; unlike the single-level path — which reaches Conway's {@code
 * applyTransaction} and so its {@code recordAccountEffects} — it folded nothing back. So in a Leios
 * EB closure pass, closure transaction 1 could drain account X to zero and pass, and closure
 * transaction 2 could drain the <em>same</em> X for the <em>same</em> amount and also pass, because
 * the overlay still reported the original balance. Upstream's LEDGER is a sequential fold over the
 * EB's transactions ({@code drainAccounts withdrawals} lands in {@code certStateAfterCERTS}, which
 * becomes the next transaction's state), so it rejects the second — bean would fold a chain-invalid
 * EB under ENFORCE.
 *
 * <p>Upstream ordering, cardano-ledger {@code 9edd1c664054803348e5f9edfa13529e4e844284},
 * {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs}:
 *
 * <ul>
 *   <li>:390 {@code let LedgerState _ certState = ledgerState} — the drain rule reads the accounts
 *       as of the START of the hierarchy (:403, :408), so the parent needs no <em>intra</em>-tx
 *       overlay;
 *   <li>:417 {@code & certDStateL . accountsL %~ drainAccounts withdrawals} and :455 {@code pure $
 *       LedgerState utxoStateFinal certStateAfterCERTS} — the parent's drain <b>is</b> carried into
 *       the state the next transaction sees, which is the sequencing this test pins;
 *   <li>:455 also discards {@code certStateAfterSubLedgers} on the valid path, so only the PARENT's
 *       effects are folded — never a sub-transaction's certificates.
 * </ul>
 *
 * <p><b>Teeth:</b> delete the {@code recordAccountEffects(parentConway)} call at the end of {@code
 * validateWithSubTransactions} and {@link #twoHierarchyClosureTxsCannotDoubleDrainOneAccount} stops
 * failing.
 */
final class Regression_ar19_hierarchy_withdrawal_sequences_into_pass {

  private static final byte[] SEED = filled(32, 0x42);
  private static final byte[] ADDRESS = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);

  private static final long BALANCE = 250_000L;

  // ---- (-) two hierarchy-shaped closure txs must not both drain one account ---

  @Test
  void twoHierarchyClosureTxsCannotDoubleDrainOneAccount() {
    byte[] tx1 = hierarchyWithParentWithdrawal(filled(32, 0xA1), filled(32, 0xB2), BALANCE);
    byte[] tx2 = hierarchyWithParentWithdrawal(filled(32, 0xC3), filled(32, 0xD4), BALANCE);

    RewardAccountView.Overlay pass = openPass(List.of(tx1, tx2));

    // tx1 drains the account exactly, so it is valid against the pass's opening instant.
    assertDoesNotThrow(
        () -> passValidator(pass).validate(decode(tx1)),
        "the first closure transaction drains its account exactly and must be accepted");

    // tx2 withdraws the same amount from the same account. Upstream sees a zero balance here.
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> passValidator(pass).validate(decode(tx2)),
            "the second closure transaction drains an account tx1 already emptied — accepting it"
                + " folds a chain-invalid EB (BEAN-AR-20260819-19)");
    assertTrue(
        rejected.getMessage().contains("IncompleteWithdrawals")
            && rejected.getMessage().contains("the account holds 0"),
        "the rejection must be the drain rule's verdict against the SEQUENCED balance: "
            + rejected.getMessage());
  }

  // ---- (+) sequencing must not over-reject ------------------------------------

  @Test
  void aWithdrawalFreeSuccessorInTheSamePassIsUnaffected() {
    byte[] tx1 = hierarchyWithParentWithdrawal(filled(32, 0xA1), filled(32, 0xB2), BALANCE);
    byte[] tx2 = hierarchyWithoutWithdrawal(filled(32, 0xC3), filled(32, 0xD4));

    RewardAccountView.Overlay pass = openPass(List.of(tx1, tx2));

    assertDoesNotThrow(() -> passValidator(pass).validate(decode(tx1)));
    assertDoesNotThrow(
        () -> passValidator(pass).validate(decode(tx2)),
        "folding tx1's drain in must not disturb a successor that withdraws nothing");
  }

  @Test
  void aRejectedHierarchyLeavesNoTraceInThePass() {
    // A hierarchy whose withdrawal does NOT drain is rejected; it must contribute nothing, or a
    // later transaction that IS a complete drain would be wrongly refused.
    byte[] short_ = hierarchyWithParentWithdrawal(filled(32, 0xA1), filled(32, 0xB2), BALANCE - 1);
    byte[] exact = hierarchyWithParentWithdrawal(filled(32, 0xC3), filled(32, 0xD4), BALANCE);

    RewardAccountView.Overlay pass = openPass(List.of(short_, exact));

    assertThrows(ValidationException.class, () -> passValidator(pass).validate(decode(short_)));
    assertDoesNotThrow(
        () -> passValidator(pass).validate(decode(exact)),
        "a rejected transaction must leave the overlay untouched");
  }

  // ---- fixtures --------------------------------------------------------------

  /** The pass overlay the Leios EB closure driver builds — one instant, shared by every level. */
  private static RewardAccountView.Overlay openPass(List<byte[]> closure) {
    List<Transaction> projected =
        closure.stream().map(tx -> DijkstraLedgerValidator.conwayProjection(decode(tx))).toList();
    RewardAccountView.Overlay overlay =
        LedgerValidator.openAccountsPass(registeredAccounts(Map.of(payCred(), BALANCE)), projected);
    if (overlay == null) {
      throw new IllegalStateException("the fixture closure must withdraw, else there is no pass");
    }
    return overlay;
  }

  private static DijkstraLedgerValidator passValidator(RewardAccountView.Overlay pass) {
    DijkstraLedgerValidator validator = validator();
    validator.pinAccounts(pass);
    return validator;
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

  /**
   * A parent carrying one sub-transaction and a parent-level withdrawal of {@code withdrawal}.
   *
   * <p>consumed = 1_000_000 parent in + 400_000 sub in + withdrawal; produced = (700_000 +
   * withdrawal) parent out + 400_000 sub out + 300_000 fee — balanced for any {@code withdrawal}.
   */
  private static byte[] hierarchyWithParentWithdrawal(
      byte[] parentIn, byte[] subIn, long withdrawal) {
    byte[] subBody = subBody(subIn, ADDRESS, 400_000);
    byte[] sub = tx3(subBody, vkeyWitnessSet(vkey(), bodyId(subBody)));
    byte[] rawBody =
        parentBody(parentIn, ADDRESS, 700_000 + withdrawal, 300_000, withdrawal, List.of(sub));
    return tx3(rawBody, vkeyWitnessSet(vkey(), bodyId(rawBody)));
  }

  /** The same hierarchy with no withdrawal at either level. */
  private static byte[] hierarchyWithoutWithdrawal(byte[] parentIn, byte[] subIn) {
    return hierarchyWithParentWithdrawal(parentIn, subIn, 0);
  }

  private static DijkstraTx.DecodedTransaction decode(byte[] tx) {
    return DijkstraTx.decodeTransaction(tx);
  }

  /** Every fixture input is funded, so any of the four closure inputs resolves. */
  private static DijkstraLedgerValidator validator() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (int parent : new int[] {0xA1, 0xC3}) {
      utxo.put(
          new Transaction.Input(filled(32, parent), 0),
          new UtxoEntry(1_000_000, payCred(), MultiAsset.EMPTY));
    }
    for (int sub : new int[] {0xB2, 0xD4}) {
      utxo.put(
          new Transaction.Input(filled(32, sub), 0),
          new UtxoEntry(400_000, payCred(), MultiAsset.EMPTY));
    }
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

  /**
   * {@code 0xE0 || stake key hash} over the SIGNING key, so the withdrawal is authorized and these
   * tests measure the drain rule rather than a missing witness.
   */
  private static byte[] rewardAddress() {
    byte[] addr = new byte[29];
    addr[0] = (byte) 0xE0;
    System.arraycopy(Blake2b.hash224(vkey()), 0, addr, 1, 28);
    return addr;
  }
}
