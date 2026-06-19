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
import java.util.Random;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Assume;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.Size;

/**
 * Randomized fuzzing of the mempool admission path with jqwik's integrated shrinking — the
 * property-based complement to the deterministic {@link MempoolOracleTest}. The headline invariant
 * is the hardest one to satisfy and the one a fuzzer is built to break: <b>no input, however
 * malformed, may make {@code admit} misbehave</b> — it must always return a {@link Mempool.Result},
 * never throw (a thrown {@code Error} such as {@code StackOverflowError}/{@code OutOfMemoryError}
 * escaping admit's {@code catch(RuntimeException)} is the C8 crash/DoS class, and {@code admit} is
 * {@code synchronized} so one such input would wedge the whole mempool).
 */
class MempoolFuzzProperties {

  private static final long MAX_BYTES = 1 << 20;

  private static Mempool relaxed() {
    return Mempool.witnessesValid(MAX_BYTES);
  }

  private static Mempool full() {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(
        new Transaction.Input(TxTemplates.INPUT_ID, TxTemplates.INPUT_INDEX),
        UtxoEntry.ofCoin(TxTemplates.INPUT_COIN));
    return new Mempool(tip, new ProtocolParams(44, 155_381), 0, MAX_BYTES);
  }

  /**
   * Pure random bytes (any length up to 4 KiB) must never crash/hang admission — only be rejected.
   */
  @Property(tries = 3000)
  void rawGarbageNeverCrashesAdmission(@ForAll @Size(max = 4096) byte[] raw) {
    assertDoesNotThrow(() -> relaxed().admit(raw), "relaxed admit threw on raw bytes");
    assertDoesNotThrow(() -> full().admit(raw), "full admit threw on raw bytes");
  }

  /**
   * Structure-aware mutations (byte flips on a valid baseline, truncation, wrong-length witnesses,
   * garbage, and a deeply-nested CBOR bomb) must never crash/hang admission. The seed makes each
   * failing case reproducible; jqwik shrinks it.
   */
  @Property(tries = 4000)
  void structuredMutationsNeverCrashAdmission(@ForAll("mutationSeed") long seed) {
    byte[] tx = ConwayTxFuzzer.nextRandom(new Random(seed));
    assertDoesNotThrow(() -> relaxed().admit(tx), "relaxed admit threw on mutation seed " + seed);
    assertDoesNotThrow(() -> full().admit(tx), "full admit threw on mutation seed " + seed);
  }

  @Provide
  Arbitrary<Long> mutationSeed() {
    return Arbitraries.longs();
  }

  /**
   * Every wrong-length vkey witness must be rejected (the Dugite class, C1): a strict mempool must
   * never admit a tx whose Ed25519 key isn't 32 bytes or signature isn't 64. Covers the whole
   * length space around the valid shape.
   */
  @Property(tries = 1000)
  void wrongLengthWitnessAlwaysRejected(
      @ForAll @IntRange(min = 0, max = 48) int keyLen,
      @ForAll @IntRange(min = 0, max = 96) int sigLen) {
    Assume.that(keyLen != 32 || sigLen != 64); // the only valid lengths
    byte[] tx =
        TxTemplates.standalone(
            TxTemplates.validBody(TxTemplates.GOOD_FEE),
            TxTemplates.vkeyWits(
                TxTemplates.filled(keyLen, 0x22), TxTemplates.filled(sigLen, 0x11)),
            true,
            null);
    assertInstanceOf(
        Mempool.Rejected.class,
        relaxed().admit(tx),
        "wrong-length witness (vkey=" + keyLen + ", sig=" + sigLen + ") must be rejected");
  }
}
