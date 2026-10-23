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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * CON3-1: {@link NonSegregatedBlockBody#decode} and {@link ConwayBlockBody#decodeNonSegregated}
 * rejected every indefinite-length outer {@code block_body} array ({@code 0x9F ... 0xFF}) with
 * {@code "got an indefinite-length array"}, while upstream {@code cardano-ledger} ({@code
 * decodeRecordNamed}) and {@code FetchedBlockVerifier} accept the indefinite 3/4-element form. A
 * peer block in the Dijkstra era encoded that way passed {@code block_body_hash} verification but
 * was refused by {@code BlockValidator} — a block-adoption split.
 *
 * <p>Each adversarial case below fails pre-fix (throws) and passes post-fix; each control passes
 * both pre- and post-fix.
 */
final class Regression_con3_1_indefinite_block_body_outer_array {

  // definite w36: array(3)[array(0), nil, nil]
  private static final byte[] DEFINITE_W36_EMPTY =
      new byte[] {(byte) 0x83, (byte) 0x80, (byte) 0xF6, (byte) 0xF6};
  // indefinite w36: 9F array(0) nil nil FF
  private static final byte[] INDEFINITE_W36_EMPTY =
      new byte[] {(byte) 0x9F, (byte) 0x80, (byte) 0xF6, (byte) 0xF6, (byte) 0xFF};
  // definite w35: array(4)[nil, array(0), nil, nil]
  private static final byte[] DEFINITE_W35_EMPTY =
      new byte[] {(byte) 0x84, (byte) 0xF6, (byte) 0x80, (byte) 0xF6, (byte) 0xF6};
  // indefinite w35: 9F nil array(0) nil nil FF
  private static final byte[] INDEFINITE_W35_EMPTY =
      new byte[] {(byte) 0x9F, (byte) 0xF6, (byte) 0x80, (byte) 0xF6, (byte) 0xF6, (byte) 0xFF};

  // ── NonSegregatedBlockBody ────────────────────────────────────────────────────────────────

  @Test
  void definiteBodiesDecodeAsBefore() {
    NonSegregatedBlockBody w36 = NonSegregatedBlockBody.decode(DEFINITE_W36_EMPTY);
    assertTrue(w36.transactions().isEmpty());
    assertEquals(Optional.empty(), w36.leiosCertificate());
    assertEquals(Optional.empty(), w36.perasCertificate());

    NonSegregatedBlockBody w35 = NonSegregatedBlockBody.decode(DEFINITE_W35_EMPTY);
    assertEquals(Optional.empty(), w35.invalidTransactions());
    assertTrue(w35.transactions().isEmpty());
  }

  @Test
  void indefiniteW36OuterArrayDecodesLikeTheDefiniteOne() {
    NonSegregatedBlockBody parsed = NonSegregatedBlockBody.decode(INDEFINITE_W36_EMPTY);
    assertTrue(parsed.transactions().isEmpty());
    assertEquals(Optional.empty(), parsed.leiosCertificate());
    assertEquals(Optional.empty(), parsed.perasCertificate());
    // The hash preimage is the verbatim wire bytes — never the definite re-framing.
    assertArrayEquals(INDEFINITE_W36_EMPTY, parsed.rawBody());
    assertArrayEquals(Blake2b.hash256(INDEFINITE_W36_EMPTY), parsed.bodyHash());
  }

  @Test
  void indefiniteW35OuterArrayDecodesLikeTheDefiniteOne() {
    NonSegregatedBlockBody parsed = NonSegregatedBlockBody.decode(INDEFINITE_W35_EMPTY);
    assertEquals(Optional.empty(), parsed.invalidTransactions());
    assertTrue(parsed.transactions().isEmpty());
    assertEquals(Optional.empty(), parsed.leiosCertificate());
    assertEquals(Optional.empty(), parsed.perasCertificate());
    assertArrayEquals(INDEFINITE_W35_EMPTY, parsed.rawBody());
  }

  @Test
  void indefiniteOuterArrayWithTwoElementsIsRefused() {
    byte[] two = new byte[] {(byte) 0x9F, (byte) 0x80, (byte) 0xF6, (byte) 0xFF};
    assertThrows(IllegalArgumentException.class, () -> NonSegregatedBlockBody.decode(two));
  }

  @Test
  void indefiniteOuterArrayWithFiveElementsIsRefused() {
    byte[] five =
        new byte[] {
          (byte) 0x9F, (byte) 0x80, (byte) 0xF6, (byte) 0xF6, (byte) 0xF6, (byte) 0xF6, (byte) 0xFF
        };
    assertThrows(IllegalArgumentException.class, () -> NonSegregatedBlockBody.decode(five));
  }

  @Test
  void truncatedIndefiniteOuterArrayIsRefused() {
    byte[] noBreak = new byte[] {(byte) 0x9F, (byte) 0x80, (byte) 0xF6, (byte) 0xF6};
    assertThrows(IllegalArgumentException.class, () -> NonSegregatedBlockBody.decode(noBreak));
  }

  // ── ConwayBlockBody.decodeNonSegregated ───────────────────────────────────────────────────

  @Test
  void conwayDefiniteBodyDecodesAsBefore() {
    ConwayBlockBody body = ConwayBlockBody.decodeNonSegregated(DEFINITE_W36_EMPTY);
    assertTrue(body.transactions().isEmpty());
  }

  @Test
  void conwayIndefiniteOuterArrayDecodes() {
    ConwayBlockBody body = ConwayBlockBody.decodeNonSegregated(INDEFINITE_W36_EMPTY);
    assertTrue(body.transactions().isEmpty());
  }

  @Test
  void conwayIndefiniteOuterArrayWithTwoElementsIsRefused() {
    byte[] two = new byte[] {(byte) 0x9F, (byte) 0x80, (byte) 0xF6, (byte) 0xFF};
    assertThrows(IllegalStateException.class, () -> ConwayBlockBody.decodeNonSegregated(two));
  }

  @Test
  void conwayTruncatedIndefiniteOuterArrayIsRefused() {
    // A missing break runs into end-of-input, exactly as a truncated definite body does
    // (CborUnderflowException) — refused either way, never silently accepted.
    byte[] noBreak = new byte[] {(byte) 0x9F, (byte) 0x80, (byte) 0xF6, (byte) 0xF6};
    assertThrows(RuntimeException.class, () -> ConwayBlockBody.decodeNonSegregated(noBreak));
  }
}
