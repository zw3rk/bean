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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * NDC-5 / O1 (vectors 00055-00057): at admission the reference-script size cap ({@code
 * ConwayTxRefScriptsSizeTooBig}) is reported <em>before</em> the minimum fee. cardano-ledger runs
 * {@code validateRefScriptSize} in the LEDGER rule ({@code Conway/Rules/Ledger.hs} :381 at {@code
 * a8202cd7f3}, :395 at {@code cardano-ledger-conway-1.22.1.0}), ahead of every UTXO rule, {@code
 * feesOK} (Utxo.hs :386) included.
 *
 * <p>The two failures are not independent: the tiered reference-script fee grows with the measured
 * size, so a transaction over the cap that pays an ordinary fee is also fee-short. Before the
 * reorder {@code Mempool.validate} priced it first and reported {@code FeeTooSmall}. A pure move:
 * both were rejections, and neither rule is dropped (the (-) tests).
 */
final class Regression_ndc5_00055_ref_script_cap_before_fee {

  private static final long CAP = 204_800L;
  private static final long COIN = 10_000_000L;

  /** {@code minFeeRefScriptCostPerByte = 15}, the mainnet base; {@code minFeeA = minFeeB = 0}. */
  private static final ProtocolParams PP = new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ofLong(15));

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A mempool whose reference input {@code ref} carries a reference script of {@code size} bytes.
   */
  private static Mempool mempool(Transaction.Input spent, Transaction.Input ref, int size) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(COIN));
    utxo.put(ref, new UtxoEntry(2_000_000L, null, MultiAsset.EMPTY, size));
    return new Mempool(utxo, PP, -1, 1L << 26);
  }

  /**
   * {@code [body, {}, true, null]} spending {@code spent}, reading {@code ref}, paying {@code fee}.
   */
  private static byte[] tx(Transaction.Input spent, Transaction.Input ref, long fee) {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
    address[0] = (byte) 0x60;
    byte[] output =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(COIN - fee)
            .toByteArray();
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(spent.txId())
            .writeUInt(spent.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(output)
            .writeUInt(2)
            .writeUInt(fee)
            .writeUInt(18)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(ref.txId())
            .writeUInt(ref.index())
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0x01), 0);
  private static final Transaction.Input REF = new Transaction.Input(filled(32, 0x02), 0);

  @Test
  @DisplayName(
      "(+) 204 801 bytes of reference scripts and a fee short of the tier: the cap is named")
  void oversizeIsReportedBeforeTheFeeShortfall() {
    Mempool mempool = mempool(SPENT, REF, (int) CAP + 1);
    Mempool.Rejected rejected =
        assertInstanceOf(Mempool.Rejected.class, mempool.admit(tx(SPENT, REF, 200_000L)));
    assertEquals(
        new ConwayApplyTxErr.RefScriptsSizeTooBig(CAP + 1, CAP),
        rejected.structured().orElseThrow(),
        "ledger order is (measured, max); before the reorder this was FeeTooSmall");
    assertEquals(0, mempool.size());
  }

  @Test
  @DisplayName("(-) exactly at the cap with a fee short of the tier is still FeeTooSmall")
  void atTheCapTheFeeShortfallStillRejects() {
    Mempool mempool = mempool(SPENT, REF, (int) CAP);
    Mempool.Rejected rejected =
        assertInstanceOf(Mempool.Rejected.class, mempool.admit(tx(SPENT, REF, 200_000L)));
    assertInstanceOf(ConwayApplyTxErr.FeeTooSmall.class, rejected.structured().orElseThrow());
  }

  @Test
  @DisplayName("(-) a small reference script with a short fee is still FeeTooSmall")
  void aSmallScriptWithAShortFeeIsFeeTooSmall() {
    Mempool mempool = mempool(SPENT, REF, 100_000);
    Mempool.Rejected rejected =
        assertInstanceOf(Mempool.Rejected.class, mempool.admit(tx(SPENT, REF, 1_000L)));
    assertInstanceOf(ConwayApplyTxErr.FeeTooSmall.class, rejected.structured().orElseThrow());
  }

  @Test
  @DisplayName("(-) a small reference script with an ample fee is admitted")
  void aSmallScriptWithAnAmpleFeeIsAdmitted() {
    Mempool mempool = mempool(SPENT, REF, 1_000);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(tx(SPENT, REF, 1_000_000L)));
    assertEquals(1, mempool.size());
  }
}
