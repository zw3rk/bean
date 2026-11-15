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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * PLT37-1: pre-Conway {@code genesis_key_delegation} (tag 5) and {@code move_instantaneous_rewards}
 * (tag 6) are decoded to {@link Cert.GenesisDelegCert} / {@link Cert.MirCert} entries (not
 * skipped), preserving certificate positions for Plutus V1/V2 {@code txInfoDCert}; V3 rejects them
 * since tags 5/6 do not exist in Conway.
 */
final class Plt37_1GenesisMirCertTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** [5, genesishash, genesis_delegate_hash, vrf_keyhash]. */
  private static void writeGenesisDeleg(CborWriter w) {
    w.writeArrayHeader(4)
        .writeUInt(5)
        .writeBytes(filled(28, 0x51))
        .writeBytes(filled(28, 0x52))
        .writeBytes(filled(32, 0x53));
  }

  /** [6, [pot, distribution]] with a reserves pot and empty distribution. */
  private static void writeMir(CborWriter w) {
    w.writeArrayHeader(2).writeUInt(6);
    w.writeArrayHeader(2).writeUInt(0).writeMapHeader(0);
  }

  /** [0, [key, keyhash]] — a bare stake registration. */
  private static void writeRegStaking(CborWriter w) {
    w.writeArrayHeader(2).writeUInt(0);
    w.writeArrayHeader(2).writeUInt(0).writeBytes(filled(28, 0x61));
  }

  /** A pre-Conway tx_body {0, 1, 2, 4} with [genesis-deleg, mir, reg-staking] certificates. */
  private static byte[] preConwayBody() {
    CborWriter certs = new CborWriter().writeArrayHeader(3);
    writeGenesisDeleg(certs);
    writeMir(certs);
    writeRegStaking(certs);
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0xAB))
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
        .writeUInt(1)
        .writeUInt(1_000_000)
        .writeUInt(2)
        .writeUInt(170_000)
        .writeUInt(4)
        .writeEncoded(certs.toByteArray())
        .toByteArray();
  }

  @Test
  void decodesGenesisDelegAndMirAsPositionedCerts() {
    Transaction tx =
        ConwayTx.decodeBody(
            preConwayBody(), true, ConwayTx.BodyLevel.TOP_LEVEL, TxEnvelope.CONWAY_DECODER_VERSION);
    List<Cert> certs = tx.certificates().certs();
    assertEquals(3, certs.size(), "genesis-deleg and MIR are modelled, not skipped");
    assertInstanceOf(Cert.GenesisDelegCert.class, certs.get(0));
    assertInstanceOf(Cert.MirCert.class, certs.get(1));
    assertInstanceOf(Cert.RegStaking.class, certs.get(2), "later certs shift by two positions");
    assertEquals(1, tx.certificates().keyRegistrations());
    assertEquals(0L, tx.certificates().explicitDeposits(), "no deposit enters conservation");
    assertEquals(0L, tx.certificates().explicitRefunds(), "no refund enters conservation");
  }

  @Test
  void conwayRejectsGenesisDelegCert() {
    CborWriter certs = new CborWriter().writeTag(258).writeArrayHeader(1);
    writeGenesisDeleg(certs);
    byte[] body = preConwayBodyWithCerts(certs.toByteArray());
    assertThrows(
        IllegalStateException.class,
        () ->
            ConwayTx.decodeBody(
                body, false, ConwayTx.BodyLevel.TOP_LEVEL, TxEnvelope.CONWAY_DECODER_VERSION));
  }

  @Test
  void conwayRejectsMirCert() {
    CborWriter certs = new CborWriter().writeTag(258).writeArrayHeader(1);
    writeMir(certs);
    byte[] body = preConwayBodyWithCerts(certs.toByteArray());
    assertThrows(
        IllegalStateException.class,
        () ->
            ConwayTx.decodeBody(
                body, false, ConwayTx.BodyLevel.TOP_LEVEL, TxEnvelope.CONWAY_DECODER_VERSION));
  }

  private static byte[] preConwayBodyWithCerts(byte[] certs) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0xAB))
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
        .writeUInt(1)
        .writeUInt(1_000_000)
        .writeUInt(2)
        .writeUInt(170_000)
        .writeUInt(4)
        .writeEncoded(certs)
        .toByteArray();
  }

  @Test
  void v3RejectsGenesisDelegCert() {
    assertThrows(
        IllegalStateException.class,
        () -> ScriptContextBuilder.txCertV3(new Cert.GenesisDelegCert(), 10));
  }

  @Test
  void v3RejectsMirCert() {
    assertThrows(
        IllegalStateException.class, () -> ScriptContextBuilder.txCertV3(new Cert.MirCert(), 10));
  }

  @Test
  void v3StillEncodesConwayCerts() {
    // Control: a Conway registration still translates at PV 10 (bootstrap and post-bootstrap).
    Credential stake = Credential.keyHash(filled(28, 0x61));
    byte[] bootstrap =
        ScriptContextBuilder.txCertV3(new Cert.RegStaking(stake, OptionalLong.of(5)), 9);
    byte[] post = ScriptContextBuilder.txCertV3(new Cert.RegStaking(stake, OptionalLong.of(5)), 10);
    assertTrue(bootstrap.length > 0 && post.length > 0);
  }
}
