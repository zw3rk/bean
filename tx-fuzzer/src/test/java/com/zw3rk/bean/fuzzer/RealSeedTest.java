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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Mempool;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Exercises the real-on-chain-tx mutation seeds: the fuzzer mutates from genuine Preview-block
 * transactions (real certs, governance, multiasset, datums, witnesses), far richer than the
 * synthetic baseline.
 */
final class RealSeedTest {

  @Test
  void productionFuzzerUsesOnlyTheSupportedLedgerApi() {
    List<String> forbidden =
        Arrays.stream(ConwayTxFuzzer.class.getDeclaredMethods())
            .flatMap(method -> Arrays.stream(method.getParameterTypes()))
            .map(Class::getName)
            .filter(name -> name.startsWith("com.zw3rk.bean.ledger.conway."))
            .filter(name -> !name.startsWith("com.zw3rk.bean.ledger.conway.api."))
            .sorted()
            .toList();

    assertEquals(List.of(), forbidden);
  }

  @Test
  void realSeedsLoadAndDecode() {
    List<byte[]> seeds = ConwayTxFuzzer.realSeeds();
    assertFalse(seeds.isEmpty(), "real on-chain tx seeds must load from the bundled Conway block");
    for (byte[] seed : seeds) {
      // bean MUST parse real on-chain transactions — this is the reject-valid (C7) guard: it
      // confirms the hash-length hardening (txid/cert/multiasset) does not over-reject real data.
      assertDoesNotThrow(
          () -> ConwayTx.decodeTransaction(seed), "a real on-chain transaction failed to decode");
    }
  }

  @Test
  void realSeedRejectVectorsAreByConstructionRejected() {
    // HE-D5: targeted (known-verdict) mutations of REAL on-chain txs feed the reject discipline.
    // A real tx truncated mid-frame is no-longer-well-formed CBOR, so a strict decoder must reject.
    List<AdversarialTx> vectors = ConwayTxFuzzer.realSeedRejectVectors();
    assertFalse(
        vectors.isEmpty(), "real-seed reject vectors must be generated from the bundled block");
    for (AdversarialTx v : vectors) {
      assertEquals(AdversarialTx.Expect.REJECT_ANY, v.expect(), v.name());
      assertThrows(
          RuntimeException.class,
          () -> ConwayTx.decodeTransaction(v.cbor()),
          v.name() + " (a truncated real on-chain tx) must fail to decode");
    }
  }

  @Test
  void mutatingRealSeedsNeverCrashesAdmission() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    Random rng = new Random(20260619L);
    for (int i = 0; i < 1000; i++) {
      byte[] tx = ConwayTxFuzzer.randomSeedMutation(rng);
      assertDoesNotThrow(() -> mempool.admit(tx), "a mutated real on-chain tx crashed admission");
    }
  }
}
