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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * DRY-6 follow-up — the <b>wrong-network withdrawal</b> hole in the Dijkstra hierarchy path.
 *
 * <p>Conway's {@code requireNetwork} rejects a withdrawal whose reward account is on the wrong
 * network (the {@code validateWrongNetworkWithdrawal} half). The Dijkstra mirror in {@code
 * requireLevelAdmissionRules} checked output addresses only, justified by "a withdrawal at any
 * level of a hierarchy is refused outright by {@code requireNoUncheckedWithdrawals}". That
 * justification went stale at BEAN-AR-20260818-28 ({@code 43fa6139d}), which started ADMITTING a
 * parent-level withdrawal via the drain rule — and the drain rule resolves credentials
 * network-blind ({@code Addresses.rewardAccountCredential} reads only the type nibble, never the
 * network nibble). The result: a parent transaction withdrawing from a wrong-network reward
 * account (registered credential, exact drain, reward view wired) was REJECTED single-level but
 * ACCEPTED the moment body key 23 was attached — an accept-what-the-node-rejects divergence, since
 * the reference runs {@code validateWrongNetworkWithdrawal} in the Dijkstra UTXO family too.
 *
 * <p><b>Teeth:</b> revert the withdrawal loop in {@code DijkstraLedgerValidator.requireNetwork}
 * and {@link #wrongNetworkParentWithdrawalIsRejectedOnTheHierarchyPath} stops failing to accept —
 * i.e. the hierarchy silently admits the wrong-network withdrawal again.
 */
final class Regression_dry6_wrong_network_withdrawal {

  /** All admission limits off; only the network rules (networkId = 0) are live. */
  private static final ProtocolParams PP = new ProtocolParams(0, 0);

  private static final int NETWORK = 0; // testnet

  /** The registered account's exact balance — every fixture withdrawal drains it exactly. */
  private static final long BALANCE = 250_000;

  private static final byte[] PARENT_IN = DijkstraTestWire.filled(32, 0xA1);
  private static final byte[] SUB_IN = DijkstraTestWire.filled(32, 0xB2);
  private static final byte[] ADDRESS = address(NETWORK);

  // ---- (-) RED: the hierarchy path must reject a wrong-network parent withdrawal ------------

  @Test
  void wrongNetworkParentWithdrawalIsRejectedOnTheHierarchyPath() {
    byte[] tx = hierarchyWithParentWithdrawal(rewardAccount(1), BALANCE);

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validator().validate(DijkstraTx.decodeTransaction(tx)),
            "a wrong-network parent withdrawal must not become admissible by attaching a sub-tx"
                + " (drain rule is network-blind; the reference runs"
                + " validateWrongNetworkWithdrawal)");
    assertTrue(
        rejected.getMessage().contains("withdrawal reward account on wrong network"),
        "expected the withdrawal-network rejection (Conway's requireNetwork withdrawal half),"
            + " was: "
            + rejected.getMessage());
  }

  // ---- (+) the right-network twin stays accepted (the fix must not over-reject) -------------

  @Test
  void rightNetworkParentWithdrawalStaysAccepted() {
    byte[] tx = hierarchyWithParentWithdrawal(rewardAccount(NETWORK), BALANCE);

    assertDoesNotThrow(
        () -> validator().validate(DijkstraTx.decodeTransaction(tx)),
        "a registered, exactly-draining, right-network parent withdrawal is valid — the added"
            + " network check must not reject it");
  }

  // ---- (-) the single-level control: already rejected via the Conway delegation -------------

  @Test
  void wrongNetworkWithdrawalIsRejectedSingleLevel() {
    byte[] tx = standaloneWithWithdrawal(rewardAccount(1), BALANCE);

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validator().validate(DijkstraTx.decodeTransaction(tx)),
            "the single-level delegation reaches Conway's requireNetwork withdrawal half — this"
                + " control guards the delegation the hierarchy fix must agree with");
    assertTrue(
        rejected.getMessage().contains("withdrawal reward account on wrong network"),
        "expected the withdrawal-network rejection, was: " + rejected.getMessage());
  }

  // ---- fixtures ------------------------------------------------------------------------------

  /**
   * A parent (in 1_000_000, out 700_000 + withdrawal, fee 300_000, key-5 withdrawal) carrying one
   * neutral conserving sub-transaction (in 400_000, out 400_000) — balanced in the aggregate for
   * any {@code withdrawal}: consumed 1_000_000 + 400_000 + w == produced (700_000 + w) + 400_000 +
   * 300_000.
   */
  private static byte[] hierarchyWithParentWithdrawal(byte[] rewardAccount, long withdrawal) {
    byte[] subBody = DijkstraTestWire.subTransactionBody(SUB_IN, 0, ADDRESS, 400_000);
    byte[] sub = wrap(subBody);
    return wrap(parentBody(700_000 + withdrawal, rewardAccount, withdrawal, List.of(sub)));
  }

  /** The same parent content without body key 23 — the single-level (Conway-delegated) control. */
  private static byte[] standaloneWithWithdrawal(byte[] rewardAccount, long withdrawal) {
    return wrap(parentBody(700_000 + withdrawal, rewardAccount, withdrawal, List.of()));
  }

  /** A parent body {0: inputs, 1: outputs, 2: fee, 5: withdrawals[, 23: sub_transactions]}. */
  private static byte[] parentBody(
      long outCoin, byte[] rewardAccount, long withdrawal, List<byte[]> subTxs) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(subTxs.isEmpty() ? 4 : 5)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(PARENT_IN)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(ADDRESS)
            .writeUInt(1)
            .writeUInt(outCoin)
            .writeUInt(2)
            .writeUInt(300_000)
            .writeUInt(5)
            .writeMapHeader(1)
            .writeBytes(rewardAccount)
            .writeUInt(withdrawal);
    if (!subTxs.isEmpty()) {
      w.writeUInt(23).writeTag(258).writeArrayHeader(subTxs.size());
      for (byte[] subTx : subTxs) {
        w.writeEncoded(subTx);
      }
    }
    return w.toByteArray();
  }

  private static byte[] wrap(byte[] rawBody) {
    return DijkstraTestWire.tx3(
        rawBody,
        DijkstraTestWire.vkeyWitnessSet(
            DijkstraTestWire.vkey(), DijkstraTestWire.bodyId(rawBody)));
  }

  /**
   * A validator with networkId 0, funded inputs, and the withdrawal's stake credential (the
   * signing key's hash — so the withdrawal is witnessed) REGISTERED at exactly {@link #BALANCE}:
   * the drain rule passes and these tests measure the network rule alone.
   */
  private static DijkstraLedgerValidator validator() {
    Map<Transaction.Input, UtxoEntry> utxo = DijkstraTestWire.mutableUtxo();
    utxo.put(
        new Transaction.Input(PARENT_IN, 0),
        new UtxoEntry(1_000_000, DijkstraTestWire.payCred(), MultiAsset.EMPTY));
    utxo.put(
        new Transaction.Input(SUB_IN, 0),
        new UtxoEntry(400_000, DijkstraTestWire.payCred(), MultiAsset.EMPTY));
    DijkstraLedgerValidator validator =
        new DijkstraLedgerValidator(DijkstraTestWire.viewOf(utxo), PP, NETWORK);
    validator.setRewardAccounts(registeredAccounts(Map.of(DijkstraTestWire.payCred(), BALANCE)));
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
   * A type-14 (key) reward account {@code 0xE<net> || stake key hash} over the SIGNING key. The
   * credential is the network-blind part — the SAME account credential resolves for net 0 and 1,
   * which is exactly why the drain rule alone cannot stand in for the network rule.
   */
  private static byte[] rewardAccount(int networkNibble) {
    byte[] account = new byte[29];
    account[0] = (byte) (0xE0 | (networkNibble & 0x0F));
    System.arraycopy(Blake2b.hash224(DijkstraTestWire.vkey()), 0, account, 1, 28);
    return account;
  }

  /** A 29-byte CIP-19 payment address (type 0 key/key) on the given network. */
  private static byte[] address(int networkId) {
    byte[] a = DijkstraTestWire.filled(29, 0x11);
    a[0] = (byte) (networkId & 0x0F);
    return a;
  }
}
