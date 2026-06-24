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

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for #159 — the σ-exactness drift. bean's incremental stake (σ's UTxO half) diverged
 * from its own off-heap UTxO: the off-heap sink applied phase-2-<b>invalid</b> transactions'
 * collateral (consume the collateral inputs; produce the collateral-return output at index = the
 * number of regular outputs, the Babbage rule), but the ledger fold was <b>valid-only</b> and
 * skipped them. Collateral inputs are usually enterprise (no stake → a no-op) while the return
 * lands at a stake-bearing base address, so the incremental stake <em>under</em>-counted — the live
 * stake-check measured netDelta = −4.4M ADA over 38 credentials at Preview epoch 1334, and the
 * delegator subset of that drift is the σ residual that false-rejected canonical marginal blocks
 * (#158/#149).
 *
 * <p>This pins {@link LedgerState#applyInvalidTransactionCollateral}: an invalid tx's collateral
 * must move stake exactly as the UTxO does. Against the pre-fix code (no such handling) the stake
 * stays unchanged and these assertions fail.
 */
class Regression_159_invalid_tx_collateral_stake {

  /**
   * CIP-19 base address (testnet, key payment + key stake): {@code 0x00 ‖ 28 payment ‖ 28 stake}.
   */
  private static byte[] baseAddress(int payByte, int stakeByte) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) payByte);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  /** The staking credential a {@link #baseAddress} with this stake byte resolves to. */
  private static Credential stakeCred(int stakeByte) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) stakeByte);
    return Credential.keyHash(h);
  }

  private static byte[] txid(int b) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) b);
    return h;
  }

  @Test
  void invalidTxCollateralMovesStakeExactlyAsTheUtxoDoes() {
    LedgerState ls = new LedgerState();

    // A collateral input: a stake-bearing output for credential C (stake byte 0xAA), 10 ADA.
    byte[] collTxId = txid(0x01);
    ls.seedUtxo(new Transaction.Input(collTxId, 0), baseAddress(0x11, 0xAA), 10_000_000L);
    Credential collCred = stakeCred(0xAA);
    assertEquals(10_000_000L, ls.utxoStakeOf(collCred), "seeded collateral input stake");

    // A phase-2-invalid tx (no regular outputs) that spends that collateral and returns 7 ADA to a
    // different stake-bearing base address R (stake byte 0xBB) — the collateral return.
    Transaction.Output ret =
        new Transaction.Output(baseAddress(0x22, 0xBB), Transaction.Value.ada(7_000_000L));
    Transaction.Collateral col =
        new Transaction.Collateral(List.of(new Transaction.Input(collTxId, 0)), ret, 10_000_000L);
    Transaction invalidTx =
        new Transaction(
            txid(0x02), List.of(), List.of(), 0L, 0L, 0L, Certificates.NONE, col);

    ls.applyInvalidTransactionCollateral(invalidTx);

    assertEquals(0L, ls.utxoStakeOf(collCred), "collateral input consumed ⇒ its stake removed");
    assertEquals(
        7_000_000L,
        ls.utxoStakeOf(stakeCred(0xBB)),
        "collateral return produced ⇒ its stake added (the credit the valid-only fold dropped)");
  }

  @Test
  void noCollateralIsANoOp() {
    LedgerState ls = new LedgerState();
    ls.seedUtxo(new Transaction.Input(txid(0x03), 0), baseAddress(0x11, 0xCC), 5_000_000L);
    Transaction noCol =
        new Transaction(
            txid(0x04), List.of(), List.of(), 0L, 0L, 0L, Certificates.NONE);
    ls.applyInvalidTransactionCollateral(noCol); // Collateral.NONE ⇒ nothing moves
    assertEquals(5_000_000L, ls.utxoStakeOf(stakeCred(0xCC)), "no collateral ⇒ stake unchanged");
  }
}
