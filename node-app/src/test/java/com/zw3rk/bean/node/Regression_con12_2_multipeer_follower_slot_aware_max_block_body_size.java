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
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * CON12-2: the multi-peer follow checked every candidate block against the live tip's {@code
 * maxBlockBodySize}, while single-peer {@code NodeFollower} judges a block under the bound in force
 * at its slot ({@code BlockValidator#maxBlockBodySizeAt}). A valid block in a new epoch after an
 * enacted increase was rejected with {@code DeclaredBodyTooLarge} on the multi-peer path.
 *
 * <p>The fetch-task rejection below fails pre-fix (the slot-unaware tip bound rejects the
 * post-increase block) and passes post-fix; the controls pass both pre- and post-fix.
 */
final class Regression_con12_2_multipeer_follower_slot_aware_max_block_body_size {

  private static final long SWITCH_SLOT = 1_000L;
  private static final long TIP_BOUND = 65_536L;
  private static final long RAISED_BOUND = 131_072L;
  private static final long BLOCK_SIZE = 90_000L;

  private static final List<byte[]> EMPTY_BODY_SEGMENTS =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  /** A bare Conway {@code header_body ‖ kes_sig} declaring {@code declaredBodySize}. */
  static byte[] bare(long blockNo, long slot, byte[] prevHash, long declaredBodySize) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeEncoded(
            prevHash.length == 0
                ? new byte[] {(byte) 0xf6}
                : new CborWriter().writeBytes(prevHash).toByteArray())
        .writeBytes(filled(32, 0xA0))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x40))
        .writeBytes(filled(80, 0x44))
        .writeUInt(declaredBodySize)
        .writeBytes(bodyHashOf(EMPTY_BODY_SEGMENTS))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  /** An ns8 era-tagged Conway header wrapping {@link #bare}. */
  static byte[] hdr(byte[] bareHeader) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bareHeader)
        .toByteArray();
  }

  /** An era-tagged Conway block whose headerHash matches {@code bareHeader}. */
  static byte[] conwayBlock(byte[] bareHeader) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(bareHeader)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static MultiPeerFollower follower() {
    MultiPeerFollower follower =
        new MultiPeerFollower(
            null,
            null,
            new MultiPeerSelection(ChainOrder.conway()),
            () -> {
              throw new IllegalStateException("no header validation on the fetch-check path");
            },
            8,
            addr -> {
              throw new IllegalStateException("no live connect in this unit test");
            },
            Point.ORIGIN,
            0L);
    follower.setMaxBlockBodySize(() -> TIP_BOUND);
    follower.setMaxBlockBodySizeForSlot(slot -> slot >= SWITCH_SLOT ? RAISED_BOUND : TIP_BOUND);
    return follower;
  }

  @Test
  void postIncreaseBlockPassesTheFetchCheck() {
    byte[] bareHeader = bare(4, SWITCH_SLOT, filled(32, 0x11), BLOCK_SIZE);
    BlockHeader header = BlockHeader.decode(hdr(bareHeader));
    assertEquals(BLOCK_SIZE, header.bodySize(), "fixture declares 90_000 bytes");

    Optional<MultiPeerFollower.CheckedFetch> result =
        follower().checkOnFetchTask(null, List.of(header), List.of(conwayBlock(bareHeader)));

    assertTrue(result.isPresent(), "the fetch check answers");
    assertTrue(
        result.get() instanceof MultiPeerFollower.CheckedFetch.Verified,
        "a 90_000-byte block at the raised-bound slot is accepted (was DeclaredBodyTooLarge)");
  }

  @Test
  void preIncreaseBlockIsStillRejected() {
    byte[] bareHeader = bare(4, SWITCH_SLOT - 1, filled(32, 0x11), BLOCK_SIZE);
    BlockHeader header = BlockHeader.decode(hdr(bareHeader));
    LongUnaryOperator ceiling = slot -> slot >= SWITCH_SLOT ? RAISED_BOUND : TIP_BOUND;

    assertEquals(TIP_BOUND, ceiling.applyAsLong(header.slot()));
    ProtocolException rejected =
        assertThrows(
            ProtocolException.class,
            () ->
                MultiPeerFollower.verifyFetchedForkBlock(
                    conwayBlock(bareHeader),
                    header,
                    ceiling.applyAsLong(header.slot()),
                    (view, p) -> {},
                    false));
    assertTrue(
        rejected.getMessage().contains("maxBlockBodySize"),
        "the pre-increase block still trips the 65_536 bound: " + rejected.getMessage());
  }

  @Test
  void oversizedBlockIsStillRejectedAfterTheIncrease() {
    byte[] bareHeader = bare(4, SWITCH_SLOT, filled(32, 0x11), 140_000L);
    BlockHeader header = BlockHeader.decode(hdr(bareHeader));
    LongUnaryOperator ceiling = slot -> slot >= SWITCH_SLOT ? RAISED_BOUND : TIP_BOUND;

    assertEquals(RAISED_BOUND, ceiling.applyAsLong(header.slot()));
    assertThrows(
        ProtocolException.class,
        () ->
            MultiPeerFollower.verifyFetchedForkBlock(
                conwayBlock(bareHeader),
                header,
                ceiling.applyAsLong(header.slot()),
                (view, p) -> {},
                false),
        "a 140_000-byte block still trips the raised 131_072 bound");
  }

  @Test
  void bootWiringResolvesTheBoundAtTheBlockSlot() {
    ProtocolParams base = SnapshotLoader.protocolParamsFromArray(ConwayProtocolParams.pparams());
    ProtocolParams small = withMaxBlockBodySize(base, TIP_BOUND);
    ProtocolParams big = withMaxBlockBodySize(base, RAISED_BOUND);
    BlockValidator validator = new BlockValidator(new HashMap<>(), base, 0);
    validator.setEpochOfSlot(slot -> slot < SWITCH_SLOT ? 0 : 1);
    validator.refreshProtocolParams(0, small);
    validator.refreshProtocolParams(1, big);
    SnapshotNodeQueryState qs = new SnapshotNodeQueryState((byte[]) null, (ChainReader) null);

    LongUnaryOperator source = MultiPeerFollowBoot.maxBlockBodySizeForSlotSource(qs, validator);
    assertEquals(TIP_BOUND, source.applyAsLong(SWITCH_SLOT - 1));
    assertEquals(RAISED_BOUND, source.applyAsLong(SWITCH_SLOT));

    // No validator: the live tip's bound (0 here — unwired query state disables the ceiling).
    LongUnaryOperator fallback = MultiPeerFollowBoot.maxBlockBodySizeForSlotSource(qs, null);
    assertEquals(0L, fallback.applyAsLong(SWITCH_SLOT));
  }

  private static ProtocolParams withMaxBlockBodySize(ProtocolParams base, long maxBlockBodySize) {
    return new ProtocolParams(
        base.minFeeA(),
        base.minFeeB(),
        base.keyDeposit(),
        base.poolDeposit(),
        base.maxTxSize(),
        base.coinsPerUtxoByte(),
        base.minFeeRefScriptCostPerByte(),
        base.collateralPercentage(),
        base.maxValSize(),
        base.maxCollateralInputs(),
        base.maxTxExUnitsMem(),
        base.maxTxExUnitsSteps(),
        base.govActionDeposit(),
        base.costModels(),
        base.priceMem(),
        base.priceSteps(),
        maxBlockBodySize,
        base.maxBlockExUnitsMem(),
        base.maxBlockExUnitsSteps(),
        base.drepDeposit(),
        base.eMax());
  }
}
