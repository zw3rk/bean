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
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * A pool-registration cert's {@code pool_metadata = [url, hash] / null} — the SMASH pointer — is
 * decoded onto {@link Cert.PoolRegister} (previously skipped). Rules 4/8.
 */
final class PoolMetadataDecodeTest {

  private static final String URL = "https://pool.example/metadata.json";

  @Test
  void decodesPoolMetadataAnchor() {
    Cert.PoolRegister reg = registerCert(metadataField(URL, fill(32, 0xCC)));
    assertEquals(URL, reg.metadata().url(), "metadata url retained");
    assertArrayEquals(fill(32, 0xCC), reg.metadata().hash(), "metadata hash retained");
  }

  @Test
  void nullPoolMetadataLeavesNoAnchor() {
    Cert.PoolRegister reg = registerCert(new CborWriter().writeNull().toByteArray());
    assertNull(reg.metadata(), "no metadata pointer when the cert carries null");
  }

  /** The {@code pool_metadata} field bytes: {@code [url, hash]}. */
  private static byte[] metadataField(String url, byte[] hash) {
    return new CborWriter().writeArrayHeader(2).writeText(url).writeBytes(hash).toByteArray();
  }

  /**
   * Decode a standalone tx whose only cert is a pool_registration with the given metadata field.
   */
  private static Cert.PoolRegister registerCert(byte[] metadataField) {
    byte[] rewardAcct = new byte[29];
    rewardAcct[0] = (byte) 0xE1;
    Arrays.fill(rewardAcct, 1, 29, (byte) 0x44);
    byte[] cert =
        new CborWriter()
            .writeArrayHeader(10)
            .writeUInt(3) // pool_registration
            .writeBytes(fill(28, 0xAA)) // operator
            .writeBytes(fill(32, 0xBB)) // vrf
            .writeUInt(1_000_000L)
            .writeUInt(340L) // pledge, cost
            .writeTag(30)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeUInt(50) // margin
            .writeBytes(rewardAcct)
            .writeArrayHeader(1)
            .writeBytes(fill(28, 0x88)) // pool_owners
            .writeArrayHeader(0) // relays
            .writeEncoded(metadataField) // pool_metadata
            .toByteArray();
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(fill(32, 0x0A))
            .writeUInt(0) // inputs
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(1_000) // outputs
            .writeUInt(2)
            .writeUInt(0) // fee
            .writeUInt(4)
            .writeArrayHeader(1)
            .writeEncoded(cert) // certs
            .toByteArray();
    return ConwayTx.decodeBody(body).certificates().certs().stream()
        .filter(Cert.PoolRegister.class::isInstance)
        .map(Cert.PoolRegister.class::cast)
        .findFirst()
        .orElseThrow();
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
