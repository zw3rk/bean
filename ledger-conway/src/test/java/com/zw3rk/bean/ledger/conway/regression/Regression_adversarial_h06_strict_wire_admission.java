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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.StrictWireValidation;
import org.junit.jupiter.api.Test;

/** H-06: source-verified raw-wire checks are owner-gated and default off at admission. */
final class Regression_adversarial_h06_strict_wire_admission {

  @Test
  void defaultOffStillRejectsZeroDonation() {
    // ConwayTx.decodeBody enforces decodePositiveCoin (donation > 0) unconditionally on the
    // verdict path, as cardano-node's body decoder does, so the gate's default-off posture no
    // longer admits a zero donation; default-off preservation is covered by
    // defaultOffStillAcceptsTheThreeElementPrototypeEnvelope below.
    assertFalse(StrictWireValidation.enforcementConfigured());
    Mempool mempool = Mempool.witnessesValid(1 << 20);

    assertInstanceOf(
        Mempool.Rejected.class,
        mempool.admit(standaloneDonation(0, 4)),
        "the verdict body decoder rejects a zero donation unconditionally");
  }

  @Test
  void explicitPropertyIsSampledAtMempoolConstruction() {
    String key = StrictWireValidation.ENFORCE_PROPERTY;
    String previous = System.getProperty(key);
    try {
      System.setProperty(key, "true");
      Mempool mempool = Mempool.witnessesValid(1 << 20);

      Mempool.Rejected rejected =
          assertInstanceOf(Mempool.Rejected.class, mempool.admit(standaloneDonation(0, 5)));
      assertTrue(rejected.reason().contains("strict wire validation"), rejected.reason());
    } finally {
      if (previous == null) {
        System.clearProperty(key);
      } else {
        System.setProperty(key, previous);
      }
    }
  }

  @Test
  void enabledGateRejectsBeforeLenientWireNormalization() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.setStrictWireEnforce(true);

    Mempool.Rejected rejected =
        assertInstanceOf(Mempool.Rejected.class, mempool.admit(standaloneDonation(0, 5)));

    assertTrue(
        rejected.reason().contains("strict wire validation"),
        "the raw arity/donation defect must be rejected by the owner-gated wire boundary: "
            + rejected.reason());
  }

  @Test
  void enabledGateKeepsAValidConwaySubmissionLive() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.setStrictWireEnforce(true);

    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(standaloneDonation(1, 4)),
        "a valid positive donation in the exact Conway envelope remains admissible");
  }

  @Test
  void enabledConwayGateRejectsAThreeElementDijkstraEnvelope() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.setStrictWireEnforce(true);

    Mempool.Rejected rejected =
        assertInstanceOf(Mempool.Rejected.class, mempool.admit(threeElementDonation(1)));
    assertTrue(rejected.reason().contains("strict wire validation"), rejected.reason());
  }

  @Test
  void defaultOffStillAcceptsTheThreeElementPrototypeEnvelope() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(threeElementDonation(1)));
  }

  /**
   * Minimal standalone Conway tx; {@code declaredArity=5} deliberately over-declares four terms.
   */
  private static byte[] standaloneDonation(long donation, int declaredArity) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(22)
            .writeUInt(donation)
            .toByteArray();
    byte[] witnesses = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(declaredArity)
        .writeEncoded(body)
        .writeEncoded(witnesses)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] threeElementDonation(long donation) {
    byte[] four = standaloneDonation(donation, 4);
    com.zw3rk.bean.cbor.CborReader reader =
        new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(four));
    reader.readArrayHeader();
    byte[] body =
        reader.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    byte[] witnesses =
        reader.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(body)
        .writeEncoded(witnesses)
        .writeNull()
        .toByteArray();
  }
}
