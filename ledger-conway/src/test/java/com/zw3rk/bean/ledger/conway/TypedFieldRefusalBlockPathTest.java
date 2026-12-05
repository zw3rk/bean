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
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.Case;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.cert;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.h;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.segments;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * A field outside the size or range its Haskell type admits refuses the BLOCK, not only the
 * transaction (cluster {@code tail}, ruling R2). The typed readers throw {@link TxFieldRefused};
 * {@link ConwayBlockBody} lets it propagate, because cardano-ledger fails the whole block decode on
 * it ({@code DecCBOR.hs:547-553} {@code packByteString} at {@code a8202cd7f3}). Since the owner's
 * ruling of 2026-10-13 it lets every other refusal of a transaction propagate as well. The hash
 * sizes the certificate reader already checked ({@code pool key-hash} of 28 bytes) are the first
 * sites; the rest are in the sibling tests of this cluster. Hand-built; mirrors {@code
 * conway:certificate/invalid-zap-1} (a key hash of the wrong size).
 */
final class TypedFieldRefusalBlockPathTest {

  /** {@code [2, stake_credential, pool_keyhash]} with a pool key hash of {@code n} bytes. */
  private static Case delegation(int n) {
    return new Case(
        "stake_delegation, pool key hash of " + n + " bytes",
        "conway:certificate/invalid-zap-1",
        cert(cat(hex("83" + "02"), TailFieldFixtures.KEY_CRED, h(n))),
        hex("a0"));
  }

  @Test
  void aWrongSizeHashInACertificateRefusesTheBlockWithTheDedicatedException() {
    Case bad = delegation(27);
    TxFieldRefused refused =
        assertThrows(TxFieldRefused.class, () -> ConwayBlockBody.decode(segments(bad)));
    assertTrue(refused.getMessage().contains("28"), refused.getMessage());
    assertThrows(
        TxFieldRefused.class,
        () -> ConwayTx.decodeBody(bad.body(), false),
        "the typed body reader throws the dedicated type itself");
  }

  @Test
  void theInRangeHashStaysDecodedInTheBlock() {
    Case ok = delegation(28);
    assertTrue(ConwayBlockBody.decode(segments(ok)).transactions().get(0).decoded());
  }

  /**
   * Every other refusal of a transaction refuses the block too (owner's ruling, 2026-10-13), with
   * the decoder's own exception: the dedicated type is no longer the only one that propagates.
   */
  @Test
  void aTransactionRefusedForAnotherReasonRefusesTheBlockToo() {
    // transaction_body key 10 is not assigned: IllegalStateException, not TxFieldRefused.
    Case unknownKey = new Case("unknown body key", "-", bodyWith(10, hex("00")), hex("a0"));
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class, () -> ConwayBlockBody.decode(segments(unknownKey)));
    assertFalse(refused instanceof TxFieldRefused);
    assertTrue(refused.getMessage().contains("key 10"), refused.getMessage());
  }

  @Test
  void historicalBodiesRejectKeysFromLaterEras() {
    var top = ConwayTx.BodyLevel.TOP_LEVEL;
    byte[] totalCollateral = hex("a40080018002001100");
    byte[] treasuryValue = hex("a40080018002001500");
    assertThrows(
        IllegalStateException.class, () -> ConwayTx.decodeBody(totalCollateral, true, top, 5));
    assertDoesNotThrow(() -> ConwayTx.decodeBody(totalCollateral, true, top, 7));
    assertThrows(
        IllegalStateException.class, () -> ConwayTx.decodeBody(treasuryValue, true, top, 7));
    assertDoesNotThrow(() -> ConwayTx.decodeBody(treasuryValue, false, top, 9));
  }

  /**
   * The tightening keeps every key of the era itself: Alonzo's highest key (15, network id)
   * decodes at both Alonzo versions while Babbage's first new key (16, collateral return) refuses;
   * Babbage's highest key (18, reference inputs) decodes at both Babbage versions while Conway's
   * first new key (19, voting procedures) refuses. An over-tight bound would wedge on real history.
   */
  @Test
  void historicalBodiesKeepEveryKeyOfTheirOwnEra() {
    var top = ConwayTx.BodyLevel.TOP_LEVEL;
    byte[] networkId = eraBody(15, hex("01"));
    assertDoesNotThrow(() -> ConwayTx.decodeBody(networkId, true, top, 5));
    assertDoesNotThrow(() -> ConwayTx.decodeBody(networkId, true, top, 6));
    assertThrows(
        IllegalStateException.class,
        () -> ConwayTx.decodeBody(eraBody(16, collateralReturn()), true, top, 5));

    byte[] referenceInputs = eraBody(18, referenceInputs());
    assertDoesNotThrow(() -> ConwayTx.decodeBody(referenceInputs, true, top, 7));
    assertDoesNotThrow(() -> ConwayTx.decodeBody(referenceInputs, true, top, 8));
    assertThrows(
        IllegalStateException.class,
        () -> ConwayTx.decodeBody(eraBody(17, hex("00")), true, top, 5),
        "total collateral is a Babbage key");
    assertThrows(
        IllegalStateException.class,
        () -> ConwayTx.decodeBody(eraBody(19, hex("a0")), true, top, 7),
        "voting procedures are a Conway key");
  }

  /** Required keys 0, 1, 2 plus one extra key with a structurally valid value. */
  private static byte[] eraBody(int extraKey, byte[] extraValue) {
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(extraKey)
        .writeEncoded(extraValue)
        .toByteArray();
  }

  /** Minimal Alonzo {@code transaction_output}: address bytes plus a coin amount. */
  private static byte[] collateralReturn() {
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeArrayHeader(2)
        .writeBytes(new byte[29])
        .writeUInt(0)
        .toByteArray();
  }

  /** One reference input: transaction id plus index. */
  private static byte[] referenceInputs() {
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .toByteArray();
  }

  @Test
  void theNonSegregatedBlockBodyRefusesTheBlockToo() {
    Case bad = delegation(29);
    byte[] body =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeArrayHeader(4)
            .writeNull()
            .writeArrayHeader(1)
            .writeArrayHeader(3)
            .writeEncoded(bad.body())
            .writeEncoded(hex("a0"))
            .writeNull()
            .writeNull()
            .writeNull()
            .toByteArray();
    assertInstanceOf(
        TxFieldRefused.class,
        assertThrows(RuntimeException.class, () -> ConwayBlockBody.decodeNonSegregated(body, 12)));
    assertInstanceOf(
        TxFieldRefused.class,
        assertThrows(RuntimeException.class, () -> ConwayBlockBody.decodeNonSegregated(body)));
  }
}
