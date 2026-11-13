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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.localclient.ChainNodeQueryState;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * ZD58 / HDR27-1: the header-size bound is the one in force at the header's epoch, not the flat
 * bound of the live tip, which lags a governance increase (it changes when the first block of the
 * new epoch is folded, after the header was judged). The per-peer validators take the block
 * validator's per-slot view ({@link MultiPeerFollowBoot#withPerSlotHeaderBound}), and the
 * from-genesis boot arms the same view on its {@link HeaderMonitor} ({@link
 * LedgerStage#armHeaderEnvelope}), which it left unwired.
 */
final class Regression_zd58_header_bound_follows_the_epoch {

  private static final byte[] ISSUER = filled(32, 0xAB);
  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);

  /** Live bound 100 (epoch 0); governance has raised it to 200 from epoch 1 (known ahead). */
  private static BlockValidator raisedAtEpoch1() {
    ProtocolParams old = new ProtocolParams(0, 0).withMaxBlockHeaderSize(100);
    BlockValidator v = new BlockValidator(new HashMap<>(), old, 0);
    v.setEpochOfSlot(slot -> slot / 10);
    v.scheduleProtocolParams(1, old.withMaxBlockHeaderSize(200), 10);
    return v;
  }

  private static PeerHeaderValidator flatValidator() {
    PeerHeaderValidator v =
        new PeerHeaderValidator(
            new PraosNonces(
                new Nonce(filled(32, 0x01)),
                new Nonce(filled(32, 0x02)),
                new Nonce(filled(32, 0x03)),
                new Nonce(filled(32, 0x04)),
                new Nonce(filled(32, 0x05))),
            0L,
            Map.of(HexFormat.of().formatHex(Blake2b.hash224(ISSUER)), 5L),
            -1L,
            Map.of(),
            TEN_SLOT_EPOCHS,
            2L,
            (r, n, s, l, k) -> true, // scripted crypto: accept (the size gate runs before it)
            100);
    v.setMaxBlockHeaderSize(() -> 100L); // the lagging flat bound of the live tip
    return v;
  }

  private static BlockHeader peerHeader(long slot, long opcert, int rawLength) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        slot,
        slot,
        new byte[0],
        ISSUER,
        filled(64, 0x20),
        1L,
        filled(32, 0x44),
        opcert,
        9L,
        0L,
        new byte[rawLength]);
  }

  /** (-) the flat bound refuses a header in the first slot of epoch 1 sized 150: the defect. */
  @Test
  void theFlatBoundRefusesAnHonestHeaderOfTheRaisedEpoch() {
    assertFalse(flatValidator().verify(peerHeader(10, 6, 150)));
  }

  /** (+) with the per-slot view the same header is admitted; the old epoch keeps the old bound. */
  @Test
  void thePerSlotBoundAdmitsTheRaisedEpochAndKeepsTheOldBoundBeforeIt() {
    BlockValidator bv = raisedAtEpoch1();
    PeerHeaderValidator inEpoch1 =
        MultiPeerFollowBoot.withPerSlotHeaderBound(Regression_zd58_header_bound_follows_the_epoch::flatValidator, bv).get();
    assertTrue(inEpoch1.verify(peerHeader(10, 6, 150)), "first slot of epoch 1: bound is 200");
    PeerHeaderValidator inEpoch0 =
        MultiPeerFollowBoot.withPerSlotHeaderBound(Regression_zd58_header_bound_follows_the_epoch::flatValidator, bv).get();
    assertFalse(inEpoch0.verify(peerHeader(9, 6, 150)), "last slot of epoch 0: bound is 100");
  }

  /** (-) the raised bound is still a bound: 250 is refused in epoch 1. */
  @Test
  void aHeaderOverTheRaisedBoundIsStillRefused() {
    PeerHeaderValidator v =
        MultiPeerFollowBoot.withPerSlotHeaderBound(Regression_zd58_header_bound_follows_the_epoch::flatValidator, raisedAtEpoch1()).get();
    assertFalse(v.verify(peerHeader(10, 6, 250)));
  }

  /** (+) no block validator: the factory is returned unchanged (the flat bound stays). */
  @Test
  void withoutABlockValidatorTheFactoryIsUnchanged() {
    java.util.function.Supplier<PeerHeaderValidator> base = Regression_zd58_header_bound_follows_the_epoch::flatValidator;
    assertTrue(MultiPeerFollowBoot.withPerSlotHeaderBound(base, null) == base);
  }

  /** HDR27-1 is armed on the from-genesis boot's HeaderMonitor, per slot, once a validator exists. */
  @Test
  void theFromGenesisBootArmsHdr27OnTheHeaderMonitor() throws Exception {
    byte[] raw = monitorHeader(100);
    ProtocolParams tight = new ProtocolParams(0, 0).withMaxBlockHeaderSize(raw.length - 1);
    BlockValidator bv = new BlockValidator(new HashMap<>(), tight, 0);
    bv.setEpochOfSlot(slot -> slot / 1000);
    FromGenesisParamFollower follower =
        FromGenesisParamFollower.armForTesting(
            B4Rig.b1State(), B4Rig.armed(new HashMap<>(), 1 << 20));

    HeaderMonitor armed = monitor();
    armed.setEnforce(true);
    LedgerStage.armHeaderEnvelope(follower, new ChainNodeQueryState(null), armed, bv);
    HeaderValidationException refused =
        assertThrows(HeaderValidationException.class, () -> armed.check(raw));
    assertTrue(refused.getMessage().contains("HeaderSizeTooLarge"), refused.getMessage());

    // (-) the same header against the follower's own (large, genesis) bound passes.
    HeaderMonitor flat = monitor();
    flat.setEnforce(true);
    LedgerStage.armHeaderEnvelope(follower, new ChainNodeQueryState(null), flat, null);
    assertTrue(flat.check(monitorHeader(100)), "within the genesis bound");
  }

  private static HeaderMonitor monitor() {
    PraosNonces nonces =
        new PraosNonces(
            new Nonce(filled(32, 0x0E)),
            Nonce.NEUTRAL,
            Nonce.NEUTRAL,
            Nonce.NEUTRAL,
            Nonce.NEUTRAL);
    byte[] poolId = Blake2b.hash224(ISSUER);
    return new HeaderMonitor(
        nonces,
        0,
        EpochSchedule.forNetwork("preview"),
        new PoolDistribution(
            List.of(new PoolDistribution.PoolStake(poolId, filled(32, 0x01), 1, 100, 1_000_000)),
            1_000_000),
        Map.of(HexFormat.of().formatHex(poolId), 5L),
        Ratio.of(1, 20),
        HeaderMonitor.randomnessStabilisationWindow(432),
        129_600,
        62,
        (raw, nonce, sigma, f, kesPeriod, maxKes, leadership, vrfHash) -> true);
  }

  private static byte[] monitorHeader(long slot) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(slot)
        .writeNull()
        .writeBytes(ISSUER)
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(4)
        .writeBytes(filled(32, 0x55))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x66))
        .writeUInt(6)
        .writeUInt(0)
        .writeBytes(filled(64, 0x77))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x88))
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
