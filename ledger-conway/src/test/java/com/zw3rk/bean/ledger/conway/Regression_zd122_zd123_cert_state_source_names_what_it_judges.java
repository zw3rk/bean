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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * ZD122 and ZD123: {@link CertStateSource} projects the parent state a validator judges a
 * transaction against, and a credential or pool it is not asked about reads as unregistered. Its
 * pool projection omitted the pool of a {@code bls_key_registration_cert} (tag 19), so a pool
 * registered at the tip was judged unregistered and a valid certificate rejected; its credential
 * projection omitted the DRep of an {@code update_drep_cert}, which {@code
 * LedgerValidator.requireDRepRegistrations} judges against the DRep registrations.
 */
final class Regression_zd122_zd123_cert_state_source_names_what_it_judges {

  private static final byte[] POOL = filled(28, 0x61);
  private static final Credential DREP = Credential.keyHash(filled(28, 0x72));

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction txWith(Cert... certs) {
    return new Transaction(
        filled(32, 0x5A),
        List.of(new Transaction.Input(filled(32, 1), 0)),
        List.of(),
        0,
        0,
        0,
        new Certificates(0, 0, false, 0, 0, List.of(certs)),
        Transaction.Collateral.NONE);
  }

  /** (−) ZD122: the pool of a tag-19 certificate is requested. */
  @Test
  void theBlsKeyRegistrationNamesItsPool() {
    Transaction tx =
        txWith(new Cert.LeiosKeyRegister(POOL, filled(48, 1), filled(96, 2)));
    assertEquals(
        Set.of(HexFormat.of().formatHex(POOL)), CertStateSource.poolIdsFor(List.of(tx)));
  }

  /** (−) ZD123: the DRep of an update_drep certificate is requested. */
  @Test
  void theUpdateDRepNamesItsDRep() {
    Transaction tx = txWith(new Cert.UpdateDRep(DREP, Optional.empty()));
    assertTrue(CertStateSource.credentialsFor(List.of(tx)).contains(DREP));
    assertEquals(Set.of(DREP), CertStateSource.credentialsFor(List.of(tx)));
  }

  /** (+) A certificate that names no pool or DRep still requests nothing. */
  @Test
  void aTransactionWithoutCertificatesRequestsNothing() {
    Transaction tx = txWith();
    assertTrue(CertStateSource.poolIdsFor(List.of(tx)).isEmpty());
    assertTrue(CertStateSource.credentialsFor(List.of(tx)).isEmpty());
  }
}
