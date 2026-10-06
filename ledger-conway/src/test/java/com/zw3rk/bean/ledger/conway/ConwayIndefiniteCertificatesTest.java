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

import static com.zw3rk.bean.ledger.conway.IndefHex.h28;
import static com.zw3rk.bean.ledger.conway.IndefHex.h32;
import static com.zw3rk.bean.ledger.conway.IndefHex.hex;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * CBD T2-B, certificates: {@code certificate}, {@code drep}, {@code relay} and {@code
 * pool_metadata} written as indefinite-length arrays.
 *
 * <p>cardano-ledger reads each with {@code decodeRecordSum} / {@code Summands} / {@code
 * decodeRecordNamed}, which accept both spellings at every decoder version: {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:719-779} ({@code ConwayTxCert}), {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/DRep.hs:90-109}, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:435-450} ({@code StakePoolRelay})
 * and {@code :631-633} ({@code PoolMetadata}), at {@code a8202cd7f3}. Mirrors dataset samples
 * {@code conway:certificate/valid/00001-3c454b125be2e776}, {@code conway:drep/valid}, {@code
 * conway:relay/valid} (hand-built bytes).
 *
 * <p>The fold re-readers ({@link StakeDelegationCerts}, {@link DelegationCerts}) carry their own
 * copy of the certificate reader. They must read exactly what {@link ConwayTx} reads, and must not
 * stop early without an error: a certificate they drop is lost sigma / governance state.
 */
class ConwayIndefiniteCertificatesTest {

  private static final String CRED = "82 00 " + h28("11"); // credential [0, key hash]
  private static final String POOL = h28("33");

  private static byte[] body(String... certs) {
    return hex(
        IndefHex.body(
            1,
            "80",
            "80",
            "04" + String.format("%02x", 0x80 + certs.length) + String.join("", certs)));
  }

  private static Cert only(String cert) {
    List<Cert> certs = ConwayTx.decodeBody(body(cert)).certificates().certs();
    assertEquals(1, certs.size());
    return certs.get(0);
  }

  @Test
  void indefiniteStakeRegistrationAndDelegationAreDecoded() {
    assertInstanceOf(Cert.RegStaking.class, only("9f 00 " + CRED + " ff"));
    assertInstanceOf(Cert.DelegStaking.class, only("9f 02 " + CRED + POOL + " ff"));
  }

  @Test
  void indefiniteRegDrepWithNilAnchorAndWithAnchorAreDecoded() {
    assertInstanceOf(Cert.RegDRep.class, only("9f 10 " + CRED + " 1a000f4240 f6 ff"));
    assertInstanceOf(
        Cert.RegDRep.class, only("9f 10 " + CRED + " 1a000f4240 82 61 75 " + h32("44") + " ff"));
  }

  @Test
  void indefiniteUpdateDrepAndResignDropTheirAnchorAndStayAligned() {
    List<Cert> certs =
        ConwayTx.decodeBody(
                body(
                    "9f 12 " + CRED + " f6 ff",
                    "9f 0f " + CRED + " f6 ff",
                    "9f 00 " + CRED + " ff"))
            .certificates()
            .certs();
    assertEquals(3, certs.size());
  }

  @Test
  void indefiniteDrepInsideACertificateIsDecoded() {
    Cert c = only("83 09 " + CRED + " 9f 00 " + h28("22") + " ff");
    assertInstanceOf(Cert.DelegStaking.class, c);
    assertInstanceOf(
        Cert.DRep.Cred.class, ((Cert.Delegatee.Vote) ((Cert.DelegStaking) c).delegatee()).drep());
    // always-abstain, [2], both spellings at once
    assertInstanceOf(Cert.DelegStaking.class, only("9f 09 " + CRED + " 9f 02 ff ff"));
  }

  @Test
  void aCertificateAfterAnIndefiniteOneIsKept() {
    assertEquals(
        2,
        ConwayTx.decodeBody(body("9f 00 " + CRED + " ff", "82 00 " + CRED))
            .certificates()
            .certs()
            .size());
  }

  @Test
  void definiteTwinsStillDecode() {
    assertInstanceOf(Cert.RegStaking.class, only("82 00 " + CRED));
    assertInstanceOf(Cert.DelegStaking.class, only("83 09 " + CRED + " 82 00 " + h28("22")));
  }

  @Test
  void indefiniteCertificateWithAnExcessTermOrNoBreakIsRefused() {
    assertThrows(RuntimeException.class, () -> body0("9f 00 " + CRED + " 00 ff"));
    assertThrows(RuntimeException.class, () -> body0("9f 00 " + CRED));
    assertThrows(RuntimeException.class, () -> body0("83 09 " + CRED + " 9f 02 00 ff"));
  }

  private static void body0(String cert) {
    ConwayTx.decodeBody(body(cert));
  }

  /** A pool_registration whose relay and metadata are indefinite arrays. */
  private static final String POOL_REG =
      "8a 03 "
          + POOL
          + h32("55")
          + "00 00 d81e 82 01 02 581d e0"
          + "66".repeat(28)
          + " 81 "
          + h28("77")
          + " 81 9f 02 66 612e74657374 ff 9f 61 75 "
          + h32("88")
          + " ff";

  @Test
  void indefiniteRelayAndPoolMetadataAreDecoded() {
    Cert.PoolRegister p = assertInstanceOf(Cert.PoolRegister.class, only(POOL_REG));
    assertEquals(List.of("a.test"), p.relays());
    assertEquals("u", p.metadata().url());
  }

  @Test
  void relayOfEveryVariantInEitherSpelling() {
    for (String relay :
        List.of(
            "9f 00 f6 f6 f6 ff", // single_host_addr, all nil
            "84 00 f6 f6 f6",
            "9f 01 f6 66 612e74657374 ff", // single_host_name
            "83 01 f6 66 612e74657374",
            "9f 02 66 612e74657374 ff", // multi_host_name
            "82 02 66 612e74657374")) {
      String reg = POOL_REG.replace("81 9f 02 66 612e74657374 ff", "81 " + relay);
      assertInstanceOf(Cert.PoolRegister.class, only(reg), relay);
    }
  }

  // ---- the fold re-readers ----

  /** {@code {4: [cert...]}} only: the fold readers ignore every other key. */
  private static byte[] certsOnly(String... certs) {
    return hex("a1 04", String.format("%02x", 0x80 + certs.length), String.join("", certs));
  }

  @Test
  void stakeFoldReaderKeepsEveryCertificateAroundAnIndefiniteOne() {
    StakeDelegationCerts.TxStakeCerts t =
        StakeDelegationCerts.fromTxBody(
            certsOnly("9f 02 " + CRED + POOL + " ff", "83 02 " + CRED + POOL));
    assertEquals(2, t.poolDelegations().size());
  }

  @Test
  void stakeFoldReaderReadsIndefinitePoolRegistrationRelayAndMetadata() {
    StakeDelegationCerts.TxStakeCerts t =
        StakeDelegationCerts.fromTxBody(certsOnly(POOL_REG, "82 00 " + CRED));
    assertEquals(1, t.poolRegistrations().size());
    assertEquals(1, t.stakeRegistrations().size());
    // ... and an indefinite pool_registration whose optional metadata is last before the break
    String indef =
        "9f 03 "
            + POOL
            + h32("55")
            + "00 00 d81e 82 01 02 581d e0"
            + "66".repeat(28)
            + " 81 "
            + h28("77")
            + " 80 f6 ff";
    assertEquals(
        1,
        StakeDelegationCerts.fromTxBody(certsOnly(indef, "82 00 " + CRED))
            .poolRegistrations()
            .size());
  }

  @Test
  void stakeFoldReaderReadsAnIndefiniteDrepInsideVoteDelegation() {
    StakeDelegationCerts.TxStakeCerts t =
        StakeDelegationCerts.fromTxBody(
            certsOnly("9f 0a " + CRED + POOL + " 9f 00 " + h28("22") + " ff ff", "82 00 " + CRED));
    assertEquals(1, t.poolDelegations().size());
    assertEquals(1, t.stakeRegistrations().size());
  }

  @Test
  void delegationFoldReaderKeepsEveryCertificateAroundAnIndefiniteOne() {
    DelegationCerts.TxDelegations t =
        DelegationCerts.fromTxBody(
            certsOnly(
                "9f 09 " + CRED + " 9f 00 " + h28("22") + " ff ff", "83 09 " + CRED + " 9f 02 ff"));
    assertEquals(2, t.voteDelegations().size());
  }

  @Test
  void foldReadersRefuseABodyWithBytesAfterTheMap() {
    byte[] withTrailer = hex("a1 04 81 82 00 " + CRED + " 00");
    assertThrows(RuntimeException.class, () -> StakeDelegationCerts.fromTxBody(withTrailer));
    assertThrows(RuntimeException.class, () -> DelegationCerts.fromTxBody(withTrailer));
  }

  @Test
  void foldReadersStillReadABodyWithNoTrailer() {
    byte[] ok = hex("a1 04 81 82 00 " + CRED);
    assertEquals(1, StakeDelegationCerts.fromTxBody(ok).stakeRegistrations().size());
    assertTrue(DelegationCerts.fromTxBody(ok).voteDelegations().isEmpty());
  }
}
