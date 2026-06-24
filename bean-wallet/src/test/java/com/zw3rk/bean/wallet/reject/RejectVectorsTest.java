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
package com.zw3rk.bean.wallet.reject;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.era.Era;
import java.lang.foreign.MemorySegment;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Offline spec for {@link RejectVectors}: the manufactured-invalid genTx bytes are well-formed
 * Conway {@code [eraIndex, tx]} GenTxes (so a stock node decodes them and rejects on a <i>rule</i>,
 * not at the wire). The live differential ({@link RejectDifferentialMain}) needs a node; this just
 * locks the encoding so the build is exercised in CI.
 */
final class RejectVectorsTest {

  @Test
  void buildsTheRepresentativeRejectSubset() {
    List<RejectVectors.Vector> vectors = RejectVectors.all();
    assertEquals(6, vectors.size(), "the representative reject subset");
    // Each rule class the corpus is built to violate is present (the verdict the devnet node
    // actually emits may coalesce to a UTXO-rule reject — see RejectVectors.all() — but the vector
    // name is the stable identifier of the rule it targets).
    for (String name :
        List.of(
            "phase1/InputSetEmptyUTxO",
            "phase1/BadInputsUTxO",
            "phase1/FeeTooSmallUTxO",
            "phase1/MissingVKeyWitnessesUTXOW",
            "phase1/ValueNotConservedUTxO",
            "malformed/OversizedTx")) {
      assertTrue(
          vectors.stream().anyMatch(v -> v.name().equals(name)), name + " vector present");
    }
  }

  @Test
  void everyVectorHasAStableNameAndExpectedVerdict() {
    for (RejectVectors.Vector v : RejectVectors.all()) {
      assertTrue(v.name() != null && !v.name().isBlank(), "vector has a name");
      assertTrue(
          v.expectedNodeVerdict() != null && !v.expectedNodeVerdict().isBlank(),
          v.name() + ": vector has an expected-verdict label");
    }
  }

  @Test
  void everyVectorIsAWellFormedConwayGenTx() {
    for (RejectVectors.Vector v : RejectVectors.all()) {
      assertTrue(v.genTx().length > 0, v.name() + ": non-empty genTx");
      CborReader r = new CborReader(MemorySegment.ofArray(v.genTx()));
      assertEquals(2, r.readArrayHeader(), v.name() + ": GenTx is [eraIndex, #6.24(tx)]");
      assertEquals(
          Era.CONWAY.telescopeIndex(), r.readUInt(), v.name() + ": era index is Conway (6)");
      // The era tx is CBOR-in-CBOR (tag 24) wrapped — what a stock node's decoder requires.
      MemorySegment inner = r.readCborInCbor();
      CborReader tx = new CborReader(inner);
      assertEquals(
          4, tx.readArrayHeader(), v.name() + ": tx is [body, witnessSet, isValid, auxiliary]");
      assertTrue(tx.readMapHeader() >= 3, v.name() + ": tx body has inputs/outputs/fee");
    }
  }

  @Test
  void theConstructorDefensivelyCopiesTheInput() {
    // Per the codebase convention: clone on input (so a later mutation of the caller's array can't
    // change the stored vector); the accessor returns the reference (warned in Javadoc).
    byte[] raw = {1, 2, 3};
    RejectVectors.Vector v = new RejectVectors.Vector("t", "T", raw);
    raw[0] = (byte) 0xFF;
    assertEquals(1, v.genTx()[0], "constructor defensively copied the input array");
  }
}
