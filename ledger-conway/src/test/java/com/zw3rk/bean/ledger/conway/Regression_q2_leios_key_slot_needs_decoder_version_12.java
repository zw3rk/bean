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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.rewardAccount;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.txWithBody;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.filled;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Q2: a pool registration that carries the {@code leios_key} slot is a Dijkstra certificate. In a
 * Conway (or earlier) block, and on the wire at a Conway tip, it does not decode.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:694-719} ({@code
 * decodeStakePoolParamsFlat}): the slot between {@code vrf_keyhash} and {@code pledge} is peeked
 * only under {@code ifDecoderVersionAtLeast (natVersion @12)}; below that the next token is the
 * pledge, a {@code Coin}, and an array or a null fails it. A block body is decoded whole, so the
 * block fails ({@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:221-230}).
 * The tag the relays run, {@code cardano-ledger-conway-1.22.1.0}, has no slot at any version
 * ({@code StakePool.hs:552-573}): below version 12 the two trees agree.
 *
 * <p>Before the fix bean read the slot at every version: it applied the Conway block and registered
 * the pool, where every stock node refuses the block. From version 12 nothing changes: the pin
 * reads the slot there, and bean keeps reading it, in a block of either Dijkstra shape and in an
 * Endorser Block closure transaction. Hand-built inputs.
 */
final class Regression_q2_leios_key_slot_needs_decoder_version_12 {

  private static final byte[] POOL_ID = filled(28, 0xAA);
  private static final byte[] VRF = filled(32, 0xBB);
  private static final byte[] OWNER = filled(28, 0x88);

  /** {@code [bstr96, bstr48]}: a well-formed key and possession proof. */
  private static final byte[] KEY =
      new CborWriter()
          .writeArrayHeader(2)
          .writeBytes(filled(96, 0xC1))
          .writeBytes(filled(48, 0xD2))
          .toByteArray();

  private static final byte[] NIL = hex("f6");

  /**
   * A body whose one certificate is a pool registration holding {@code slot} between {@code
   * vrf_keyhash} and {@code pledge}; {@code null} is the 10-element certificate with no slot.
   */
  private static byte[] body(byte[] slot) {
    byte[] cert =
        cat(
            hex(slot == null ? "8a03" : "8b03"),
            bstr(POOL_ID),
            bstr(VRF),
            slot == null ? new byte[0] : slot,
            hex("1a000f4240" + "190154" + "d81e82011832"), // pledge 1000000, cost 340, margin 1/50
            rewardAccount(),
            cat(hex("81"), bstr(OWNER)),
            hex("80" + "f6")); // relays, metadata
    return TailFieldFixtures.cert(cert);
  }

  private static List<byte[]> segments(byte[] body) {
    return List.of(cat(hex("81"), body), hex("81a0"), hex("a0"), hex("80"));
  }

  /** A one-transaction prototype-2026w35 non-segregated Dijkstra body. */
  private static byte[] nonSegregated(byte[] body) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeNull()
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeEncoded(body)
        .writeEncoded(hex("a0"))
        .writeNull()
        .writeNull()
        .writeNull()
        .toByteArray();
  }

  @Test
  void aConwayBlockWhosePoolRegistrationCarriesTheSlotIsRefused() {
    for (byte[] slot : new byte[][] {KEY, NIL}) {
      byte[] body = body(slot);
      assertThrows(
          RuntimeException.class,
          () -> ConwayBlockBody.decode(segments(body)),
          "a Conway block reads the token after vrf_keyhash as the pledge");
      assertThrows(
          RuntimeException.class,
          () -> ConwayBlockBody.decode(segments(body), true),
          "so does a block of an earlier era");
    }
  }

  @Test
  void aConwayTipRefusesTheTransactionOnTheWire() {
    for (byte[] slot : new byte[][] {KEY, NIL}) {
      byte[] tx = txWithBody(body(slot));
      for (int major : new int[] {9, 10, 11}) {
        assertThrows(
            RuntimeException.class,
            () -> ConwayTx.decodeTransaction(tx, major),
            "protocol major " + major);
      }
      assertThrows(RuntimeException.class, () -> ConwayTx.decodeConwayTransaction(tx));
    }
  }

  @Test
  void aDijkstraBlockOfEitherShapeKeepsTheKey() {
    for (byte[] slot : new byte[][] {KEY, NIL}) {
      byte[] body = body(slot);
      var segregated = ConwayBlockBody.decode(segments(body), false, 12).transactions().get(0);
      assertTrue(segregated.decoded(), "the legacy segregated Dijkstra ranking block");
      var nonSegregated =
          ConwayBlockBody.decodeNonSegregated(nonSegregated(body), 12).transactions().get(0);
      assertTrue(nonSegregated.decoded(), "the CIP-176 non-segregated Dijkstra body");
      assertDoesNotThrow(() -> ConwayTx.decodeTransaction(txWithBody(body), 12), "a Dijkstra tip");
      assertDoesNotThrow(
          () -> ConwayTx.decodeTransaction(txWithBody(body)), "an Endorser Block closure entry");
    }
    PoolParameters withKey = registered(body(KEY));
    assertArrayEquals(KEY, withKey.rawLeiosKey().orElseThrow(), "the fold carries the key");
    assertEquals(1_000_000L, withKey.pledge(), "and reads the pledge after it");
    assertTrue(registered(body(NIL)).rawLeiosKey().isEmpty(), "an empty slot is no key");
  }

  @Test
  void aPoolRegistrationWithoutTheSlotDecodesAtEveryVersion() {
    byte[] body = body(null);
    assertTrue(ConwayBlockBody.decode(segments(body)).transactions().get(0).decoded());
    assertTrue(ConwayBlockBody.decode(segments(body), true).transactions().get(0).decoded());
    assertTrue(ConwayBlockBody.decode(segments(body), false, 12).transactions().get(0).decoded());
    for (int major : new int[] {9, 10, 11, 12}) {
      assertDoesNotThrow(
          () -> ConwayTx.decodeTransaction(txWithBody(body), major), "protocol major " + major);
    }
    PoolParameters params = registered(body);
    assertEquals(1_000_000L, params.pledge());
    assertEquals(340L, params.cost());
    assertEquals(Ratio.of(1, 50), params.margin());
    assertEquals(List.of(Credential.keyHash(OWNER)), params.owners());
    assertTrue(params.rawLeiosKey().isEmpty());
  }

  /** The parameters the stake fold registers for the one pool registration of {@code body}. */
  private static PoolParameters registered(byte[] body) {
    return StakeDelegationCerts.fromTxBody(body).poolRegistrations().get(0).params();
  }
}
