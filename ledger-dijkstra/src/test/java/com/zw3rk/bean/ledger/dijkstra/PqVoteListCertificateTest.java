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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.crypto.pq.PqSignatures;
import com.zw3rk.bean.network.protocols.leios.PqVoteListCert;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Dijkstra FN-DSA-512 vote-list certificates: encode/decode/verify in signer order,
 * byte-identical to the network-protocols codec, gated on {@code PqConfig.active()}.
 */
final class PqVoteListCertificateTest {

  private static byte[] seed32(byte fill) {
    byte[] seed = new byte[32];
    java.util.Arrays.fill(seed, fill);
    return seed;
  }

  private static PqConfig enabled() {
    return new PqConfig(true, seed32((byte) 9), PqAlgId.SUM6_KES_FN_DSA_512, false);
  }

  private static byte[] fnSign(byte seedFill, byte[] msg) {
    return PqSignatures.signObject(PqAlgId.FN_DSA_512, seed32(seedFill), msg);
  }

  private static byte[] fnPk(byte seedFill) {
    return PqSignatures.publicKeyObject(PqAlgId.FN_DSA_512, seed32(seedFill));
  }

  @Test
  void encodeDecodeVerifyRoundTrips() {
    byte[] msg = seed32((byte) 0x51);
    List<byte[]> sigs = List.of(fnSign((byte) 0x61, msg), fnSign((byte) 0x62, msg));
    byte[] cert = PqVoteListCertificate.encode(sigs);
    assertTrue(PqVoteListCertificate.isVoteListObject(cert));
    List<byte[]> decoded = PqVoteListCertificate.decodeSigs(cert);
    assertEquals(2, decoded.size());
    assertArrayEquals(sigs.get(0), decoded.get(0));
    assertArrayEquals(sigs.get(1), decoded.get(1));
    List<byte[]> pks = List.of(fnPk((byte) 0x61), fnPk((byte) 0x62));
    assertTrue(PqVoteListCertificate.verify(cert, pks, msg, enabled()));
  }

  @Test
  void byteIdenticalToTheNetworkProtocolsCodec() {
    byte[] msg = seed32((byte) 0x52);
    List<byte[]> sigs = List.of(fnSign((byte) 0x63, msg), fnSign((byte) 0x64, msg));
    assertArrayEquals(
        PqVoteListCert.encode(sigs), PqVoteListCertificate.encode(sigs));
    byte[] cert = PqVoteListCertificate.encode(sigs);
    assertArrayEquals(sigs.get(1), PqVoteListCert.decodeSigs(cert).get(1));
  }

  @Test
  void tamperedEntryFailsVerification() {
    byte[] msg = seed32((byte) 0x53);
    byte[] cert =
        PqVoteListCertificate.encode(
            List.of(fnSign((byte) 0x65, msg), fnSign((byte) 0x66, msg)));
    byte[] bad = cert.clone();
    bad[bad.length - 1] ^= 1;
    List<byte[]> pks = List.of(fnPk((byte) 0x65), fnPk((byte) 0x66));
    assertFalse(PqVoteListCertificate.verify(bad, pks, msg, enabled()));
    assertFalse(
        PqVoteListCertificate.verify(
            cert, pks, seed32((byte) 0x54), enabled()));
  }

  @Test
  void countMismatchFailsVerification() {
    byte[] msg = seed32((byte) 0x55);
    byte[] cert = PqVoteListCertificate.encode(List.of(fnSign((byte) 0x67, msg)));
    assertFalse(
        PqVoteListCertificate.verify(
            cert, List.of(fnPk((byte) 0x67), fnPk((byte) 0x68)), msg, enabled()));
  }

  @Test
  void nonFnEntryIsRefusedAtEncode() {
    byte[] msg = seed32((byte) 0x56);
    byte[] mlSig = PqSignatures.signObject(PqAlgId.ML_DSA_44, seed32((byte) 0x69), msg);
    assertThrows(
        IllegalArgumentException.class,
        () -> PqVoteListCertificate.encode(List.of(mlSig)));
  }

  @Test
  void malformedStrideIsRefusedAtDecode() {
    byte[] cert = PqVoteListCertificate.encode(List.of(fnSign((byte) 0x6a, seed32((byte) 1))));
    byte[] truncated = java.util.Arrays.copyOf(cert, cert.length - 10);
    assertThrows(
        IllegalArgumentException.class, () -> PqVoteListCertificate.decodeSigs(truncated));
  }

  @Test
  void gateIsolation() {
    byte[] msg = seed32((byte) 0x57);
    byte[] cert = PqVoteListCertificate.encode(List.of(fnSign((byte) 0x6b, msg)));
    IllegalArgumentException off =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                PqVoteListCertificate.verify(
                    cert, List.of(fnPk((byte) 0x6b)), msg, PqConfig.disabled()));
    assertEquals(PqConfig.ERR_NOT_ENABLED.getMessage(), off.getMessage());

    byte[] blsSized = new byte[48];
    IllegalArgumentException legacy =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                PqVoteListCertificate.verify(
                    blsSized, List.of(fnPk((byte) 0x6b)), msg, enabled()));
    assertEquals(PqConfig.ERR_LEGACY_REJECTED.getMessage(), legacy.getMessage());
  }
}
