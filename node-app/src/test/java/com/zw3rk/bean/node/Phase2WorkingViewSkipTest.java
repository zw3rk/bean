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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * {@code phase2DivergencesOver} stops updating its working UTxO view after the last transaction
 * that reads it. The skip must change nothing observable: same divergences, same intra-block
 * resolution for every transaction that does read the view.
 */
final class Phase2WorkingViewSkipTest {

  private static final HexFormat HEX = HexFormat.of();

  /** A base map that counts every lookup phase 2 makes against the pre-block view. */
  private static final class CountingMap extends HashMap<Transaction.Input, UtxoEntry> {
    private static final long serialVersionUID = 1L;
    final transient AtomicInteger lookups = new AtomicInteger();

    @Override
    public UtxoEntry get(Object key) {
      lookups.incrementAndGet();
      return super.get(key);
    }

    @Override
    public boolean containsKey(Object key) {
      lookups.incrementAndGet();
      return super.containsKey(key);
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Output out(long coin) {
    return new Transaction.Output(
        com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(coin));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx, WitnessSet ws, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(tx, filled(10, 0), ws, filled(10, 0), null, valid);
  }

  private static WitnessSet.PlutusScript trivialV3Validator() {
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3, HEX.parseHex("450101002499"));
  }

  private static byte[] scriptAddress(WitnessSet.PlutusScript validator) {
    byte[] addr = new byte[29];
    addr[0] = 0x50; // enterprise, script-payment, testnet
    System.arraycopy(validator.scriptHash(), 0, addr, 1, 28);
    return addr;
  }

  private static WitnessSet plutusWs(WitnessSet.PlutusScript validator) {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(validator),
        List.of(),
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.SPEND,
                0,
                new byte[0],
                new byte[] {0x00},
                100_000_000,
                100_000_000)));
  }

  private static WitnessSet plainWs() {
    return new WitnessSet(
        List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
  }

  @Test
  void zeroPlutusBlockSkipsBaseLookupsAndReportsNothing() {
    // Chained plain txs: each spends the previous one's output. Nothing reads the working view, so
    // neither the updates nor any base lookup should happen, and the block reports no divergence.
    CountingMap live = new CountingMap();
    Transaction.Input fund = new Transaction.Input(filled(32, 0x0A), 0);
    live.put(fund, UtxoEntry.ofCoin(5_000_000));
    byte[] id1 = Blake2b.hash256(new byte[] {(byte) 0x81});
    byte[] id2 = Blake2b.hash256(new byte[] {(byte) 0x82});
    Transaction tx1 = new Transaction(id1, List.of(fund), List.of(out(4_000_000)), 100);
    Transaction tx2 =
        new Transaction(id2, List.of(new Transaction.Input(id1, 0)), List.of(out(3_000_000)), 100);
    ConwayBlockBody body =
        new ConwayBlockBody(List.of(blockTx(tx1, plainWs(), true), blockTx(tx2, plainWs(), true)));

    BlockValidator v = new BlockValidator(live, null, -1);
    live.lookups.set(0);
    assertEquals(List.of(), v.phase2Divergences(body));
    assertEquals(0, live.lookups.get(), "no tx reads the view, so phase 2 must not touch the base");
  }

  @Test
  void plutusTxSpendingEarlierBlockOutputStillResolves() {
    // k > 0 spends an output created at j < k; test k in the middle and k == last.
    WitnessSet.PlutusScript validator = trivialV3Validator();
    byte[] scriptAddr = scriptAddress(validator);
    Transaction.Input fund = new Transaction.Input(filled(32, 0x0B), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(fund, UtxoEntry.ofCoin(5_000_000));

    byte[] id0 = Blake2b.hash256(new byte[] {(byte) 0x91});
    byte[] id1 = Blake2b.hash256(new byte[] {(byte) 0x92});
    byte[] id2 = Blake2b.hash256(new byte[] {(byte) 0x93});
    Transaction tx0 =
        new Transaction(
            id0,
            List.of(fund),
            List.of(new Transaction.Output(scriptAddr, Transaction.Value.ada(2_000_000))),
            100);
    Transaction tx1 =
        new Transaction(
            id1,
            List.of(new Transaction.Input(id0, 0)),
            List.of(new Transaction.Output(scriptAddr, Transaction.Value.ada(1_000_000))),
            100);
    Transaction tx2 =
        new Transaction(id2, List.of(new Transaction.Input(id1, 0)), List.of(out(900_000)), 100);

    // k = 1 (middle, followed by another reader) and k = 2 (== last): both resolve in-block.
    ConwayBlockBody body =
        new ConwayBlockBody(
            List.of(
                blockTx(tx0, plainWs(), true),
                blockTx(tx1, plutusWs(validator), true),
                blockTx(tx2, plutusWs(validator), true)));
    BlockValidator v = new BlockValidator(new HashMap<>(live), null, -1);
    List<String> divergences = v.phase2Divergences(body);
    assertEquals(List.of(), divergences, "intra-block spends must resolve: " + divergences);

    // k == last only.
    ConwayBlockBody lastOnly =
        new ConwayBlockBody(List.of(blockTx(tx0, plainWs(), true), blockTx(tx1, plutusWs(validator), true)));
    List<String> d2 = new BlockValidator(new HashMap<>(live), null, -1).phase2Divergences(lastOnly);
    assertEquals(List.of(), d2, "the last tx must still see the earlier output: " + d2);
  }

  @Test
  void scriptlessInvalidLastTxStillReportsDeclaredValidityMismatch() {
    Transaction.Input fund = new Transaction.Input(filled(32, 0x0C), 0);
    Transaction.Input coll = new Transaction.Input(filled(32, 0x0D), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(fund, UtxoEntry.ofCoin(5_000_000));
    live.put(coll, UtxoEntry.ofCoin(5_000_000));

    byte[] id0 = Blake2b.hash256(new byte[] {(byte) 0xA1});
    byte[] id1 = Blake2b.hash256(new byte[] {(byte) 0xA2});
    Transaction tx0 = new Transaction(id0, List.of(fund), List.of(out(4_000_000)), 100);
    Transaction tx1 =
        new Transaction(
            id1,
            List.of(new Transaction.Input(id0, 0)),
            List.of(out(900)),
            100,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(coll), out(500_000), 0));
    ConwayBlockBody body =
        new ConwayBlockBody(List.of(blockTx(tx0, plainWs(), true), blockTx(tx1, plainWs(), false)));

    BlockValidator v = new BlockValidator(new HashMap<>(live), null, -1);
    v.setLeiosPrototype(LeiosPrototype.W42);
    List<String> divergences = v.phase2Divergences(body);
    assertEquals(
        List.of(HEX.formatHex(id1) + ": bean phase-2 VALID but is_valid=false"),
        divergences,
        "the scriptless is_valid=false last tx must still report the mismatch");
  }

  @Test
  void leiosDefaultsKeepScriptlessInvalidUnreportedBelowW42() {
    // Pre-W42 a scriptless is_valid=false stays unreported, whether or not it is last.
    Transaction.Input fund = new Transaction.Input(filled(32, 0x0E), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(fund, UtxoEntry.ofCoin(5_000_000));
    byte[] id0 = Blake2b.hash256(new byte[] {(byte) 0xB1});
    Transaction tx0 = new Transaction(id0, List.of(fund), List.of(out(900)), 100);
    ConwayBlockBody body = new ConwayBlockBody(List.of(blockTx(tx0, plainWs(), false)));
    BlockValidator v = new BlockValidator(new HashMap<>(live), null, -1);
    v.setLeiosPrototype(LeiosPrototype.NONE);
    assertEquals(List.of(), v.phase2Divergences(body));
  }
}
