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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Supplied bootstrap signatures must verify even when every spent input is Shelley. */
final class UnusedBootstrapWitnessVerificationTest {
  private static final byte[] SEED = new byte[32];
  private static final byte[] VKEY = Ed25519.derivePublicKey(SEED);
  private static final Credential KEY = Credential.keyHash(Blake2b.hash224(VKEY));
  private static final Transaction.Input INPUT = new Transaction.Input(new byte[32], 0);
  private static final byte[] BODY = body();
  private static final Transaction TX = ConwayTx.decodeBody(BODY);

  @Test
  void defaultSettingsRejectInvalidUnusedSignatureAndAcceptValidSignature() {
    for (int major : new int[] {9, 10, 11, 12}) {
      WitnessSet invalid = witnesses(major, false);
      ValidationException failure =
          assertThrows(
              ValidationException.class,
              () -> new WitnessValidator(base(), 1).requireVkeyWitnesses(TX, invalid));
      assertTrue(failure.getMessage().contains("invalid bootstrap witness signature"));
      assertTrue(
          failure.structuredError().orElseThrow() instanceof ConwayApplyTxErr.InvalidWitnesses);
      Mempool rejecting = new Mempool(base(), null, 1, 1 << 20);
      assertFalse(rejecting.add(MempoolTxs.ofParts(TX, BODY, invalid)), "PV " + major);

      WitnessSet valid = witnesses(major, true);
      assertDoesNotThrow(() -> new WitnessValidator(base(), 1).requireVkeyWitnesses(TX, valid));
      Mempool accepting = new Mempool(base(), null, 1, 1 << 20);
      assertTrue(accepting.add(MempoolTxs.ofParts(TX, BODY, valid)), "PV " + major);
    }
  }

  @Test
  void unusedEqualRootsKeepLaterSignatureBeforePv12AndAreRefusedAtPv12() {
    for (int major : new int[] {9, 10, 11}) {
      assertDoesNotThrow(
          () ->
              new WitnessValidator(base(), 1)
                  .requireVkeyWitnesses(TX, witnesses(major, false, true)));
      ValidationException failure =
          assertThrows(
              ValidationException.class,
              () ->
                  new WitnessValidator(base(), 1)
                      .requireVkeyWitnesses(TX, witnesses(major, true, false)));
      assertTrue(failure.getMessage().contains("invalid bootstrap witness signature"));
    }
    assertThrows(CborException.class, () -> witnesses(12, false, true));
    assertThrows(CborException.class, () -> witnesses(12, true, false));
  }

  private static Map<Transaction.Input, UtxoEntry> base() {
    return new HashMap<>(Map.of(INPUT, new UtxoEntry(1_000, KEY, MultiAsset.EMPTY)));
  }

  private static WitnessSet witnesses(int major, boolean... validSignatures) {
    byte[] signature = Ed25519.sign(SEED, TX.txId());
    CborWriter writer =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(VKEY)
            .writeBytes(signature)
            .writeUInt(2)
            .writeArrayHeader(validSignatures.length);
    for (boolean valid : validSignatures) {
      byte[] bootstrapSignature = signature.clone();
      if (!valid) {
        bootstrapSignature[0] ^= 1;
      }
      writer
          .writeArrayHeader(4)
          .writeBytes(VKEY)
          .writeBytes(bootstrapSignature)
          .writeBytes(new byte[32])
          .writeBytes(new byte[] {(byte) 0xa0});
    }
    return ConwayTx.decodeWitnessSet(writer.toByteArray(), major);
  }

  private static byte[] body() {
    byte[] address = new byte[29];
    address[0] = 0x61;
    System.arraycopy(KEY.hash(), 0, address, 1, 28);
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(INPUT.txId())
        .writeUInt(INPUT.index())
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(1_000)
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }
}
