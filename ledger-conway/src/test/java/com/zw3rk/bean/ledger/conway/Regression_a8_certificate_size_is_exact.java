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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.rewardAccount;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.txWithBody;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.GOOD_ANCHOR;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.KEY_CRED;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.h;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A8: a certificate is a record-sum of a fixed size. A definite certificate array that is not the
 * size of its constructor does not decode.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: {@code decodeRecordSum "ConwayTxCert"} ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:719-726}) with the sizes of {@code
 * conwayTxCertDelegDecoder} ({@code :728-777}), {@code shelleyTxCertDelegDecoder} and {@code
 * poolTxCertDecoder} ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:490-518});
 * before Conway {@code decodeRecordSum "ShelleyTxCert"} ({@code Shelley/TxCert.hs:475-487}, tags 5
 * and 6 of sizes 4 and 2). {@code decodeRecordSum} fails a definite header that is not the size the
 * constructor returns ({@code matchSize}, {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:660-665, :1358-1365})
 * and an indefinite array that does not end on the break ({@code :690-698}). The tag the relays
 * run, {@code cardano-ledger-conway-1.22.1.0}, has the same rule ({@code Conway/TxCert.hs:647-705};
 * {@code Shelley/TxCert.hs:472-515}; {@code Decoder.hs:635-640, :665-673, :1235-1242}).
 *
 * <p>The sizes, tag included: 0 and 1 are 2; 2 is 3; 3 is 10, or 11 with the {@code leios_key} slot
 * of decoder version 12; 4, 7, 8, 9, 14, 15, 17 and 18 are 3; 10, 11, 12 and 16 are 4; 13 is 5; and
 * before Conway 5 is 4 and 6 is 2.
 *
 * <p>Before the fix the verdict reader skipped what a definite array held beyond its fields, and
 * read a {@code reg_drep}, {@code update_drep} or committee resignation with its anchor slot
 * missing. Hand-built inputs.
 */
final class Regression_a8_certificate_size_is_exact {

  private static final byte[] POOL = h(28);
  private static final byte[] ABSTAIN = hex("8102"); // drep = [2]
  private static final byte[] COIN = hex("00");
  private static final byte[] NIL = hex("f6");
  private static final byte[] EXTRA = hex("00");

  /** {@code [tag, fields…]}, a definite array of exactly these elements. */
  private static byte[] cert(int tag, byte[]... fields) {
    int n = fields.length + 1;
    byte[] head = n < 24 ? new byte[] {(byte) (0x80 | n)} : new byte[] {(byte) 0x98, (byte) n};
    byte[] tagByte = tag < 24 ? new byte[] {(byte) tag} : new byte[] {0x18, (byte) tag};
    return cat(head, tagByte, cat(fields));
  }

  private static byte[][] plus(byte[][] fields, byte[] extra) {
    byte[][] out = java.util.Arrays.copyOf(fields, fields.length + 1);
    out[fields.length] = extra;
    return out;
  }

  private static final byte[][] POOL_PARAMS = {
    h(28), // operator
    h(32), // vrf_keyhash
    hex("00"), // pledge
    hex("00"), // cost
    hex("d81e820102"), // margin 1/2
    rewardAccount(),
    hex("80"), // owners
    hex("80"), // relays
    NIL // metadata
  };

  /** Every Conway certificate, tag to its fields at the exact size. */
  private static Map<Integer, byte[][]> conway() {
    Map<Integer, byte[][]> m = new LinkedHashMap<>();
    m.put(0, new byte[][] {KEY_CRED});
    m.put(1, new byte[][] {KEY_CRED});
    m.put(2, new byte[][] {KEY_CRED, POOL});
    m.put(3, POOL_PARAMS);
    m.put(4, new byte[][] {POOL, COIN});
    m.put(7, new byte[][] {KEY_CRED, COIN});
    m.put(8, new byte[][] {KEY_CRED, COIN});
    m.put(9, new byte[][] {KEY_CRED, ABSTAIN});
    m.put(10, new byte[][] {KEY_CRED, POOL, ABSTAIN});
    m.put(11, new byte[][] {KEY_CRED, POOL, COIN});
    m.put(12, new byte[][] {KEY_CRED, ABSTAIN, COIN});
    m.put(13, new byte[][] {KEY_CRED, POOL, ABSTAIN, COIN});
    m.put(14, new byte[][] {KEY_CRED, KEY_CRED});
    m.put(15, new byte[][] {KEY_CRED, NIL});
    m.put(16, new byte[][] {KEY_CRED, COIN, GOOD_ANCHOR});
    m.put(17, new byte[][] {KEY_CRED, COIN});
    m.put(18, new byte[][] {KEY_CRED, NIL});
    return m;
  }

  /** The two certificates only an era before Conway has: genesis delegation and MIR. */
  private static Map<Integer, byte[][]> preConwayOnly() {
    Map<Integer, byte[][]> m = new LinkedHashMap<>();
    m.put(5, new byte[][] {h(28), h(28), h(32)});
    m.put(6, new byte[][] {cat(hex("8200"), hex("a0"))}); // [reserves, {}]
    return m;
  }

  private static byte[] body(byte[] certificate) {
    return TailFieldFixtures.cert(certificate);
  }

  private static List<byte[]> segments(byte[] body) {
    return List.of(cat(hex("81"), body), hex("81a0"), hex("a0"), hex("80"));
  }

  private static void assertRefused(byte[] body, boolean preConway, String what) {
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeBody(body, preConway, ConwayTx.BodyLevel.TOP_LEVEL, 9),
        what + " (verdict reader)");
    assertThrows(
        RuntimeException.class,
        () -> ConwayBlockBody.decode(segments(body), preConway),
        what + " (block)");
    if (!preConway) {
      assertThrows(
          RuntimeException.class,
          () -> ConwayTx.decodeBody(body, false, ConwayTx.BodyLevel.TOP_LEVEL, 12),
          what + " (verdict reader, decoder version 12)");
      for (int major : new int[] {9, 11, 12}) {
        assertThrows(
            RuntimeException.class,
            () -> ConwayTx.decodeTransaction(txWithBody(body), major),
            what + " (wire @" + major + ")");
      }
    }
  }

  @Test
  void aCertificateWithOneElementTooManyIsRefused() {
    conway()
        .forEach(
            (tag, fields) ->
                assertRefused(body(cert(tag, plus(fields, EXTRA))), false, "certificate " + tag));
  }

  @Test
  void aPreConwayCertificateWithOneElementTooManyIsRefused() {
    Map<Integer, byte[][]> shelley = new LinkedHashMap<>(preConwayOnly());
    for (int tag : new int[] {0, 1, 2, 3, 4}) {
      shelley.put(tag, conway().get(tag));
    }
    shelley.forEach(
        (tag, fields) ->
            assertRefused(body(cert(tag, plus(fields, EXTRA))), true, "certificate " + tag));
  }

  /** The anchor slot of tags 15, 16 and 18 is {@code anchor / null}: present in either case. */
  @Test
  void aCertificateWithoutItsAnchorSlotIsRefused() {
    assertRefused(body(cert(15, KEY_CRED)), false, "resign_committee_cold without the slot");
    assertRefused(body(cert(16, KEY_CRED, COIN)), false, "reg_drep without the slot");
    assertRefused(body(cert(18, KEY_CRED)), false, "update_drep without the slot");
  }

  /** The valid neighbours: every certificate at its exact size, on every verdict path. */
  @Test
  void everyCertificateOfTheExactSizeDecodes() {
    conway()
        .forEach(
            (tag, fields) -> {
              byte[] body = body(cert(tag, fields));
              String what = "certificate " + tag;
              assertEquals(1, certsOf(body, false).size(), what);
              // Tags 0 and 1 are not Dijkstra certificates (Dijkstra/TxCert.hs:240): version 12 is
              // not asserted for them.
              for (int major : tag < 2 ? new int[] {9, 11} : new int[] {9, 11, 12}) {
                assertDoesNotThrow(
                    () -> ConwayTx.decodeTransaction(txWithBody(body), major),
                    what + " (wire @" + major + ")");
              }
            });
    for (int tag : new int[] {0, 1, 2, 3, 4}) {
      assertEquals(
          1, certsOf(body(cert(tag, conway().get(tag))), true).size(), "pre-Conway " + tag);
    }
    preConwayOnly()
        .forEach(
            (tag, fields) -> {
              byte[] body = body(cert(tag, fields));
              assertDoesNotThrow(
                  () -> ConwayTx.decodeBody(body, true, ConwayTx.BodyLevel.TOP_LEVEL, 9),
                  "pre-Conway certificate " + tag);
              assertTrue(
                  ConwayBlockBody.decode(segments(body), true).transactions().get(0).decoded());
            });
  }

  /** An indefinite certificate ends on the break right after its fields, as before. */
  @Test
  void theIndefiniteSpellingIsClosedByTheBreak() {
    byte[] exact = body(cat(hex("9f00"), KEY_CRED, hex("ff")));
    assertEquals(1, certsOf(exact, false).size());
    assertRefused(body(cat(hex("9f00"), KEY_CRED, hex("00ff"))), false, "[_ 0, cred, 0]");
    byte[] genesisDelegation = cat(hex("9f05"), h(28), h(28), h(32));
    assertDoesNotThrow(
        () ->
            ConwayTx.decodeBody(
                body(cat(genesisDelegation, hex("ff"))), true, ConwayTx.BodyLevel.TOP_LEVEL, 9));
    assertRefused(body(cat(genesisDelegation, hex("00ff"))), true, "[_ 5, h, h, h, 0]");
  }

  /** The certificates of {@code body}, read by the verdict reader and in a block. */
  private static List<Cert> certsOf(byte[] body, boolean preConway) {
    var blockTx = ConwayBlockBody.decode(segments(body), preConway).transactions().get(0);
    assertTrue(blockTx.decoded());
    return ConwayTx.decodeBody(body, preConway, ConwayTx.BodyLevel.TOP_LEVEL, 9)
        .certificates()
        .certs();
  }
}
