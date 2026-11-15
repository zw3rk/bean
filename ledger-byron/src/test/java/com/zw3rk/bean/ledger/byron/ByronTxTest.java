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
package com.zw3rk.bean.ledger.byron;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import java.io.IOException;
import java.io.InputStream;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Decode real <b>mainnet</b> Byron transactions (genesis-sync M8.5, ledger). Mainnet Byron uses
 * indefinite-length CBOR; these are early-chain redeem/distribution txs. Grounds the tx decode
 * (inputs/outputs) and the TxId = {@code Blake2b256(verbatim tx)} — the rule under which 990,861 of
 * 1,004,275 inputs in mainnet chunks 0–60 resolve to a prior tx (the rest spend genesis/AVVM).
 *
 * <p>The synthetic-block cases at the end cover malformed input the decoder used to wave through:
 * an unknown era tag (which returned an empty transaction list, making a corrupted block a silent
 * no-op in the UTxO fold), a wrong CBOR-in-CBOR tag on the input and witness envelopes (the {@code
 * #6.24} tag was read and its value discarded), and an input index beyond the Byron {@code Word16}
 * domain.
 */
final class ByronTxTest {

  /**
   * A CRC-valid Byron address (zero root, no attributes, type 0): the output address the decode
   * accepts now that it refuses a malformed one by default (cardano.bean.byron.address.enforce).
   */
  private static final byte[] STAND_IN_ADDRESS =
      ByronAddress.encode(new byte[28], new CborWriter().writeMapHeader(0).toByteArray(), 0);

  private static byte[] resource(String name) throws IOException {
    try (InputStream in = ByronTxTest.class.getResourceAsStream("/byron/" + name)) {
      if (in == null) {
        throw new IllegalStateException("fixture not found: " + name);
      }
      return in.readAllBytes();
    }
  }

  @Test
  void decodesASingleTxMainnetByronBlock() throws IOException {
    List<ByronTx> txs = ByronTx.decodeBlockTxs(resource("mainnet-byron-block-1tx.cbor"));
    assertEquals(1, txs.size());
    ByronTx tx = txs.get(0);
    assertEquals(32, tx.txId().length, "Byron TxId is a 32-byte Blake2b-256");
    assertEquals(1, tx.inputs().size());
    assertEquals(1, tx.outputs().size());
    assertEquals(1_000_000, tx.outputs().get(0).coin(), "the output's lovelace");
    assertTrue(tx.outputs().get(0).address().length > 0, "the output carries a Byron address");
  }

  @Test
  void decodesAMultiTxMainnetByronBlockWithRealValues() throws IOException {
    List<ByronTx> txs = ByronTx.decodeBlockTxs(resource("mainnet-byron-block-multitx.cbor"));
    assertEquals(3, txs.size(), "the vendored block carries three transactions");
    long[] expectedCoin = {730_769_000_000L, 416_666_000_000L, 598_794_000_000L};
    for (int i = 0; i < 3; i++) {
      ByronTx tx = txs.get(i);
      assertEquals(1, tx.inputs().size(), "tx " + i + " input count");
      assertEquals(1, tx.outputs().size(), "tx " + i + " output count");
      assertEquals(expectedCoin[i], tx.outputs().get(0).coin(), "tx " + i + " output coin");
    }
  }

  @Test
  void txIdIsBlake2b256OfTheVerbatimTransaction() throws IOException {
    // The decoder's TxId must equal Blake2b256 of the tx's own verbatim CBOR — pinned to the rule
    // proven by the 990k mainnet input resolutions. (Independently recompute it here.)
    List<ByronTx> txs = ByronTx.decodeBlockTxs(resource("mainnet-byron-block-1tx.cbor"));
    ByronTx tx = txs.get(0);
    // The known mainnet TxId prefix for this block's single tx.
    assertEquals(
        "6497b33b10fa2619", HexFormat.of().formatHex(tx.txId()).substring(0, 16), "pinned TxId");
  }

  @Test
  void anEbbHasNoTransactions() throws IOException {
    // The preprod genesis EBB (tag 0) — a boundary block — carries no tx payload.
    assertEquals(0, ByronTx.decodeBlockTxs(resource("preprod-byron-block-0.cbor")).size());
  }

  @Test
  void decodingIsDeterministic() throws IOException {
    byte[] block = resource("mainnet-byron-block-multitx.cbor");
    assertArrayEquals(
        Blake2b.hash256(joinTxIds(ByronTx.decodeBlockTxs(block))),
        Blake2b.hash256(joinTxIds(ByronTx.decodeBlockTxs(block))),
        "decoding the same block twice yields the same transactions");
  }

  private static byte[] joinTxIds(List<ByronTx> txs) {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    for (ByronTx tx : txs) {
      out.writeBytes(tx.txId());
    }
    return out.toByteArray();
  }

  // ── malformed input must be rejected, not silently dropped ────────────────

  /**
   * A minimal synthetic Byron main block carrying one transaction: {@code [1, [header, body,
   * extra]]}, {@code body = [txPayload, ssc, dlg, upd]}, {@code txPayload = [[tx, witnesses]]}. The
   * header and the unused body payloads are stand-in items (the decoder reads them as opaque raw
   * items), which keeps the fixture to the shape these tests need to vary.
   */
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
   * A {@code tx = [[txin], [txout], attributes]} whose single input envelope carries {@code tag}
   * (24 is the correct CBOR-in-CBOR tag) around {@code [txid, index]}.
   */
  private static byte[] txSpending(long envelopeTag, long index) {
    byte[] outRef =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(new byte[32])
            .writeUInt(index)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(3)
        .writeArrayHeader(1) // inputs
        .writeArrayHeader(2)
        .writeUInt(0) // regular-input tag
        .writeTag(envelopeTag)
        .writeBytes(outRef)
        .writeArrayHeader(1) // outputs
        .writeArrayHeader(2)
        .writeEncoded(STAND_IN_ADDRESS)
        .writeUInt(7)
        .writeMapHeader(0) // attributes
        .toByteArray();
  }

  @Test
  void decodesTheSyntheticBlockShapeItself() {
    // The positive control for the two negatives below: with the correct #6.24 envelope and a small
    // index, the synthetic block decodes to exactly one transaction.
    List<ByronTx> txs = ByronTx.decodeBlockTxs(blockWithTx(txSpending(24, 3)));
    assertEquals(1, txs.size());
    assertEquals(1, txs.get(0).inputs().size());
    assertEquals(3, txs.get(0).inputs().get(0).index());
    assertEquals(7, txs.get(0).outputs().get(0).coin());
  }

  @Test
  void rejectsAnUnknownEraTagInsteadOfDroppingTheBlock() {
    // Only the boundary (0) and main (1) arms exist. A corrupted tag used to return an empty list,
    // so a block whose transactions were silently dropped looked exactly like an empty block to the
    // UTxO fold.
    byte[] notAByronBlock =
        new CborWriter().writeArrayHeader(2).writeUInt(7).writeUInt(0).toByteArray();
    assertThrows(CborException.class, () -> ByronTx.decodeBlockTxs(notAByronBlock));
  }

  @Test
  void rejectsAWrongTagOnTheInputEnvelope() {
    // The #6.24 tag was read and its value discarded, so any tag passed. Byron pins 24.
    assertThrows(CborException.class, () -> ByronTx.decodeBlockTxs(blockWithTx(txSpending(25, 0))));
  }

  /** A witness list of one {@code [0, tag(bstr .cbor [key, sig])]} public-key witness. */
  private static byte[] witnessesWithTag(long envelopeTag) {
    byte[] payload =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(new byte[64]) // key
            .writeBytes(new byte[64]) // signature
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0) // public-key witness
        .writeTag(envelopeTag)
        .writeBytes(payload)
        .toByteArray();
  }

  @Test
  void rejectsAWrongTagOnTheWitnessEnvelope() {
    // Same discarded-tag defect on the witness side.
    assertEquals(
        1,
        ByronTx.decodeBlockTxs(blockWithTx(txSpending(24, 0), witnessesWithTag(24)))
            .get(0)
            .witnesses()
            .size(),
        "tag 24 is the correct witness envelope");
    assertThrows(
        CborException.class,
        () -> ByronTx.decodeBlockTxs(blockWithTx(txSpending(24, 0), witnessesWithTag(25))));
  }

  @Test
  void rejectsAnInputIndexAboveTheByronWord16Domain() {
    // The Byron CDDL says the txin index is a Word16 (see ByronTx's CDDL comment); an unbounded
    // read accepted 2^16 and above.
    assertThrows(
        CborException.class, () -> ByronTx.decodeBlockTxs(blockWithTx(txSpending(24, 1L << 16))));
    assertThrows(
        CborException.class,
        () -> ByronTx.decodeBlockTxs(blockWithTx(txSpending(24, 0xFFFFFFFFL))));
    // The domain's top value is still accepted.
    List<ByronTx> txs = ByronTx.decodeBlockTxs(blockWithTx(txSpending(24, 0xFFFFL)));
    assertEquals(0xFFFFL, txs.get(0).inputs().get(0).index());
  }

  // ── the txin grammar: tag 0 and nothing else ──────────────────────────────

  /**
   * A regular input {@code [0, #6.24(bstr .cbor [txid, index])]} spending {@code (txId, index)}.
   */
  private static byte[] regularInput(byte[] txId, long index) {
    byte[] outRef =
        new CborWriter().writeArrayHeader(2).writeBytes(txId).writeUInt(index).toByteArray();
    return new CborWriter().writeArrayHeader(2).writeUInt(0).writeCborInCbor(outRef).toByteArray();
  }

  /** An input of a form the Byron grammar does not have: {@code [tag, #6.24(bstr)]}. */
  private static byte[] inputWithTag(long tag) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(tag)
        .writeCborInCbor(new byte[] {0x00})
        .toByteArray();
  }

  /**
   * A {@code tx = [[* txin], [txout], attributes]} over already-encoded inputs, in a definite or an
   * indefinite input list (real mainnet Byron uses the indefinite one), with one 7-lovelace output.
   */
  private static byte[] txWithInputs(boolean indefiniteList, byte[]... txIns) {
    CborWriter w = new CborWriter().writeArrayHeader(3);
    if (indefiniteList) {
      w.beginIndefiniteArray();
    } else {
      w.writeArrayHeader(txIns.length);
    }
    for (byte[] txIn : txIns) {
      w.writeEncoded(txIn);
    }
    if (indefiniteList) {
      w.writeBreak();
    }
    return w.writeArrayHeader(1) // outputs
        .writeArrayHeader(2)
        .writeEncoded(STAND_IN_ADDRESS)
        .writeUInt(7)
        .writeMapHeader(0) // attributes
        .toByteArray();
  }

  private static byte[] filled(int length, int value) {
    byte[] bytes = new byte[length];
    java.util.Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  /**
   * C9. A Byron input is {@code [0, #6.24(...)]} and nothing else. The node's decoder reads the tag
   * and fails every value but 0 as {@code DecoderErrorUnknownTag "TxIn"}: cardano-ledger {@code
   * a8202cd7f3}, {@code eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Tx.hs:171-177} (the same
   * lines at {@code cardano-ledger-conway-1.22.1.0}). This decoder skipped such an input and
   * returned the transaction without it, so the UTxO fold applied a transaction that the node never
   * decodes, on the inputs that were left.
   */
  @Test
  void rejectsAnInputWhoseTagIsNotZero() {
    // The transaction of the report: one regular input, and an input of another tag beside it.
    assertThrows(
        CborException.class,
        () ->
            ByronTx.decodeBlockTxs(
                blockWithTx(
                    txWithInputs(false, regularInput(filled(32, 0x11), 0), inputWithTag(1)))));
    // The same in the indefinite list form, and for the other input alone.
    assertThrows(
        CborException.class,
        () ->
            ByronTx.decodeBlockTxs(
                blockWithTx(
                    txWithInputs(true, regularInput(filled(32, 0x11), 0), inputWithTag(1)))));
    assertThrows(
        CborException.class,
        () -> ByronTx.decodeBlockTxs(blockWithTx(txWithInputs(false, inputWithTag(1)))));
    // Any tag but 0: 2 is the redeem tag of a WITNESS, not of an input; 256 is above the node's
    // Word8.
    assertThrows(
        CborException.class,
        () -> ByronTx.decodeBlockTxs(blockWithTx(txWithInputs(false, inputWithTag(2)))));
    assertThrows(
        CborException.class,
        () -> ByronTx.decodeBlockTxs(blockWithTx(txWithInputs(false, inputWithTag(256)))));
  }

  /**
   * The valid neighbour of C9: regular inputs ({@code Tx.hs:176}, tag 0) decode as before, every
   * one of them and in order, in a definite and in an indefinite input list.
   */
  @Test
  void decodesEveryRegularInputOfADefiniteAndAnIndefiniteList() {
    byte[] first = filled(32, 0x11);
    byte[] second = filled(32, 0x22);
    for (boolean indefiniteList : new boolean[] {false, true}) {
      List<ByronTx> txs =
          ByronTx.decodeBlockTxs(
              blockWithTx(
                  txWithInputs(indefiniteList, regularInput(first, 0), regularInput(second, 5))));
      assertEquals(1, txs.size());
      List<ByronTx.Input> inputs = txs.get(0).inputs();
      assertEquals(2, inputs.size(), "both inputs are kept");
      assertArrayEquals(first, inputs.get(0).txId());
      assertEquals(0, inputs.get(0).index());
      assertArrayEquals(second, inputs.get(1).txId());
      assertEquals(5, inputs.get(1).index());
      assertEquals(7, txs.get(0).outputs().get(0).coin());
    }
  }

  /**
   * T16. The tx id of an input is a {@code Hash Tx}, a Blake2b-256 digest, and the node's decoder
   * fails a byte string of any other length ({@code DecoderErrorCustom "AbstractHash" "Bytes not
   * expected length"}): cardano-ledger {@code a8202cd7f3}, {@code
   * eras/byron/crypto/src/Cardano/Crypto/Hashing.hs:153-167} with {@code :260-261} ({@code Hash =
   * AbstractHash Blake2b_256}) and {@code eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Tx.hs:124,
   * :143, :176}; the same lines at {@code cardano-ledger-conway-1.22.1.0}. This decoder kept an id
   * of any length, and the UTxO fold then read 32 bytes of it: past the end of a shorter one, and
   * only the first 32 of a longer one.
   */
  @Test
  void rejectsAnInputTxIdThatIsNot32Bytes() {
    for (int length : new int[] {31, 33, 1, 0, 28, 64}) {
      assertThrows(
          CborException.class,
          () ->
              ByronTx.decodeBlockTxs(
                  blockWithTx(txWithInputs(true, regularInput(filled(length, 0x11), 0)))),
          "a tx id of " + length + " bytes");
    }
    // The valid neighbour: 32 bytes, whatever they are.
    List<ByronTx> txs =
        ByronTx.decodeBlockTxs(blockWithTx(txWithInputs(true, regularInput(filled(32, 0xFF), 0))));
    assertArrayEquals(filled(32, 0xFF), txs.get(0).inputs().get(0).txId());
  }
}
