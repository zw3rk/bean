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
package com.zw3rk.bean.ledger.byron;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The Byron UTxO replay fold (genesis-sync M8.5) — engine mechanics on synthetic transactions:
 * seeding an AVVM genesis output, spending it (no dangling, fee = input − output surplus), and
 * spending an unknown input (counted as dangling). The full no-dangling guarantee over real mainnet
 * Byron is exercised by {@code MainnetByronUtxoReplayIT}.
 *
 * <p>The value-conservation cases pin audit item A-MED-12: the fold used to apply a value-creating
 * transaction silently and fold its negative surplus into {@code totalFees}, so the invariant the
 * class documents was never actually checked — and a hostile coin ≥ 2<sup>63</sup> (Byron coins are
 * CBOR {@code u64}s, which {@code ByronTx.readUInt} hands over as a negative {@code long}) wrapped
 * both sums, making value creation look conserved.
 */
final class ByronUtxoReplayTest {

  private static final byte[] PK =
      Base64.getUrlDecoder().decode("-0BJDi-gauylk4LptQTgjMeo7kY9lTCbZv12vwOSTZk=");

  private static byte[] txid(int b) {
    byte[] id = new byte[32];
    id[31] = (byte) b;
    return id;
  }

  @Test
  void seedsGenesisAndSpendsItWithoutDangling() {
    ByronUtxoReplay replay = new ByronUtxoReplay();
    replay.seedAvvm(PK, 1_000);
    assertEquals(1, replay.utxoSize(), "one seeded genesis output");

    // Spend the genesis AVVM output (index 0), producing two outputs summing to 900 → fee 100.
    ByronTx.Input genesisInput = ByronGenesisUtxo.avvmEntry(PK, 1_000).input();
    ByronTx spend =
        new ByronTx(
            txid(1),
            List.of(genesisInput),
            List.of(
                new ByronTx.Output(new byte[] {1}, 600), new ByronTx.Output(new byte[] {2}, 300)),
            List.of());

    assertEquals(0, replay.apply(spend), "the genesis input resolves — no dangling");
    assertEquals(2, replay.utxoSize(), "genesis output consumed, two new outputs produced");
    assertEquals(1, replay.txCount());
    assertEquals(100, replay.totalFees(), "fee = 1000 − (600 + 300)");
  }

  @Test
  void countsAnUnknownInputAsDangling() {
    ByronUtxoReplay replay = new ByronUtxoReplay();
    ByronTx orphan =
        new ByronTx(
            txid(9),
            List.of(new ByronTx.Input(txid(42), 0)),
            List.of(new ByronTx.Output(new byte[] {1}, 50)),
            List.of());

    assertEquals(1, replay.apply(orphan), "an input with no matching UTxO is dangling");
    assertEquals(1, replay.utxoSize(), "the output is still produced");
    assertEquals(0, replay.totalFees(), "fee is undefined when an input is unresolved");
    assertEquals(
        0, replay.conservationChecked(), "conservation is undecidable with an unresolved input");
    assertEquals(0, replay.conservationViolations(), "an undecidable tx is not a violation");
  }

  // ── value conservation (A-MED-12) ─────────────────────────────────────────

  @Test
  void countsAValueCreatingTransactionAsAConservationViolation() {
    ByronUtxoReplay replay = new ByronUtxoReplay();
    replay.seedAvvm(PK, 1_000);

    // 1_000 in, 1_500 out — Byron cannot mint, so upstream rejects this outright. The old fold
    // accepted it and recorded a fee of −500.
    ByronTx mint =
        new ByronTx(
            txid(1),
            List.of(ByronGenesisUtxo.avvmEntry(PK, 1_000).input()),
            List.of(new ByronTx.Output(new byte[] {1}, 1_500)),
            List.of());

    assertEquals(
        0, replay.apply(mint), "the input resolves — this is not a dangling-input failure");
    assertEquals(1, replay.conservationChecked(), "every input resolved, so the rule was decided");
    assertEquals(1, replay.conservationViolations(), "outputs above inputs must be reported");
    assertEquals(0, replay.totalFees(), "a negative surplus must never be folded into the fees");
  }

  @Test
  void aValueCreatingTransactionDoesNotErodeTheFeesOfValidOnes() {
    ByronUtxoReplay replay = new ByronUtxoReplay();
    replay.seedAvvm(PK, 1_000);

    ByronTx valid =
        new ByronTx(
            txid(1),
            List.of(ByronGenesisUtxo.avvmEntry(PK, 1_000).input()),
            List.of(new ByronTx.Output(new byte[] {1}, 900)),
            List.of());
    ByronTx mint =
        new ByronTx(
            txid(2),
            List.of(new ByronTx.Input(txid(1), 0)),
            List.of(new ByronTx.Output(new byte[] {2}, 5_000)),
            List.of());

    replay.apply(valid);
    replay.apply(mint);
    assertEquals(100, replay.totalFees(), "only the valid tx's 100-lovelace surplus is a fee");
    assertEquals(2, replay.conservationChecked());
    assertEquals(1, replay.conservationViolations());
  }

  @Test
  void countsAnOutputCoinAtTwoToThe63AsAConservationViolation() {
    ByronUtxoReplay replay = new ByronUtxoReplay();
    replay.seedAvvm(PK, 1_000);

    // A CBOR u64 of 2^63 decodes to Long.MIN_VALUE. Summed with a plain `+` the output total went
    // negative, so `inputSum >= outputSum` held and the tx read as conserved — value creation of
    // 9.2 × 10^18 lovelace, 200× the entire Ada supply, accepted in silence.
    ByronTx hostile =
        new ByronTx(
            txid(1),
            List.of(ByronGenesisUtxo.avvmEntry(PK, 1_000).input()),
            List.of(new ByronTx.Output(new byte[] {1}, Long.MIN_VALUE)),
            List.of());

    assertEquals(0, replay.apply(hostile), "the input resolves");
    assertEquals(1, replay.conservationChecked());
    assertEquals(1, replay.conservationViolations(), "an out-of-range coin cannot be conserved");
    assertTrue(replay.totalFees() >= 0, "the fee accumulator must never wrap negative");
    assertEquals(0, replay.totalFees());
  }

  @Test
  void countsAnOverflowingInputSumAsAConservationViolation() {
    ByronUtxoReplay replay = new ByronUtxoReplay();
    // Two seeded outputs whose coins sum past Long.MAX_VALUE: the running input sum must not wrap
    // to a small (or negative) value that a large output total could then beat.
    replay.seedOutput(txid(7), 0, Long.MAX_VALUE);
    replay.seedOutput(txid(7), 1, Long.MAX_VALUE);

    ByronTx spend =
        new ByronTx(
            txid(1),
            List.of(new ByronTx.Input(txid(7), 0), new ByronTx.Input(txid(7), 1)),
            List.of(new ByronTx.Output(new byte[] {1}, 1_000)),
            List.of());

    assertEquals(0, replay.apply(spend), "both inputs resolve");
    assertEquals(1, replay.conservationChecked());
    assertEquals(
        1, replay.conservationViolations(), "an unrepresentable input sum is not a verdict");
    assertEquals(0, replay.totalFees());
  }

  @Test
  void treatsAnExactlyBalancedTransactionAsConserving() {
    ByronUtxoReplay replay = new ByronUtxoReplay();
    replay.seedAvvm(PK, 1_000);

    // Zero fee is legal (Byron's fee is the implicit surplus, and `>=` is the rule, not `>`).
    ByronTx balanced =
        new ByronTx(
            txid(1),
            List.of(ByronGenesisUtxo.avvmEntry(PK, 1_000).input()),
            List.of(
                new ByronTx.Output(new byte[] {1}, 400), new ByronTx.Output(new byte[] {2}, 600)),
            List.of());

    assertEquals(0, replay.apply(balanced));
    assertEquals(1, replay.conservationChecked());
    assertEquals(0, replay.conservationViolations(), "input == output conserves value");
    assertEquals(0, replay.totalFees(), "no surplus, so no fee");
  }

  @Test
  void reportsNoViolationForAChainOfValidSpends() {
    ByronUtxoReplay replay = new ByronUtxoReplay();
    replay.seedAvvm(PK, 1_000);

    ByronTx first =
        new ByronTx(
            txid(1),
            List.of(ByronGenesisUtxo.avvmEntry(PK, 1_000).input()),
            List.of(new ByronTx.Output(new byte[] {1}, 990)),
            List.of());
    ByronTx second =
        new ByronTx(
            txid(2),
            List.of(new ByronTx.Input(txid(1), 0)),
            List.of(new ByronTx.Output(new byte[] {2}, 985)),
            List.of());

    assertEquals(0, replay.apply(first));
    assertEquals(0, replay.apply(second));
    assertEquals(2, replay.conservationChecked());
    assertEquals(0, replay.conservationViolations());
    assertEquals(15, replay.totalFees(), "10 + 5 lovelace of surplus");
  }

  /**
   * Byron treats a transaction's inputs as a set: {@code inputUTxO = S.fromList (NE.toList
   * (txInputs tx)) <| utxo} (cardano-ledger a8202cd7f3, eras/byron/ledger/impl/src/Cardano/Chain/
   * UTxO/Validation.hs:227; identical in conway-1.22.1.0). A repeated live input is one resolved
   * spend and the fee is counted once.
   */
  @Test
  void aRepeatedLiveInputIsOneResolvedSpendAndTheFeeCountsOnce() {
    ByronUtxoReplay replay = new ByronUtxoReplay();
    replay.seedAvvm(PK, 1_000);
    ByronTx.Input in = ByronGenesisUtxo.avvmEntry(PK, 1_000).input();
    ByronTx dup =
        new ByronTx(
            txid(1), List.of(in, in), List.of(new ByronTx.Output(new byte[] {1}, 900)), List.of());

    assertEquals(0, replay.apply(dup), "the duplicate is not dangling");
    assertEquals(1, replay.conservationChecked());
    assertEquals(100, replay.totalFees(), "fee = 1000 - 900, counted once");
  }

  /** Neighbour: a distinct unknown input next to a live one is still dangling. */
  @Test
  void aDistinctUnknownInputAlongsideALiveOneStillDangles() {
    ByronUtxoReplay replay = new ByronUtxoReplay();
    replay.seedAvvm(PK, 1_000);
    ByronTx tx =
        new ByronTx(
            txid(1),
            List.of(ByronGenesisUtxo.avvmEntry(PK, 1_000).input(), new ByronTx.Input(txid(42), 0)),
            List.of(new ByronTx.Output(new byte[] {1}, 900)),
            List.of());
    assertEquals(1, replay.apply(tx));
    assertEquals(0, replay.totalFees());
  }
}
