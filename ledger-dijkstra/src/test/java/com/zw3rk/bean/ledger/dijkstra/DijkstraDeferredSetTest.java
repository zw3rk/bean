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

import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.bodyId;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.payCred;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.tx3;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.viewOf;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.vkey;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.vkeyWitnessSet;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The deferred-set assert-absent contract (M9.2 P1, plan §5 residue 3). Two Dijkstra-only body keys
 * have <em>state-dependent</em> halves bean intentionally defers at the pinned commit ({@link
 * PinnedCddl#COMMIT}):
 *
 * <ul>
 *   <li><b>direct_deposits (key 25)</b> — the account-state debit (bean tracks no account/reward
 *       state). Only the reward-account network-id check is enforced.
 *   <li><b>account_balance_intervals (key 26)</b> — the balance-bound {@code lower <=
 *       resultingBalance < upper}, which is not even wired in the reference UTXO/SubUtxo/Utxos
 *       rules at the pin (its sole consumer is {@code guardDijkstraFeaturesForPlutusV1toV3}). Only
 *       the interval's structural well-formedness is enforced.
 * </ul>
 *
 * <p>The contract these tests pin: a transaction merely <b>carrying</b> 25 and/or 26 (with the
 * enforceable checks satisfied) must <b>still validate</b> — the deferred halves are assert-absent,
 * never a false-reject. This complements the single-key positives in {@link
 * DijkstraLedgerValidatorTest}; here both keys are present at once, on both the bare and the
 * network-configured paths. See {@code DijkstraLedgerValidator#validateDirectDepositsAndIntervals}
 * (with its {@code // CLAUDE: adapt on CDDL freeze} marker to re-wire on account-state landing).
 */
final class DijkstraDeferredSetTest {

  private static final byte[] ADDRESS = filled(29, 0x00); // network-0 payment address

  @Test
  void acceptsTransactionCarryingBothDirectDepositsAndBalanceIntervalBarePath() {
    // (+) Neither 25 nor 26 is a value-conservation term (confirmed against UTxO.hs); the tx
    // conserves on its Conway shape (1_170_000 in = 1_000_000 out + 170_000 fee). With no network
    // configured (bare path) the deposit network check is skipped, and both deferred halves are
    // assert-absent, so the tx PASSES purely on carrying the fields.
    byte[] tx = txWithBothKeys(rewardAccount(0), intervalCredential());
    Map<Transaction.Input, UtxoEntry> utxo = utxo();
    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    assertDoesNotThrow(() -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  @Test
  void acceptsTransactionCarryingBothDirectDepositsAndBalanceIntervalOnMatchingNetwork() {
    // (+) Same, but with networkId=0 configured: the enforced 25 check (reward-account network id)
    // PASSES for a network-0 deposit account, the enforced 26 check (structural interval) PASSES
    // for
    // a well-formed lower-bound-only interval, and both deferred halves stay assert-absent.
    // Carrying
    // both keys still validates — no false-reject on the state-dependent parts.
    byte[] tx = txWithBothKeys(rewardAccount(0), intervalCredential());
    Map<Transaction.Input, UtxoEntry> utxo = utxo();
    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo), null, 0);
    assertDoesNotThrow(() -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  // ---- fixtures -------------------------------------------------------------

  private static final byte[] INPUT_TXID = filled(32, 0xAB);

  private static Map<Transaction.Input, UtxoEntry> utxo() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(INPUT_TXID, 0),
        new UtxoEntry(1_170_000, payCred(), MultiAsset.EMPTY));
    return utxo;
  }

  /** A 29-byte reward account whose header low nibble carries {@code networkId}. */
  private static byte[] rewardAccount(int networkId) {
    byte[] a = filled(29, 0xE0 | (networkId & 0x0F));
    a[0] = (byte) (0xE0 | (networkId & 0x0F)); // stake key-hash header (0xE) ‖ network nibble
    return a;
  }

  private static byte[] intervalCredential() {
    return filled(28, 0x1A);
  }

  /**
   * A body {0: inputs, 1: outputs, 2: fee, 25: direct_deposits, 26: account_balance_intervals} —
   * BOTH Dijkstra deferred-set keys present, in ascending wire order. 25 is a single {@code
   * reward_account => coin} entry; 26 a single {@code credential => [lower, nil]} well-formed
   * interval.
   */
  private static byte[] txWithBothKeys(byte[] depositAccount, byte[] intervalCred) {
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(5)
            .writeUInt(0) // inputs
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(INPUT_TXID)
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(ADDRESS)
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2) // fee
            .writeUInt(170_000)
            .writeUInt(25) // direct_deposits = { reward_account => coin }
            .writeMapHeader(1)
            .writeBytes(depositAccount)
            .writeUInt(2_000_000)
            .writeUInt(26) // account_balance_intervals = { credential => [lower, nil] }
            .writeMapHeader(1)
            .writeArrayHeader(2) // credential = [0, key-hash]
            .writeUInt(0)
            .writeBytes(intervalCred)
            .writeArrayHeader(2) // [1_000_000, nil] — lower-bound-only, well-formed
            .writeUInt(1_000_000)
            .writeNull()
            .toByteArray();
    return tx3(rawBody, vkeyWitnessSet(vkey(), bodyId(rawBody)));
  }
}
