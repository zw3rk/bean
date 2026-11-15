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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression (L-NET, owner decision "enforce at call sites"): the forge-time re-check of the packed
 * subset ({@code ForgeRetention}) built its {@code LedgerValidator} with the two-argument
 * constructor, so it ran with {@code networkId = -1} even on a mempool wired to a real network, and
 * it never ran the W-2 output-address shape rule at all. A packed transaction with a malformed
 * output was therefore signed into a block the network cannot deserialize.
 *
 * <p>The fix publishes the mempool's own network id with the forge parent state, re-checks created
 * output shapes at forge under it, and keeps the {@code -1} test mode (no expected network) as it
 * was.
 */
final class Regression_l_net_forge_recheck_uses_network {

  private static final ProtocolParams PP = new ProtocolParams(0, 0);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Input input(int tag) {
    return new Transaction.Input(filled(32, tag), 0);
  }

  private static Map<Transaction.Input, UtxoEntry> tip(Transaction.Input in) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(in, UtxoEntry.ofCoin(1_000_000L));
    return tip;
  }

  private static byte[] enterpriseAddress(int network) {
    byte[] addr = new byte[29];
    addr[0] = (byte) (0x60 | network);
    Arrays.fill(addr, 1, 29, (byte) 0xAA);
    return addr;
  }

  private static Mempool.Tx packed(int tag, Transaction.Input in, byte[] address) {
    return MempoolTxs.of(transaction(tag, in, address));
  }

  /**
   * A held tx paying to a malformed address: its raw parts are the encoding of the typed
   * transaction, not decoded, because the decoder refuses such an output (HC2). The forge re-check
   * is the last gate if one is ever held.
   */
  private static Mempool.Tx packedMalformed(int tag, Transaction.Input in, byte[] address) {
    return MempoolTxs.undecoded(transaction(tag, in, address), new WitnessSet(List.of()));
  }

  private static Transaction transaction(int tag, Transaction.Input in, byte[] address) {
    return new Transaction(
        filled(32, 0x40 + tag),
        List.of(in),
        List.of(new Transaction.Output(address, Transaction.Value.ada(1_000_000L))),
        0,
        0,
        0,
        Certificates.NONE,
        new Transaction.Collateral(List.of(), null, 0));
  }

  private static Mempool wired(Transaction.Input in, int networkId) {
    Mempool mempool = new Mempool(tip(in), PP, networkId, 1 << 20);
    mempool.setFullValidation(tip(in), PP, networkId, null); // publishes the forge parent state
    return mempool;
  }

  /** (−) A malformed packed output is dropped before signing on a network-wired mempool. */
  @Test
  void malformedOutputIsDroppedAtForgeOnAWiredNetwork() {
    Transaction.Input in = input(1);
    Mempool mempool = wired(in, 0);
    Mempool.Tx bad = packedMalformed(1, in, new byte[] {0x60, 1, 2});
    assertTrue(
        Mempool.retainForgeable(List.of(), List.of(bad), null, mempool.forgeValidationState())
            .isEmpty(),
        "a malformed output address must not be signed into a block");
  }

  /** (−) The forge parent state carries the mempool's network, not -1. */
  @Test
  void forgeParentStateCarriesTheMempoolNetwork() {
    Transaction.Input in = input(2);
    assertEquals(1, wired(in, 1).forgeValidationState().networkId());
  }

  /** (+) A well-formed output on the wired network is kept. */
  @Test
  void wellFormedOutputIsKeptAtForge() {
    Transaction.Input in = input(3);
    Mempool mempool = wired(in, 0);
    Mempool.Tx good = packed(3, in, enterpriseAddress(0));
    assertEquals(
        List.of(good),
        Mempool.retainForgeable(List.of(), List.of(good), null, mempool.forgeValidationState()));
  }

  /** (+) The -1 test mode (no expected network) keeps its old forge behaviour. */
  @Test
  void noNetworkTestModeIsUnchanged() {
    Transaction.Input in = input(4);
    Mempool mempool = wired(in, -1);
    Mempool.Tx bad = packedMalformed(4, in, new byte[] {0x60, 1, 2});
    assertEquals(
        List.of(bad),
        Mempool.retainForgeable(List.of(), List.of(bad), null, mempool.forgeValidationState()));
  }
}
