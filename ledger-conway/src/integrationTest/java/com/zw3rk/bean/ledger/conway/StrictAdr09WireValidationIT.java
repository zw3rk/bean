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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.RejectDifferentialHarness.Check;
import com.zw3rk.bean.ledger.conway.RejectDifferentialHarness.Result;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Settled-history reject differential for ADR-09 TxOut and auxiliary-data wire checks. The
 * missing-address output was originally lenient-accepted and flagged by the monitor; since
 * 36f4fb64e ("close the Babbage+ TxOut map — required keys 0/1") the production decoder rejects it
 * itself ({@code ConwayOutputCodec.decodeOutput}), superseding the monitor for that input.
 */
final class StrictAdr09WireValidationIT {

  private static final List<Check> CHECKS =
      List.of(
          Check.of(StrictTxOutWireCheck.ID, StrictTxOutWireCheck::inspect),
          Check.ofWire(
              StrictAuxiliaryDataCheck.ID,
              (body, ignoredWitnesses, auxiliaryData) ->
                  StrictAuxiliaryDataCheck.inspect(body, auxiliaryData)));

  @Test
  @Timeout(60)
  void zeroDivergencesOverTheVendoredSettledBlock() throws IOException {
    Result result =
        RejectDifferentialHarness.runConwayBlocks(
            List.of(readResource("/corpus/preview-conway-block-txs.cbor")), CHECKS);

    System.out.printf(
        "[reject-diff ADR09] vendored: conwayBlocks=%d bodies=%d lenientRejected=%d"
            + " divergences=%d%n",
        result.conwayBlocksSeen(),
        result.bodiesSeen(),
        result.lenientRejectedBodies(),
        result.divergences().size());
    assertTrue(result.conwayBlocksSeen() > 0, "the fixture contains a Conway block");
    assertTrue(result.bodiesSeen() > 0, "the fixture contains a settled transaction");
    assertEquals(
        List.of(),
        result.divergences(),
        "ADR-09 checks must not reject any transaction in the settled fixture");
  }

  @Test
  @Timeout(60)
  void aTxOutMissingItsAddressIsRejectedByTheDecoder() {
    byte[] output = new CborWriter().writeMapHeader(1).writeUInt(1).writeUInt(1).toByteArray();
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(output)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();

    Result result = RejectDifferentialHarness.runBodies(List.of(body), CHECKS);

    assertEquals(0, result.bodiesSeen(), "the production decoder rejects the body");
    assertEquals(1, result.lenientRejectedBodies());
    assertEquals(0, result.divergenceCount(StrictTxOutWireCheck.ID));
    assertEquals(0, result.divergenceCount(StrictAuxiliaryDataCheck.ID));
    // Non-vacuity of the check itself, independent of the decoder.
    assertThrows(RuntimeException.class, () -> StrictTxOutWireCheck.inspect(body));
  }

  private static byte[] readResource(String path) throws IOException {
    try (InputStream in = StrictAdr09WireValidationIT.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("classpath resource not found: " + path);
      }
      return in.readAllBytes();
    }
  }
}
