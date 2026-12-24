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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * cardano-node 12.0.0 / cardano-ledger #6381 ({@code GetPoolDistr2}, tag 36): a keyed pool's row
 * carries {@code BlsKeyState = [key192, registeredIn]} with the FROZEN set-snapshot key and the
 * registration epoch that snapshot froze — never the live stamp. A pool that rotates its BLS key
 * after the set snapshot froze must still report the frozen key with the frozen epoch (the {@code
 * leiosKeyStampFor(pool, currentEpoch)} floor, as {@code LeiosLedgerCertVerifier.frozenKeyLookup}
 * and {@code DebugEpochStateSplice.floorStampFor} read it); pairing the frozen key with the new
 * live epoch is the bug this pins. The codec half: under the 12.0.0 form a bare key with no
 * retained epoch is refused outright, never encoded as {@code [bstr192, bstr96]} where a client
 * decodes an {@code EpochNo} uint.
 */
final class Regression_node12_getpooldistr2_bls_frozen_epoch {

  private static final byte[] POOL = filled(28, 0xAA);
  private static final String POOL_HEX = java.util.HexFormat.of().formatHex(POOL);

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] pubKey(int b) {
    return filled(192, b);
  }

  private static PoolParameters paramsWithKey(int b) {
    return new PoolParameters(
            1_000L, 340L, Ratio.of(1, 50), Credential.keyHash(filled(28, 0x91)), List.of())
        .withLeiosKey(Optional.of(PoolParameters.encodeBlsKeyW49(pubKey(b), filled(96, b))));
  }

  private static void register(LedgerState s, int keyByte) {
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(Credential.keyHash(filled(28, 0x11)), POOL)),
            List.of(Credential.keyHash(filled(28, 0x11))),
            List.of(),
            List.of(new PoolRegistration(POOL, filled(32, 0x1A), paramsWithKey(keyByte))),
            List.of()));
  }

  private static byte[] baseAddress() {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) 0x22);
    return a;
  }

  /** Decodes the single row's fourth field: {@code [[key192, registeredIn]]}. */
  private static void assertFrozenBlsRow(byte[] poolDistr2, byte[] expectedKey, long expectedEpoch) {
    CborReader r = new CborReader(MemorySegment.ofArray(poolDistr2));
    assertEquals(2, r.readArrayHeader(), "[map, total]");
    assertEquals(1, r.readMapHeader(), "one pool row");
    assertArrayEquals(POOL, r.readByteString().toArray(ValueLayout.JAVA_BYTE));
    assertEquals(4, r.readArrayHeader(), "Dijkstra row has 4 fields");
    assertEquals(30, r.readTag());
    assertEquals(2, r.readArrayHeader());
    r.readUInt();
    r.readUInt();
    r.readUInt(); // coin
    r.readByteString(); // vrf
    assertEquals(1, r.readArrayHeader(), "SJust BlsKeyState");
    assertEquals(2, r.readArrayHeader(), "BlsKeyState [key, registeredIn] (#6381)");
    assertArrayEquals(expectedKey, r.readByteString().toArray(ValueLayout.JAVA_BYTE));
    assertEquals(expectedEpoch, r.readUInt(), "the epoch the frozen snapshot froze");
  }

  @Test
  @DisplayName(
      "(+) GetPoolDistr2 after a post-snapshot key rotation reports the frozen key and epoch")
  void frozenKeyWithFrozenEpochAfterRotation() {
    LeiosPrototype.arm(LeiosPrototype.V12_0);
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(LeiosPrototype.V12_0);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 100L);
    s.seedUtxo(new Transaction.Input(filled(32, 0xA0), 0), baseAddress(), 700L);

    register(s, 0x01); // K1 adopted in epoch 100
    assertEquals(Optional.of(100L), s.w42BlsStamp(POOL_HEX).map(LedgerState.W42BlsStamp::registeredIn));
    s.tickEpoch(); // 101: mark carries K1
    s.tickEpoch(); // 102: set = mark(101) froze K1@100
    assertEquals(Optional.of(100L), s.leiosKeyStampFor(POOL_HEX, 102L));

    register(s, 0x02); // rotation staged in 102 (re-registration writes only the future row)
    s.tickEpoch(); // 103: POOLUPDATE adopts K2 after SNAP, so the set still froze K1@100
    assertTrue(
        s.w42BlsStamp(POOL_HEX).map(st -> st.registeredIn() > 100L).orElse(false),
        "the live stamp has moved past the frozen epoch (the bug's precondition)");

    byte[] out = LedgerStakeQueries.poolDistr2(s, true, null);
    assertFrozenBlsRow(out, pubKey(0x01), 100L);
  }

  @Test
  @DisplayName("(-) the 12.0.0 codec form refuses a bare key with no retained epoch")
  void codecRefusesBareKeyUnderV12Form() {
    byte[] bare = PoolParameters.encodeBlsKeyW49(pubKey(0x03), filled(96, 0x03));
    var bareRow =
        new StakingQueryCodec.IndividualPoolStake(
            POOL, 700L, filled(32, 0x55), Optional.of(bare));
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () -> StakingQueryCodec.encodePoolDistr(List.of(bareRow), 700L, true, 700L, true));
    assertTrue(refused.getMessage().contains("BlsKeyState"), refused.getMessage());

    // The keyed form encodes [[key192, registeredIn]] exactly.
    var keyedRow =
        new StakingQueryCodec.IndividualPoolStake(
            POOL,
            700L,
            filled(32, 0x55),
            Optional.of(bare),
            Optional.of(new StakingQueryCodec.BlsKeyState(pubKey(0x03), 100L)));
    byte[] out =
        StakingQueryCodec.encodePoolDistr(List.of(keyedRow), 700L, true, 700L, true);
    assertFrozenBlsRow(out, pubKey(0x03), 100L);
  }
}
