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
package com.zw3rk.bean.fuzzer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The by-construction oracle (lode/research/fuzzing/ §3): every entry of {@link
 * ConwayTxFuzzer#corpus()} carries the verdict a strict mempool MUST reach, so we can assert it
 * with no reference node. Drives both a relaxed (witness-only) and a full (Conway phase-1) mempool
 * — the two STRICT-mode configurations of a bean node.
 *
 * <p>Three invariants, per entry:
 *
 * <ul>
 *   <li><b>No misbehaviour, ever</b> — {@code admit} returns a {@link Mempool.Result}; it never
 *       throws (an {@code Error} such as {@code StackOverflowError}/{@code OutOfMemoryError}
 *       escaping admit's {@code catch(RuntimeException)} is the C8 crash/DoS class, surfaced here).
 *   <li><b>REJECT_ANY</b> — fundamentally invalid regardless of state: both mempools reject.
 *   <li><b>REJECT_FULL_ONLY</b> — invalid only against state/pparams: the full mempool rejects.
 *   <li><b>ACCEPT</b> — valid or a tolerated leniency: both mempools accept (a rejection is an
 *       over-strict regression that would wedge the follower against the real chain).
 * </ul>
 */
final class MempoolOracleTest {

  private static final long MAX_BYTES = 1 << 20;

  /** The full-validation tip: the single input the baseline spends, ada-only, no witness needed. */
  private static Map<Transaction.Input, UtxoEntry> tip() {
    Map<Transaction.Input, UtxoEntry> m = new HashMap<>();
    m.put(
        new Transaction.Input(TxTemplates.INPUT_ID, TxTemplates.INPUT_INDEX),
        UtxoEntry.ofCoin(TxTemplates.INPUT_COIN));
    return m;
  }

  private static Mempool relaxed() {
    return Mempool.witnessesValid(MAX_BYTES);
  }

  private static Mempool full() {
    return new Mempool(tip(), new ProtocolParams(44, 155_381), 0, MAX_BYTES);
  }

  static Stream<AdversarialTx> corpus() {
    return ConwayTxFuzzer.corpus().stream();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("corpus")
  void strictMempoolHonoursTheByConstructionOracle(AdversarialTx t) {
    byte[] cbor = t.cbor();
    String why = t.name() + " — " + t.note();

    // C8: no input may make admission throw (it must classify, not crash/hang/OOM).
    Mempool.Result relaxed =
        assertDoesNotThrow(() -> relaxed().admit(cbor), "relaxed admit must not throw: " + why);
    Mempool.Result full =
        assertDoesNotThrow(() -> full().admit(cbor), "full admit must not throw: " + why);

    switch (t.expect()) {
      case REJECT_ANY -> {
        assertInstanceOf(Mempool.Rejected.class, relaxed, "relaxed must REJECT " + why);
        assertInstanceOf(Mempool.Rejected.class, full, "full must REJECT " + why);
      }
      case REJECT_FULL_ONLY ->
          assertInstanceOf(Mempool.Rejected.class, full, "full must REJECT " + why);
      case ACCEPT -> {
        assertInstanceOf(Mempool.Accepted.class, relaxed, "relaxed must ACCEPT " + why);
        assertInstanceOf(Mempool.Accepted.class, full, "full must ACCEPT " + why);
      }
    }
  }
}
