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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * The {@code reg_drep_cert} (tag 16) carries an {@code anchor = [url, hash] / nil}. bean used to
 * drop it; Workstream E captures it onto {@link Cert.RegDRep} so the metadata archive can fetch +
 * verify the DRep's off-chain metadata. Positive: a present anchor is decoded with url + hash.
 * Negative: a nil anchor decodes to {@link java.util.Optional#empty()}.
 */
final class RegDRepAnchorDecodeTest {

  /**
   * A minimal tx body {0: inputs(empty), 1: outputs(empty), 2: fee, 4: [ [16, [0,hash], deposit,
   * anchor] ]}.
   */
  private static Transaction decode(boolean withAnchor, String url, byte[] anchorHash) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(170_000) // fee
            .writeUInt(4) // certificates
            .writeArrayHeader(1)
            .writeArrayHeader(4) // reg_drep_cert = [16, drep_credential, deposit, anchor]
            .writeUInt(16)
            .writeArrayHeader(2)
            .writeUInt(0) // key credential
            .writeBytes(new byte[28])
            .writeUInt(500_000_000L); // deposit
    if (withAnchor) {
      w.writeArrayHeader(2).writeText(url).writeBytes(anchorHash); // anchor = [url, hash]
    } else {
      w.writeNull(); // anchor / nil
    }
    return ConwayTx.decodeBody(w.toByteArray());
  }

  private static Cert.RegDRep regDRep(Transaction tx) {
    return tx.certificates().certs().stream()
        .filter(c -> c instanceof Cert.RegDRep)
        .map(c -> (Cert.RegDRep) c)
        .findFirst()
        .orElseThrow();
  }

  @Test
  void capturesTheRegistrationAnchor() {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) 0xAB);
    Cert.RegDRep reg = regDRep(decode(true, "https://drep.example/meta.json", hash));
    assertTrue(reg.anchor().isPresent(), "the reg_drep anchor is captured");
    assertEquals("https://drep.example/meta.json", reg.anchor().orElseThrow().url());
    assertArrayEquals(hash, reg.anchor().orElseThrow().hash());
  }

  @Test
  void nilAnchorDecodesToEmpty() {
    Cert.RegDRep reg = regDRep(decode(false, null, null));
    assertTrue(reg.anchor().isEmpty(), "a nil anchor decodes to empty");
  }
}
