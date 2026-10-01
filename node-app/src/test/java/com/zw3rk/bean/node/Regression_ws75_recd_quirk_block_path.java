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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.BlockBody;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * WS75 — D-ENV-RECD-QUIRK on the block path. Upstream's {@code RecD}-built decoders read a record's
 * header, and its length or break, BEFORE the fields (cardano-ledger {@code a8202cd7f3}, {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:482}: {@code decodeCount
 * (RecD cn) n = decodeRecordNamed "RecD" (const n) (pure (n, cn))}; {@code Decoder.hs:690-698}).
 * Conway decodes a block at decoder version 9 ({@code eraProtVerLow}, {@code
 * Internal/Definition/Era.hs:132}; {@code Core/Era.hs:259-260}), where the list form of the
 * auxiliary data is RecD-built ({@code Alonzo/TxAuxData.hs:245-252}). So in a Conway block the aux
 * value {@code 9f ff <metadata> <scripts>} is VALID and {@code 9f <metadata> <scripts> ff} is
 * refused ("Excess terms in array").
 *
 * <p>The block below is real-shaped: a signed transaction (Ed25519 vkey witness over its id), its
 * body declaring {@code auxiliary_data_hash} = Blake2b-256 of the verbatim aux bytes, assembled by
 * bean's own forge splicer with a KES-signed header committing the merkle body hash
 * (Alonzo/BlockBody/Internal.hs:187-210, :220-257 — {@code withSlice} keeps the bytes the decoder
 * consumed).
 */
final class Regression_ws75_recd_quirk_block_path {

  /** {674: {"msg": ["ws75"]}} — CIP-20 shaped metadata. */
  private static final byte[] METADATA =
      HexFormat.of().parseHex("a11902a2a1636d73678164777337" + "35");

  /** An empty native-script list. */
  private static final byte[] NO_SCRIPTS = {(byte) 0x80};

  private static byte[] bytes(int b, int n) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static byte[] concat(byte[]... parts) {
    int n = 0;
    for (byte[] p : parts) {
      n += p.length;
    }
    byte[] out = new byte[n];
    int at = 0;
    for (byte[] p : parts) {
      System.arraycopy(p, 0, out, at, p.length);
      at += p.length;
    }
    return out;
  }

  /** The aux value upstream Conway accepts: header, break, then the two fields outside it. */
  static byte[] quirkAux() {
    return concat(new byte[] {(byte) 0x9f, (byte) 0xff}, METADATA, NO_SCRIPTS);
  }

  /** The ordinary indefinite list, which upstream Conway (version 9) refuses. */
  static byte[] ordinaryIndefiniteAux() {
    return concat(new byte[] {(byte) 0x9f}, METADATA, NO_SCRIPTS, new byte[] {(byte) 0xff});
  }

  /** The definite list form, accepted at every version. */
  static byte[] definiteAux() {
    return concat(new byte[] {(byte) 0x82}, METADATA, NO_SCRIPTS);
  }

  /** A real-shaped transaction carrying {@code aux}: body, signed witness set, aux bytes. */
  record SignedTx(byte[] body, byte[] witnessSet, byte[] aux) {}

  static SignedTx signedTx(byte[] aux) {
    byte[] paymentSecret = bytes(5, Ed25519.SECRET_KEY_SIZE);
    byte[] paymentVkey = Ed25519.derivePublicKey(paymentSecret);
    byte[] address = concat(new byte[] {0x60}, Blake2b.hash224(paymentVkey)); // enterprise, test
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(bytes(7, 32))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(address)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeUInt(200_000)
            .writeUInt(7)
            .writeBytes(Blake2b.hash256(aux))
            .toByteArray();
    byte[] txId = Blake2b.hash256(body);
    byte[] witnessSet =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(paymentVkey)
            .writeBytes(Ed25519.sign(paymentSecret, txId))
            .toByteArray();
    return new SignedTx(body, witnessSet, aux);
  }

  /** A Conway block (era-tagged {@code [7, block]}) carrying {@code tx}, KES-signed header. */
  static byte[] conwayBlock(SignedTx tx) {
    Sum6Kes.SignKey kesKey = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kesKey);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    long slot = 2000;
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, bytes(4, 32), vrf.secretKey());

    BlockBody body =
        BlockForge.body(List.of(new RawTx(tx.body(), tx.witnessSet(), tx.aux(), true)));
    int bodySize =
        body.transactionBodies().length
            + body.transactionWitnessSets().length
            + body.auxiliaryDataSet().length
            + body.invalidTransactions().length;
    byte[] headerBody =
        BlockForge.headerBody(
            7,
            slot,
            bytes(6, 32),
            coldVkey,
            vrf.verificationKey(),
            cert,
            bodySize,
            BlockForge.bodyHash(body),
            opcert,
            10,
            0);
    byte[] header = BlockForge.forgeHeader(headerBody, kesKey, 0);
    byte[] block = BlockForge.assembleBlock(header, body);
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeEncoded(block)
        .toByteArray();
  }

  static List<byte[]> producerSegments(SignedTx tx) {
    BlockBody body =
        BlockForge.body(List.of(new RawTx(tx.body(), tx.witnessSet(), tx.aux(), true)));
    return List.of(
        body.transactionBodies(),
        body.transactionWitnessSets(),
        body.auxiliaryDataSet(),
        body.invalidTransactions());
  }

  private static Point pointOf(BlockView v) {
    return Point.at(v.header().slot(), v.header().headerHash());
  }

  /**
   * (+) A valid Conway block whose aux value is {@code 9f ff <metadata> <scripts>}: the segments
   * bean splits are the producer's, the body hash the header commits matches, the fetch boundary
   * accepts it, the transaction decodes with its verbatim aux bytes, and the {@code
   * auxiliary_data_hash} rule passes.
   */
  @Test
  void aConwayBlockWithTheHeaderFirstAuxListIsAdopted() {
    SignedTx tx = signedTx(quirkAux());
    byte[] raw = conwayBlock(tx);
    BlockView view = BlockView.decode(raw);

    List<byte[]> expected = producerSegments(tx);
    assertEquals(expected.size(), view.bodySegments().size(), "four body segments");
    for (int i = 0; i < expected.size(); i++) {
      assertArrayEquals(expected.get(i), view.bodySegments().get(i), "segment " + i);
    }
    assertTrue(view.bodyHashMatches(view.header().bodyHash()), "committed body hash");
    assertDoesNotThrow(
        () -> NodeFollower.validateFetchedBlock(0L, raw, view.header(), pointOf(view), null));

    ConwayBlockBody.BlockTransaction blockTx =
        ConwayBlockBody.decode(view.bodySegments()).transactions().get(0);
    assertTrue(blockTx.decoded(), String.valueOf(blockTx.decodeFailure()));
    assertArrayEquals(tx.body(), blockTx.bodyBytes(), "verbatim body");
    assertArrayEquals(quirkAux(), blockTx.auxBytes(), "verbatim aux");
    assertDoesNotThrow(
        () -> LedgerValidator.requireAuxiliaryData(blockTx.bodyBytes(), blockTx.auxBytes(), 10));
  }

  /** (+) The definite list form is accepted at every version (guard). */
  @Test
  void aConwayBlockWithADefiniteAuxListIsAdopted() {
    SignedTx tx = signedTx(definiteAux());
    byte[] raw = conwayBlock(tx);
    BlockView view = BlockView.decode(raw);
    assertTrue(view.bodyHashMatches(view.header().bodyHash()));
    ConwayBlockBody.BlockTransaction blockTx =
        ConwayBlockBody.decode(view.bodySegments()).transactions().get(0);
    assertTrue(blockTx.decoded());
    assertArrayEquals(definiteAux(), blockTx.auxBytes());
    assertDoesNotThrow(
        () -> LedgerValidator.requireAuxiliaryData(blockTx.bodyBytes(), blockTx.auxBytes(), 10));
  }

  /**
   * (−) The ordinary indefinite list {@code 9f <metadata> <scripts> ff} is undecodable for a Conway
   * node ("Excess terms in array", Decoder.hs:695-697), so a block carrying it is not a valid
   * Conway block and must not be adopted.
   */
  @Test
  void aConwayBlockWithTheOrdinaryIndefiniteAuxListIsRefused() {
    SignedTx tx = signedTx(ordinaryIndefiniteAux());
    byte[] raw = conwayBlock(tx);
    assertThrows(
        RuntimeException.class,
        () -> {
          BlockView view = BlockView.decode(raw);
          NodeFollower.validateFetchedBlock(0L, raw, view.header(), pointOf(view), null);
          ConwayBlockBody.BlockTransaction blockTx =
              ConwayBlockBody.decode(view.bodySegments()).transactions().get(0);
          if (!blockTx.decoded()) {
            throw blockTx.decodeFailure();
          }
          LedgerValidator.requireAuxiliaryData(blockTx.bodyBytes(), blockTx.auxBytes(), 10);
        });
  }
}
