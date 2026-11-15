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
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.conwayShapedBody;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.payCred;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.tx3;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.viewOf;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.vkey;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.vkeyWitnessSet;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Guard for the deferred ref-script fee-tier protocol parameters (M9.2 P1, plan §5 residue 4). The
 * Dijkstra CDDL adds pparams 34-37 (maxRefScriptSizePerBlock / -PerTx / refScriptCostStride /
 * refScriptCostMultiplier) that tune the reference-script min-fee surcharge. At the pinned commit
 * ({@link PinnedCddl#COMMIT}) bean reuses Conway's {@link ProtocolParams}, which does not model
 * 34-37, so it treats them as their defaults.
 *
 * <p>These tests pin that this is <b>not a false-reject risk</b> for a standalone Dijkstra
 * transaction:
 *
 * <ol>
 *   <li>the ref-script surcharge is a function of the <em>reference-scripts size</em>; with no
 *       reference scripts the surcharge is 0, so the min-fee is exactly the linear Conway term
 *       {@code txSize*minFeeA + minFeeB} — threading 34-37 as defaults changes nothing;
 *   <li>a Conway-shaped Dijkstra tx validated <em>with</em> protocol parameters (carrying non-zero
 *       min-fee params) is accepted — the pparams path adds no spurious rejection.
 * </ol>
 *
 * <p>No standalone-tx golden vector at the pin carries reference scripts with non-default tiering,
 * so 34-37 cannot change a phase-1 decision today. When a Dijkstra {@code ProtocolParams} type
 * lands, thread 34-37 into the ref-script min-fee tiering (see the {@code // CLAUDE: adapt on CDDL
 * freeze} marker in {@link DijkstraLedgerValidator}).
 */
final class DijkstraRefScriptFeeTierTest {

  // Real deployed-Conway linear min-fee coefficients.
  private static final long MIN_FEE_A = 44;
  private static final long MIN_FEE_B = 155_381;
  private static final ProtocolParams PP = new ProtocolParams(MIN_FEE_A, MIN_FEE_B);

  @Test
  void defaultTierMinFeeIsTheLinearTermWhenNoReferenceScripts() {
    // With no reference scripts (refScriptsSize == 0) the tiered surcharge is 0, so both the
    // no-ref-script overload and the explicit refScriptsSize=0 form equal the pure linear term.
    // Threading the unmodeled 34-37 as defaults therefore does not perturb the standalone-tx
    // min-fee.
    long size = 1_000;
    long linear = size * MIN_FEE_A + MIN_FEE_B;
    assertEquals(linear, PP.minFee(size), "no-ref-script min-fee must be the linear term");
    assertEquals(
        linear, PP.minFee(size, 0), "refScriptsSize=0 min-fee must equal the linear term (0 tier)");
  }

  @Test
  void acceptsConwayShapedDijkstraTxValidatedWithProtocolParamsAtDefaultTier() {
    // A Conway-shaped Dijkstra tx (no reference scripts) validated WITH protocol parameters that
    // carry non-zero min-fee coefficients is accepted: the ref-script fee tier feeds only the
    // min-fee, which the standalone-tx validator path does not enforce (no tx size), so 34-37 being
    // unmodeled is a no-op — no false-reject. Conserves: 1_170_000 in = 1_000_000 out + 170_000
    // fee.
    byte[] inputTxId = filled(32, 0xAB);
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] rawBody = conwayShapedBody(inputTxId, 0, address, 1_000_000, 170_000);
    byte[] tx = tx3(rawBody, vkeyWitnessSet(vkey(), bodyId(rawBody)));

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(inputTxId, 0), new UtxoEntry(1_170_000, payCred(), MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo), PP);
    assertDoesNotThrow(() -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }
}
