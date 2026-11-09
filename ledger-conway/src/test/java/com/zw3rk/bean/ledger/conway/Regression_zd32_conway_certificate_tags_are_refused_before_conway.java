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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bodyWith;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.keyCredential;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ZD32: certificate tags 7 to 18 are Conway's. Before Conway a certificate is a {@code
 * ShelleyTxCert}, whose decoder reads the tags 0 to 6 and fails on any other ({@code x -> invalidKey
 * x}, cardano-ledger {@code 9df9f98c}, {@code Shelley/TxCert.hs:524-536}). The shared certificate
 * switch gated tags 5, 6 and 19 by era but not 7 to 18, so a pre-Conway body carrying one decoded
 * and reached the replay folds.
 */
final class Regression_zd32_conway_certificate_tags_are_refused_before_conway {

  private static final byte[] COIN = hex("1a001e8480");

  /** A representative of each shape: reg, vote_deleg, reg_drep, and the two-credential ones. */
  private static final List<byte[]> CONWAY_CERTS =
      List.of(
          cat(hex("83" + "07"), keyCredential(), COIN), // reg_cert
          cat(hex("83" + "08"), keyCredential(), COIN), // unreg_cert
          cat(hex("83" + "09"), keyCredential(), hex("8102")), // vote_deleg_cert (abstain)
          cat(hex("84" + "10"), keyCredential(), COIN, hex("f6")), // reg_drep_cert
          cat(hex("83" + "11"), keyCredential(), COIN), // unreg_drep_cert
          cat(hex("83" + "12"), keyCredential(), hex("f6"))); // update_drep_cert

  private static byte[] body(byte[] cert) {
    return bodyWith(4, cat(hex("81"), cert));
  }

  /** (−) Each Conway tag is refused in a pre-Conway body, at the pre-Conway decoder version. */
  @Test
  void conwayTagsAreRefusedBeforeConway() {
    for (byte[] cert : CONWAY_CERTS) {
      byte[] body = body(cert);
      assertThrows(
          RuntimeException.class,
          () -> ConwayTx.decodeBody(body, true, ConwayTx.BodyLevel.TOP_LEVEL, 9),
          "tag " + (cert[1] & 0xFF));
      assertThrows(
          RuntimeException.class,
          () -> ConwayTx.decodeBody(body, true, ConwayTx.BodyLevel.TOP_LEVEL),
          "lenient, tag " + (cert[1] & 0xFF));
    }
  }

  /** (+) The same bodies decode as Conway. */
  @Test
  void conwayTagsDecodeInConway() {
    for (byte[] cert : CONWAY_CERTS) {
      byte[] body = body(cert);
      assertDoesNotThrow(
          () -> ConwayTx.decodeBody(body, false, ConwayTx.BodyLevel.TOP_LEVEL, 9),
          "tag " + (cert[1] & 0xFF));
    }
  }

  /** (+) Tags 0 to 2 are Shelley's and keep decoding before Conway. */
  @Test
  void shelleyTagsStillDecodeBeforeConway() {
    byte[] registration = body(cat(hex("82" + "00"), keyCredential()));
    assertDoesNotThrow(
        () -> ConwayTx.decodeBody(registration, true, ConwayTx.BodyLevel.TOP_LEVEL, 9));
  }
}
