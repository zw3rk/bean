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
 * CBD T2-B: arity and break strictness of the certificate records, where an indefinite-length
 * spelling was newly readable and a definite header of the wrong arity must stay refused.
 *
 * <ul>
 *   <li>{@code drep}: {@code decodeRecordSum "DRep"} / {@code Summands "DRep"} ({@code
 *       libs/cardano-ledger-core/src/Cardano/Ledger/DRep.hs:90-109}, {@code a8202cd7f3}) checks the
 *       arity of the variant ({@code matchSize}): {@code [0, hash]} and {@code [1, hash]} are 2,
 *       {@code [2]} and {@code [3]} are 1;
 *   <li>{@code reg_drep_cert}: size 4 with {@code decodeNullStrictMaybe} for the anchor ({@code
 *       eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:752-756}), so the indefinite spelling
 *       always carries the anchor slot before the break;
 *   <li>{@code relay}: an unknown tag is {@code invalidKey} ({@code
 *       libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:450});
 *   <li>the fold re-reader's tag-19 path ends its record at the break and must stay aligned for
 *       the certificate that follows.
 * </ul>
 *
 * Hand-built bytes; mirrors dataset samples {@code conway:drep}, {@code conway:certificate} and
 * {@code conway:relay}.
 */
class ConwayRecordStrictnessTest {

  private static final String CRED = "82 00 " + h28("11");
  private static final String POOL = h28("33");

  private static byte[] body(String... certs) {
    return hex(
        IndefHex.body(
            1,
            "80",
            "80",
            "04" + String.format("%02x", 0x80 + certs.length) + String.join("", certs)));
  }

  private static List<Cert> certs(String... certs) {
    return ConwayTx.decodeBody(body(certs)).certificates().certs();
  }

  // ---- drep: the definite arity is the variant's ----

  @Test
  void aDrepWithADefiniteHeaderOfTheWrongArityIsRefused() {
    assertThrows(RuntimeException.class, () -> certs("83 09 " + CRED + " 82 02 00")); // [2, 0]
    assertThrows(RuntimeException.class, () -> certs("83 09 " + CRED + " 82 03 00")); // [3, 0]
    assertThrows(
        RuntimeException.class,
        () -> certs("83 09 " + CRED + " 83 00 " + h28("22") + " 00")); // [0, hash, 0]
    assertThrows(RuntimeException.class, () -> certs("83 09 " + CRED + " 81 00")); // [0]
  }

  @Test
  void aDrepOfTheRightArityIsReadInBothSpellings() {
    for (String drep :
        List.of(
            "82 00 " + h28("22"),
            "9f 00 " + h28("22") + " ff",
            "81 02",
            "9f 02 ff",
            "81 03",
            "9f 03 ff")) {
      assertEquals(1, certs("83 09 " + CRED + " " + drep).size(), drep);
    }
  }

  @Test
  void anIndefiniteDrepWithAnExcessTermIsRefused() {
    assertThrows(RuntimeException.class, () -> certs("83 09 " + CRED + " 9f 02 00 ff"));
  }

  // ---- reg_drep_cert: the anchor slot is part of the indefinite record ----

  @Test
  void anIndefiniteRegDrepWithoutItsAnchorSlotIsRefused() {
    assertThrows(RuntimeException.class, () -> certs("9f 10 " + CRED + " 1a000f4240 ff"));
  }

  @Test
  void anIndefiniteRegDrepWithANilOrARealAnchorIsRead() {
    assertInstanceOf(Cert.RegDRep.class, certs("9f 10 " + CRED + " 1a000f4240 f6 ff").get(0));
    assertInstanceOf(
        Cert.RegDRep.class,
        certs("9f 10 " + CRED + " 1a000f4240 82 61 75 " + h32("44") + " ff").get(0));
    // the definite twin
    assertInstanceOf(Cert.RegDRep.class, certs("84 10 " + CRED + " 1a000f4240 f6").get(0));
  }

  // ---- relay: an unknown tag is refused in the indefinite spelling ----

  private static final String POOL_REG =
      "8a 03 "
          + POOL
          + h32("55")
          + "00 00 d81e 82 01 02 581d e0"
          + "66".repeat(28)
          + " 81 "
          + h28("77")
          + " 81 RELAY f6";

  @Test
  void anUnknownRelayTagInAnIndefiniteRecordIsRefused() {
    assertThrows(
        RuntimeException.class, () -> certs(POOL_REG.replace("RELAY", "9f 07 f6 ff")));
    assertThrows(
        RuntimeException.class, () -> certs(POOL_REG.replace("RELAY", "9f 07 ff")));
  }

  @Test
  void aKnownRelayStillReadsInBothSpellings() {
    for (String relay : List.of("9f 02 66 612e74657374 ff", "82 02 66 612e74657374")) {
      Cert.PoolRegister p =
          assertInstanceOf(Cert.PoolRegister.class, certs(POOL_REG.replace("RELAY", relay)).get(0));
      assertEquals(List.of("a.test"), p.relays());
    }
  }

  // ---- the fold re-reader, tag 19, followed by a second certificate ----

  private static final String BLS_KEY = "5860" + "aa".repeat(96);
  private static final String BLS_PROOF = "5830" + "bb".repeat(48);

  @Test
  void theFoldReaderEndsAnIndefiniteTag19RecordAtItsBreakAndKeepsTheNextCertificate() {
    byte[] twoCerts =
        hex("a1 04 82 9f 13 ", POOL, BLS_KEY, BLS_PROOF, " ff 83 04 ", POOL, " 05");
    StakeDelegationCerts.TxStakeCerts t = StakeDelegationCerts.fromTxBody(twoCerts);
    assertEquals(1, t.poolRetirements().size(), "the certificate after the tag-19 record is kept");
    assertEquals(2, t.ordered().size(), "tag 19 and the retirement, in wire order");
    assertTrue(t.ordered().get(0) instanceof StakeDelegationCerts.LeiosKeyRegistration);
    // the definite twin
    byte[] definite = hex("a1 04 82 84 13 ", POOL, BLS_KEY, BLS_PROOF, " 83 04 ", POOL, " 05");
    assertEquals(1, StakeDelegationCerts.fromTxBody(definite).poolRetirements().size());
  }
}
