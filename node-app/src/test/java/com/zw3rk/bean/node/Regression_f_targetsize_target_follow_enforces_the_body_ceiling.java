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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * F-TARGETSIZE — the single-peer ({@code --target}) follow must enforce the receive-side body-size
 * ceiling too.
 *
 * <p>AR4-02 added the ceiling: a fetched block's header may not DECLARE a {@code block_body_size}
 * above {@code maxBlockBodySize}. It is upstream's Praos header rule ({@code bhviewBSize <=
 * maxBodySize}) on the very field the network already validated, so it can never reject a canonical
 * block; what it stops is an adversarial leader announcing an oversized body to make us fetch it.
 *
 * <p>{@link MultiPeerFollower} passed the live parameter. {@link NodeFollower}'s {@code flushBatch}
 * called the three-argument {@code FetchedBlockVerifier.verify}, whose {@code maxBlockBodySize} is
 * {@code 0} — the documented "unwired/tool path" value that DISABLES the check. Same follow loop,
 * same adversary, the ceiling off on one of the two paths.
 */
final class Regression_f_targetsize_target_follow_enforces_the_body_ceiling {

  private static final long MAGIC = 2L;

  /** (−) A header declaring more than the live ceiling is refused on the --target path. */
  @Test
  void anOversizedDeclaredBodyIsRefusedOnTheTargetPath() {
    Fixture f = fixture(9_000);

    ProtocolException ex =
        assertThrows(
            ProtocolException.class,
            () ->
                NodeFollower.validateFetchedBlock(
                    MAGIC, f.raw(), f.header(), f.point(), validatorWithCeiling(8_999)));

    assertTrue(ex.getMessage().contains("maxBlockBodySize"), ex.getMessage());
  }

  /** (+) A header at exactly the ceiling is canonical and must still be adopted. */
  @Test
  void aDeclaredBodyAtTheCeilingIsStillAccepted() {
    Fixture f = fixture(9_000);

    NodeFollower.validateFetchedBlock(
        MAGIC, f.raw(), f.header(), f.point(), validatorWithCeiling(9_000));
  }

  /**
   * (+) The ceiling is DERIVED from the live parameters, not a constant: an unwired validator
   * leaves it at 0 (the check off, matching the tool paths), a wired one yields the live value.
   */
  @Test
  void theCeilingComesFromTheLiveProtocolParameters() {
    assertEquals(0L, NodeFollower.receiveBodyCeiling(null), "unwired ⇒ the ceiling is not enforced");
    assertEquals(0L, NodeFollower.receiveBodyCeiling(new BlockValidator(null, null, -1)));
    assertEquals(90_112L, NodeFollower.receiveBodyCeiling(validatorWithCeiling(90_112)));
  }

  /** (+) With no parameters wired nothing is refused — an unwired follow is unchanged. */
  @Test
  void anUnwiredValidatorDoesNotRefuseAnything() {
    Fixture f = fixture(9_000);

    NodeFollower.validateFetchedBlock(MAGIC, f.raw(), f.header(), f.point(), (BlockValidator) null);
  }

  // ---- fixtures ------------------------------------------------------------------------------

  private record Fixture(byte[] raw, BlockHeader header, Point point) {}

  private static BlockValidator validatorWithCeiling(long maxBlockBodySize) {
    return new BlockValidator(null, paramsWithBodySize(maxBlockBodySize), 0);
  }

  /** Only {@code maxBlockBodySize} matters here; the 19-arg compat form zeroes the rest. */
  private static ProtocolParams paramsWithBodySize(long maxBlockBodySize) {
    return new ProtocolParams(
        44, // minFeeA
        155_381, // minFeeB
        0, // keyDeposit
        0, // poolDeposit
        16_384, // maxTxSize
        0, // coinsPerUtxoByte
        Ratio.ZERO, // minFeeRefScriptCostPerByte
        0, // collateralPercentage
        0, // maxValSize
        0, // maxCollateralInputs
        0, // maxTxExUnitsMem
        0, // maxTxExUnitsSteps
        0, // govActionDeposit
        null, // costModels
        Ratio.ZERO, // priceMem
        Ratio.ZERO, // priceSteps
        maxBlockBodySize,
        0, // maxBlockExUnitsMem
        0); // maxBlockExUnitsSteps
  }

  /** An empty-bodied Conway block whose header DECLARES {@code declaredBodySize}. */
  private static Fixture fixture(long declaredBodySize) {
    byte[] headerBytes = conwayHeader(42, declaredBodySize, bodyHashOf(EMPTY_BODY));
    byte[] raw = conwayBlock(headerBytes, EMPTY_BODY);
    BlockView view = BlockView.decode(raw);
    byte[] hash = Blake2b.hash256(headerBytes);
    return new Fixture(raw, view.header(), Point.at(42, hash));
  }

  private static final List<byte[]> EMPTY_BODY =
      List.of(
          new byte[] {(byte) 0x80}, // transaction_bodies = []
          new byte[] {(byte) 0x80}, // transaction_witness_sets = []
          new byte[] {(byte) 0xA0}, // auxiliary_data_set = {}
          new byte[] {(byte) 0x80}); // invalid_transactions = []

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  private static byte[] conwayHeader(long slot, long bodySize, byte[] bodyHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1) // 0 block_number
        .writeUInt(slot) // 1 slot
        .writeNull() // 2 prev_hash
        .writeBytes(filled(32, 0x11)) // 3 issuer_vkey
        .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44)) // 5 vrf_cert
        .writeUInt(bodySize) // 6 block_body_size — the DECLARED field the ceiling binds
        .writeBytes(bodyHash) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66)) // 8 operational_cert
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0) // 9 [protocol_version]
        .writeBytes(filled(448, 0x77)) // body_signature
        .toByteArray();
  }

  private static byte[] conwayBlock(byte[] header, List<byte[]> segments) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(1 + segments.size())
            .writeEncoded(header);
    for (byte[] seg : segments) {
      w.writeEncoded(seg);
    }
    return w.toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }
}
