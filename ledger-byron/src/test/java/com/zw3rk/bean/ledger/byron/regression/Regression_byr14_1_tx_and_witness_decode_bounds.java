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
package com.zw3rk.bean.ledger.byron.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.byron.ByronTx;
import com.zw3rk.bean.ledger.byron.ByronWitness;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * BYR14-1 — the Byron transaction and witness decoders enforce the upstream shape bounds.
 *
 * <p>Bean silently skipped witness tags other than 0/2 (upstream fails them as {@code
 * DecoderErrorUnknownTag}, {@code TxWitness.hs:118-128}), accepted any key/signature length (the
 * node pins the 64-byte XPub / 32-byte redeem key / 64-byte signature, {@code
 * VerificationKey.hs:88-97}), and decoded transactions that are not 3-element arrays or carry empty
 * inputs/outputs (upstream: {@code Tx.hs:110-113}, {@code DecCBOR.hs:455-456}). A malformed witness
 * or transaction therefore decoded into something the network never admits, and the UTxO fold
 * applied it.
 */
final class Regression_byr14_1_tx_and_witness_decode_bounds {

  /**
   * A CRC-valid Byron address (zero root, no attributes, type 0): the output address the decode
   * accepts now that it refuses a malformed one by default (cardano.bean.byron.address.enforce).
   */
  private static final byte[] STAND_IN_ADDRESS =
      ByronAddress.encode(new byte[28], new CborWriter().writeMapHeader(0).toByteArray(), 0);

  private static final long MAINNET_MAGIC = 764_824_073L;

  // ---- (−) unknown witness tags -----------------------------------------------------------

  @Test
  void anUnknownWitnessTagIsRejected() {
    byte[] tx = txSpending(24, 0);
    assertThrows(
        CborException.class,
        () -> ByronTx.decodeBlockTxs(blockWithTx(tx, witnessList(1, new byte[64], new byte[64]))),
        "tag 1 (script witness) is not a form bean verifies — skipping it applied an"
            + " unauthorised transaction");
    assertThrows(
        CborException.class,
        () -> ByronTx.decodeBlockTxs(blockWithTx(tx, witnessList(3, new byte[32], new byte[64]))),
        "any tag but 0/2 is refused, never skipped");
  }

  // ---- (−) witness key/signature lengths ---------------------------------------------------

  @Test
  void aWitnessWithTheWrongKeyLengthIsRejected() {
    byte[] tx = txSpending(24, 0);
    assertThrows(
        CborException.class,
        () -> ByronTx.decodeBlockTxs(blockWithTx(tx, witnessList(0, new byte[32], new byte[64]))),
        "a tag-0 witness carries a 64-byte XPub, not a 32-byte key");
    assertThrows(
        CborException.class,
        () -> ByronTx.decodeBlockTxs(blockWithTx(tx, witnessList(2, new byte[64], new byte[64]))),
        "a tag-2 witness carries a 32-byte redeem key, not a 64-byte XPub");
  }

  @Test
  void aWitnessWithTheWrongSignatureLengthIsRejected() {
    byte[] tx = txSpending(24, 0);
    assertThrows(
        CborException.class,
        () -> ByronTx.decodeBlockTxs(blockWithTx(tx, witnessList(0, new byte[64], new byte[63]))),
        "signatures are 64 bytes");
  }

  @Test
  void aWitnessPayloadThatIsNotAKeySigPairIsRejected() {
    byte[] tx = txSpending(24, 0);
    byte[] oneElem = new CborWriter().writeArrayHeader(1).writeBytes(new byte[64]).toByteArray();
    assertThrows(
        CborException.class,
        () -> ByronTx.decodeBlockTxs(blockWithTx(tx, witnessWithPayload(0, oneElem))),
        "the payload must be exactly [key, sig]");
    byte[] trailing =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(new byte[64])
            .writeBytes(new byte[64])
            .writeBytes(new byte[1])
            .toByteArray();
    assertThrows(
        CborException.class,
        () -> ByronTx.decodeBlockTxs(blockWithTx(tx, witnessWithPayload(0, trailing))),
        "trailing bytes in the payload must not be silently accepted");
  }

  // ---- (−) transaction shape -----------------------------------------------------------------

  @Test
  void anEmptyInputOrOutputListIsRejected() {
    assertThrows(
        CborException.class,
        () -> ByronTx.decodeBlockTxs(blockWithTx(txWithInputsAndOutputs(0, 1))),
        "inputs must not be empty");
    assertThrows(
        CborException.class,
        () -> ByronTx.decodeBlockTxs(blockWithTx(txWithInputsAndOutputs(1, 0))),
        "outputs must not be empty");
  }

  @Test
  void aTransactionThatIsNotA3ElementArrayIsRejected() {
    assertThrows(
        CborException.class,
        () -> ByronTx.decodeBlockTxs(blockWithTx(txWithArity(2))),
        "a 2-element array is not a Byron tx");
    assertThrows(
        CborException.class,
        () -> ByronTx.decodeBlockTxs(blockWithTx(txWithArity(4))),
        "a 4-element array is not a Byron tx");
  }

  // ---- (−) signature verification on malformed keys ------------------------------------------

  @Test
  void verifySignatureFailsOnMalformedKeyOrSigLengths() {
    byte[] txId = new byte[32];
    assertFalse(
        new ByronWitness(false, new byte[32], new byte[64]).verifySignature(txId, MAINNET_MAGIC),
        "a 32-byte tag-0 key must fail, not throw or truncate-match");
    assertFalse(
        new ByronWitness(true, new byte[64], new byte[64]).verifySignature(txId, MAINNET_MAGIC),
        "a 64-byte redeem key must fail");
    assertFalse(
        new ByronWitness(false, new byte[64], new byte[63]).verifySignature(txId, MAINNET_MAGIC),
        "a short signature must fail");
  }

  // ---- (+) valid transactions and witnesses --------------------------------------------------

  @Test
  void aValidTag0WitnessDecodesAndVerifies() {
    byte[] seed = filled(32, 0x77);
    byte[] xpub = concat(Ed25519.derivePublicKey(seed), new byte[32]);
    byte[] tx = txSpending(24, 0);
    byte[] txId = Blake2b.hash256(tx);
    byte[] sig = Ed25519.sign(seed, byronMessage(false, txId, MAINNET_MAGIC));

    List<ByronTx> txs = ByronTx.decodeBlockTxs(blockWithTx(tx, witnessList(0, xpub, sig)));
    assertEquals(1, txs.size());
    assertEquals(1, txs.get(0).witnesses().size());
    assertTrue(
        txs.get(0).witnesses().get(0).verifySignature(txs.get(0).txId(), MAINNET_MAGIC),
        "a well-formed witness still decodes and verifies");
  }

  @Test
  void aValidTag2RedeemWitnessDecodesAndVerifies() {
    byte[] seed = filled(32, 0x78);
    byte[] redeemKey = Ed25519.derivePublicKey(seed);
    byte[] tx = txSpending(24, 0);
    byte[] txId = Blake2b.hash256(tx);
    byte[] sig = Ed25519.sign(seed, byronMessage(true, txId, MAINNET_MAGIC));

    List<ByronTx> txs = ByronTx.decodeBlockTxs(blockWithTx(tx, witnessList(2, redeemKey, sig)));
    assertEquals(1, txs.size());
    assertTrue(
        txs.get(0).witnesses().get(0).verifySignature(txs.get(0).txId(), MAINNET_MAGIC),
        "a well-formed redeem witness still decodes and verifies");
  }

  // ---- harness ----------------------------------------------------------------------------------

  /** {@code msg = signTag ‖ CBOR(magic) ‖ CBOR(Hash txId)}, the Byron signed message. */
  private static byte[] byronMessage(boolean redeem, byte[] txId, long magic) {
    return concat(
        new byte[] {(byte) (redeem ? 0x02 : 0x01)},
        new CborWriter().writeUInt(magic).toByteArray(),
        new byte[] {0x58, 0x20},
        txId);
  }

  private static byte[] blockWithTx(byte[] tx) {
    return blockWithTx(tx, new CborWriter().writeArrayHeader(0).toByteArray());
  }

  private static byte[] blockWithTx(byte[] tx, byte[] witnesses) {
    byte[] txPayload =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeEncoded(tx)
            .writeEncoded(witnesses)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1) // main-block era tag
        .writeArrayHeader(3)
        .writeUInt(0) // header (opaque to this decoder)
        .writeArrayHeader(4)
        .writeEncoded(txPayload)
        .writeUInt(0) // ssc
        .writeUInt(0) // dlg
        .writeUInt(0) // upd
        .writeArrayHeader(1) // extra: [{}], the empty ExtraBodyData (HC49)
        .writeMapHeader(0)
        .toByteArray();
  }

  /**
   * A {@code tx = [[txin], [txout], attributes]} with one regular input and one 7-lovelace output
   * to {@link #STAND_IN_ADDRESS}, a CRC-valid Byron address.
   */
  private static byte[] txSpending(long envelopeTag, long index) {
    return txWithInputsAndOutputs(1, 1, envelopeTag, index);
  }

  private static byte[] txWithInputsAndOutputs(int inputCount, int outputCount) {
    return txWithInputsAndOutputs(inputCount, outputCount, 24, 0);
  }

  private static byte[] txWithInputsAndOutputs(
      int inputCount, int outputCount, long envelopeTag, long index) {
    byte[] outRef =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(new byte[32])
            .writeUInt(index)
            .toByteArray();
    CborWriter w = new CborWriter().writeArrayHeader(3).writeArrayHeader(inputCount);
    for (int i = 0; i < inputCount; i++) {
      w.writeArrayHeader(2).writeUInt(0).writeTag(envelopeTag).writeBytes(outRef);
    }
    w.writeArrayHeader(outputCount);
    for (int i = 0; i < outputCount; i++) {
      w.writeArrayHeader(2).writeEncoded(STAND_IN_ADDRESS).writeUInt(7);
    }
    return w.writeMapHeader(0).toByteArray(); // attributes
  }

  private static byte[] txWithArity(int arity) {
    CborWriter w = new CborWriter().writeArrayHeader(arity);
    byte[] input =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeCborInCbor(
                new CborWriter()
                    .writeArrayHeader(2)
                    .writeBytes(new byte[32])
                    .writeUInt(0)
                    .toByteArray())
            .toByteArray();
    byte[] inputs = new CborWriter().writeArrayHeader(1).writeEncoded(input).toByteArray();
    byte[] outputs =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeEncoded(STAND_IN_ADDRESS)
            .writeUInt(7)
            .toByteArray();
    byte[][] parts = {
      inputs,
      outputs,
      new CborWriter().writeMapHeader(0).toByteArray(),
      new CborWriter().writeUInt(0).toByteArray()
    };
    for (int i = 0; i < arity; i++) {
      w.writeEncoded(parts[i]);
    }
    return w.toByteArray();
  }

  /** A witness list of {@code [tag, #6.24(bstr .cbor [key, sig])]} witnesses. */
  private static byte[] witnessList(long tag, byte[] key, byte[] sig) {
    byte[] payload =
        new CborWriter().writeArrayHeader(2).writeBytes(key).writeBytes(sig).toByteArray();
    return witnessWithPayload(tag, payload);
  }

  private static byte[] witnessWithPayload(long tag, byte[] payload) {
    return new CborWriter()
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(tag)
        .writeCborInCbor(payload)
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] concat(byte[]... parts) {
    int len = 0;
    for (byte[] p : parts) {
      len += p.length;
    }
    byte[] out = new byte[len];
    int at = 0;
    for (byte[] p : parts) {
      System.arraycopy(p, 0, out, at, p.length);
      at += p.length;
    }
    return out;
  }
}
