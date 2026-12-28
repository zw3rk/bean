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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Snapshot encoding v3 ({@code cardano-node 12.0.0}): {@code [3, [ledgerState, headerState,
 * third]]} with a bare {@code shelleyLedgerState = [tip, newEpochState, transition]} in the Conway
 * telescope arm (no {@code [2, ...]} wrapper). Mirrors the real Preview {@code 131742700/state}
 * header bytes. v1/v2 ({@code [ver, [ledgerState, headerState]]} with {@code [2,
 * shelleyLedgerState]}) must keep working unchanged.
 */
final class SnapshotLoaderV3Test {

  private static final long TIP_SLOT = 131_742_700L;
  private static final long TIP_BLOCK_NO = 5_002_408L;
  private static final long NES_EPOCH = 1524L;
  private static final long DONATION = 3_141_592L;

  private static byte[] filled(int value, int length) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static CborWriter nonceValue(CborWriter w, int fill) {
    return w.writeArrayHeader(2).writeUInt(1).writeBytes(filled(fill, 32));
  }

  private static CborWriter nonceNeutral(CborWriter w) {
    return w.writeArrayHeader(1).writeUInt(0);
  }

  /** {@code headerState = [annTip, chainDep]} with one Praos arm. */
  private static byte[] headerState(boolean barePraos) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2);
    // annTip: WithOrigin At -> [[era=6, [slot, hash, blockNo]]]
    w.writeArrayHeader(1).writeArrayHeader(2).writeUInt(6);
    w.writeArrayHeader(3).writeUInt(TIP_SLOT).writeBytes(filled(0xAB, 32)).writeUInt(TIP_BLOCK_NO);
    // chainDep telescope: [Current = [bound, praosState]]; v3 omits the [0, ...] wrapper.
    w.writeArrayHeader(1).writeArrayHeader(2).writeUInt(0);
    if (barePraos) {
      w.writeArrayHeader(8);
    } else {
      w.writeArrayHeader(2).writeUInt(0).writeArrayHeader(8);
    }
    w.writeUInt(0); // lastSlot (skipped)
    w.writeMapHeader(1).writeBytes(filled(0xCD, 28)).writeUInt(42L); // ocert counters
    nonceValue(w, 0xE1); // evolving
    nonceNeutral(w); // candidate
    nonceValue(w, 0xE4); // epoch nonce
    w.writeArrayHeader(1).writeUInt(0); // prevEpochNonce (skipped)
    nonceNeutral(w); // lab
    nonceValue(w, 0xE7); // lastEpochBlock
    return w.toByteArray();
  }

  private static CborWriter pparams(CborWriter w) {
    return w.writeArrayHeader(15)
        .writeUInt(44)
        .writeUInt(155_381)
        .writeUInt(0)
        .writeUInt(16_384)
        .writeUInt(0)
        .writeUInt(2_000_000)
        .writeUInt(500_000_000)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(4_310);
  }

  /**
   * Full-depth ledgerState down to PParams (and UTxOState[5] donation). {@code bareShelley} selects
   * the v3 bare {@code [tip, NES, transition]} form; otherwise {@code [2, [tip, NES]]}.
   */
  private static byte[] ledgerState(boolean bareShelley) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(1); // telescope: [Conway arm]
    w.writeArrayHeader(2)
        .writeArrayHeader(3)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0); // [bound, ...]
    if (!bareShelley) {
      w.writeArrayHeader(2).writeUInt(2); // versioned = [2, shelleyLedgerState]
      w.writeArrayHeader(2).writeUInt(0); // shelley = [tip, NES]
    } else {
      w.writeArrayHeader(3); // bare shelley = [tip, NES, transition]
      // tip like the real snapshot: [[slot, blockNo, hash]]
      w.writeArrayHeader(1)
          .writeArrayHeader(3)
          .writeUInt(TIP_SLOT)
          .writeUInt(TIP_BLOCK_NO)
          .writeBytes(filled(0xAB, 32));
    }
    // NewEpochState: v1/v2 [nesEL, nesBprev, nesBcur, EpochState]; v3 inserts a leading slot
    // (real Preview NES = [131742700, 1524, Bprev, Bcur, EpochState, Ru, Pd], array7).
    if (bareShelley) {
      w.writeArrayHeader(5).writeUInt(TIP_SLOT);
    } else {
      w.writeArrayHeader(4);
    }
    w.writeUInt(NES_EPOCH).writeMapHeader(0).writeMapHeader(0);
    // EpochState = [accountState, LedgerState]
    w.writeArrayHeader(2).writeUInt(0);
    // LedgerState = [certState, UTxOState]
    w.writeArrayHeader(2).writeUInt(0);
    // UTxOState = [utxo, deposited, fees, govState, instantStake, donation]
    w.writeArrayHeader(6).writeMapHeader(0).writeUInt(7).writeUInt(8);
    // ConwayGovState = [proposals, committee, constitution, PParams]
    w.writeArrayHeader(4).writeUInt(0).writeUInt(0).writeUInt(0);
    pparams(w);
    w.writeArrayHeader(0).writeUInt(DONATION);
    if (bareShelley) {
      w.writeArrayHeader(0); // transition
    }
    return w.toByteArray();
  }

  private static byte[] snapshot(long version, boolean bareShelley, long payloadArity) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(version);
    w.writeArrayHeader(payloadArity);
    w.writeEncoded(ledgerState(bareShelley));
    w.writeEncoded(headerState(bareShelley));
    if (payloadArity == 3) {
      w.writeUInt(0); // v3 third payload element (never read by these loaders)
    }
    return w.toByteArray();
  }

  private static void assertAllLoaders(byte[] state) {
    assertEquals(NES_EPOCH, SnapshotLoader.loadEpoch(state), "nesEL");
    ProtocolParams pp = SnapshotLoader.loadProtocolParams(state);
    assertEquals(44, pp.minFeeA());
    assertEquals(155_381, pp.minFeeB());
    assertEquals(2_000_000, pp.keyDeposit());
    assertEquals(4_310, pp.coinsPerUtxoByte());
    SnapshotLoader.ChainTip tip = SnapshotLoader.loadChainTip(state);
    assertEquals(TIP_SLOT, tip.point().slot());
    assertEquals(TIP_BLOCK_NO, tip.blockNo());
    assertArrayEquals(filled(0xAB, 32), tip.point().hash());
    PraosNonces nonces = SnapshotLoader.loadNonces(state);
    assertArrayEquals(filled(0xE1, 32), nonces.evolving().value(), "evolving nonce");
    assertEquals(0, nonces.candidate().value().length, "candidate nonce neutral");
    assertArrayEquals(filled(0xE4, 32), nonces.epoch().value(), "epoch nonce");
    assertArrayEquals(filled(0xE7, 32), nonces.lastEpochBlock().value(), "lastEpochBlock nonce");
    Map<String, Long> ocert = SnapshotLoader.loadOcertCounters(state);
    assertEquals(1, ocert.size());
    assertEquals(42L, ocert.get(HexFormat.of().formatHex(filled(0xCD, 28))), "ocert counter");
    assertEquals(DONATION, SnapshotGovStateLoader.loadUtxosDonation(state), "utxosDonation");
    assertTrue(SnapshotLoader.rawProtocolParams(state).length > 0);
    assertTrue(SnapshotLoader.rawConwayGovState(state).length > 0);
  }

  @Test
  void v3BareShelleyWithThreeElementPayloadLoads() {
    assertAllLoaders(snapshot(3, true, 3));
  }

  @Test
  void v3BareShelleyWithTwoElementPayloadLoads() {
    assertAllLoaders(snapshot(3, true, 2));
  }

  @Test
  void v1WrappedShelleyStillLoads() {
    assertAllLoaders(snapshot(1, false, 2));
  }

  @Test
  void v2WrappedShelleyStillLoads() {
    assertAllLoaders(snapshot(2, false, 2));
  }
}
