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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayEncoders;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.ConwayTx.DecodedTransaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * NDC-13. The production encoders ({@link ConwayEncoders}, {@link ConwayTx#encodeTransaction})
 * write definite, minimal CBOR from typed objects; the ledger hashes the bytes a node RECEIVED.
 * Whatever a hash covers must stay on the retained bytes, never on an encoder's output: a
 * transaction whose canonical re-encoding differs from the wire bytes must keep its wire
 * transaction id, script hash, datum hash and auxiliary-data hash after the encoders ran.
 *
 * <p>Upstream: the transaction id is {@code hashAnnotated} of the memoised body ({@code
 * Cardano.Ledger.Core} {@code txIdTx}, over {@code originalBytes}); the script hash is taken over
 * the memoised script bytes ({@code Allegra/Scripts.hs:187,199}); the datum hash over the original
 * {@code Data} bytes ({@code Plutus/Data.hs:95}); cardano-ledger {@code a8202cd7f3}.
 */
final class Regression_ndc13_encoders_are_not_hash_inputs {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] hex(String s) {
    return HEX.parseHex(s);
  }

  private static byte[] cat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.writeBytes(p);
    }
    return out.toByteArray();
  }

  /**
   * An INDEFINITE-framed transaction: indefinite envelope, indefinite body map with an
   * indefinite-array input list and an indefinite certificate, a witness set with an indefinite
   * native script and an indefinite datum list, and indefinite auxiliary data. Every container
   * differs from its canonical encoding.
   */
  private static byte[] nonCanonicalTx() {
    byte[] txId = new byte[32];
    Arrays.fill(txId, (byte) 0x11);
    byte[] pool = new byte[28];
    Arrays.fill(pool, (byte) 0x22);
    byte[] body =
        cat(
            hex("bf"), // indefinite body map
            hex("00"),
            hex("9f"),
            hex("9f5820"),
            txId,
            hex("00ff"),
            hex("ff"), // 0: [[txid, 0]]
            hex("01"),
            hex("80"), // 1: []
            hex("02"),
            hex("00"), // 2: fee
            hex("04"),
            hex("9f"), // 4: [ update_drep
            hex("9f12"),
            hex("9f00581c"),
            pool,
            hex("ff"),
            hex("f6"),
            hex("ff"), //   [18, [0, pool], nil]
            hex("ff"), // ]
            hex("ff")); // end of the body map
    byte[] nativeScript =
        cat(hex("9f01"), hex("9f"), hex("9f00581c"), pool, hex("ff"), hex("ffff"));
    byte[] datum = hex("9f0102ff"); // an indefinite plutus_data list
    byte[] witnesses =
        cat(
            hex("bf"),
            hex("01"),
            hex("9f"),
            nativeScript,
            hex("ff"),
            hex("04"),
            hex("9f"),
            datum,
            hex("ff"),
            hex("ff"));
    byte[] aux = hex("bf" + "00" + "a0" + "ff"); // an indefinite aux map
    return cat(hex("9f"), body, witnesses, hex("f5"), aux, hex("ff"));
  }

  @Test
  void theEncodersLeaveEveryHashOnTheWireBytes() {
    byte[] wire = nonCanonicalTx();
    DecodedTransaction t = ConwayTx.decodeConwayTransaction(wire);

    byte[] txIdBefore = Blake2b.hash256(t.rawBody());
    byte[] auxHashBefore = Blake2b.hash256(t.rawAuxiliaryData());
    WitnessSet.NativeScriptWitness script = t.witnessSet().nativeScripts().get(0);
    byte[] scriptHashBefore = script.scriptHash();
    byte[] rawScriptBefore = script.rawScript();
    byte[] datumBefore = t.witnessSet().plutusDatums().get(0);
    byte[] datumHashBefore = Blake2b.hash256(datumBefore);

    // run every encoder the typed objects feed
    Cert cert = t.body().certificates().certs().get(0);
    byte[] certBytes = ConwayEncoders.certificate(cert);
    byte[] nativeBytes = ConwayEncoders.nativeScript(script.script());
    byte[] inputBytes = ConwayEncoders.transactionInput(t.body().inputs().get(0));
    byte[] txBytes = ConwayTx.encodeTransaction(t);

    // the encoders wrote canonical bytes that DIFFER from what was received ...
    assertFalse(Arrays.equals(nativeBytes, rawScriptBefore), "the native script is non-canonical");
    assertEquals(0x83, certBytes[0] & 0xff);
    assertEquals(0x82, inputBytes[0] & 0xff);
    // ... except the transaction, which is the retained parts re-framed
    assertEquals(0x84, txBytes[0] & 0xff);
    assertFalse(Arrays.equals(wire, txBytes), "the envelope framing is rewritten");

    // ... and nothing the ledger hashes moved
    assertArrayEquals(txIdBefore, Blake2b.hash256(t.rawBody()), "txid");
    assertArrayEquals(auxHashBefore, Blake2b.hash256(t.rawAuxiliaryData()), "aux hash");
    assertArrayEquals(
        scriptHashBefore, t.witnessSet().nativeScripts().get(0).scriptHash(), "script hash");
    assertArrayEquals(
        rawScriptBefore, t.witnessSet().nativeScripts().get(0).rawScript(), "raw script");
    assertArrayEquals(datumBefore, t.witnessSet().plutusDatums().get(0), "datum bytes");
    assertArrayEquals(
        datumHashBefore, Blake2b.hash256(t.witnessSet().plutusDatums().get(0)), "datum hash");

    // the hashes are over the RECEIVED bytes: the script hash is Blake2b-224(0x00 || wire script),
    // which is not the hash of the canonical re-encoding
    assertArrayEquals(
        Blake2b.hash224(cat(new byte[] {0}, rawScriptBefore)),
        scriptHashBefore,
        "wire script hash");
    assertFalse(
        Arrays.equals(Blake2b.hash224(cat(new byte[] {0}, nativeBytes)), scriptHashBefore),
        "the canonical re-encoding would hash differently");
  }

  @Test
  void encodeTransactionReturnsTheRetainedPartsByteForByte() {
    DecodedTransaction t = ConwayTx.decodeConwayTransaction(nonCanonicalTx());
    byte[] expected =
        cat(hex("84"), t.rawBody(), t.rawWitnessSet(), hex("f5"), t.rawAuxiliaryData());
    assertArrayEquals(expected, ConwayTx.encodeTransaction(t));
    // decoding what it wrote gives the same parts: the encoder is a fixed point on the parts
    DecodedTransaction again = ConwayTx.decodeConwayTransaction(ConwayTx.encodeTransaction(t));
    assertArrayEquals(t.rawBody(), again.rawBody());
    assertArrayEquals(t.rawWitnessSet(), again.rawWitnessSet());
    assertArrayEquals(t.rawAuxiliaryData(), again.rawAuxiliaryData());
  }
}
