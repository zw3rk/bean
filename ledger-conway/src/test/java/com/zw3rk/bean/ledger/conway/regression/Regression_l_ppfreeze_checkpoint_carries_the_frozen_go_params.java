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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * L-PPFREEZE, the carriage half: the frozen pool parameters must survive both the places a {@link
 * StakeSnapshot} is produced and the one place it is persisted.
 *
 * <ul>
 *   <li>SNAP must freeze the CURRENT registration parameters into each new {@code mark}, so that
 *       two boundaries later the {@code go} snapshot pays from the parameters in force at its own
 *       freeze instant — the pool set ({@code poolVrfs}, WP12) and the parameters ({@code
 *       poolParams}) come from the same instant.
 *   <li>The checkpoint codec must carry them. Adding the field changes the on-disk layout, so the
 *       format goes to v7; a v2–v6 checkpoint must still decode, with {@code null} parameters and
 *       the documented fallback to the live map. A producer restart onto an existing checkpoint
 *       must not need a wipe.
 * </ul>
 */
final class Regression_l_ppfreeze_checkpoint_carries_the_frozen_go_params {

  private static final HexFormat HEX = HexFormat.of();

  private static final byte[] POOL = filled(28, 0xAA);
  private static final String POOL_HEX = HEX.formatHex(POOL);
  private static final byte[] VRF = filled(32, 0xBB);

  private static final Credential FROZEN_ACCOUNT = cred(0x01);
  private static final Credential NEW_ACCOUNT = cred(0x02);
  private static final Credential DELEGATOR = cred(0x03);

  private static final PoolParameters FROZEN =
      new PoolParameters(
          7_000_000_000_000L,
          34_000_000L,
          Ratio.of(1, 5),
          FROZEN_ACCOUNT,
          List.of(DELEGATOR),
          List.of());

  private static final PoolParameters REREGISTERED =
      new PoolParameters(
          7_000_000_000_000L, 0L, Ratio.of(0, 1), NEW_ACCOUNT, List.of(DELEGATOR), List.of());

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static Credential cred(int b) {
    return new Credential(false, filled(28, b));
  }

  /** A state with one delegating credential and one registered pool, ready to cross a boundary. */
  private static LedgerState live() {
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    LedgerState s = new LedgerState();
    s.seedSnapshots(empty, empty, empty, 100L);
    s.seedDelegations(Map.of(DELEGATOR, POOL));
    s.seedRegisteredStake(List.of(DELEGATOR));
    s.seedPoolVrfKeys(Map.of(POOL_HEX, VRF));
    s.seedPoolParams(Map.of(POOL_HEX, FROZEN));
    s.seedCurrentPoolParams(Map.of(POOL_HEX, FROZEN));
    s.seedPots(new Pots(0L, 8_000_000_000_000_000L, 0L));
    s.seedRewardParams(new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500));
    return s;
  }

  private static void reRegister(LedgerState s, PoolParameters params) {
    s.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new StakeDelegationCerts.PoolRegistration(POOL, VRF, params)),
            List.of()));
  }

  private static LedgerState.Snapshot.Snapshots snapshotsOf(LedgerState s) {
    return s.snapshot().snapshots().orElseThrow();
  }

  @Test
  @DisplayName(
      "(-) SNAP freezes the parameters in force at the freeze, and the rotation keeps them")
  void eachMarkCarriesTheParametersInForceAtItsOwnFreeze() {
    LedgerState s = live();

    s.tickEpoch(); // freeze mark #1, under the original parameters
    Map<String, PoolParameters> firstMark = snapshotsOf(s).mark().poolParams();
    assertNotNull(firstMark, "a self-frozen mark must carry its own pool parameters");
    assertEquals(
        FROZEN_ACCOUNT,
        firstMark.get(POOL_HEX).rewardAccount(),
        "the mark must capture the reward account registered at ITS freeze instant");

    reRegister(s, REREGISTERED);
    s.tickEpoch(); // freeze mark #2 (Conway SNAP before POOLREAP: still the original parameters)
    s.tickEpoch(); // freeze mark #3, the first after POOLREAP; mark #2 rotates down to `set`

    assertEquals(
        NEW_ACCOUNT,
        snapshotsOf(s).mark().poolParams().get(POOL_HEX).rewardAccount(),
        "the newer mark must capture the re-registered parameters");
    assertEquals(
        FROZEN_ACCOUNT,
        snapshotsOf(s).set().poolParams().get(POOL_HEX).rewardAccount(),
        "the rotation must not rewrite an older snapshot's frozen parameters — that is the whole"
            + " point of freezing them");
  }

  @Test
  @DisplayName("(-) a checkpoint round-trip preserves each snapshot's frozen parameters")
  void theCheckpointCarriesTheFrozenParameters() {
    LedgerState s = live();
    s.tickEpoch();
    reRegister(s, REREGISTERED);
    s.tickEpoch(); // POOLREAP activates the re-registration after this SNAP (Conway order)
    s.tickEpoch();

    byte[] cbor = LedgerStateCheckpointCodec.encode(s.snapshot());
    LedgerState restored = new LedgerState();
    restored.restore(LedgerStateCheckpointCodec.decode(cbor));

    assertEquals(
        NEW_ACCOUNT,
        snapshotsOf(restored).mark().poolParams().get(POOL_HEX).rewardAccount(),
        "the mark's frozen reward account must survive the checkpoint");
    assertEquals(
        FROZEN_ACCOUNT,
        snapshotsOf(restored).set().poolParams().get(POOL_HEX).rewardAccount(),
        "and so must the older snapshot's — restoring must not collapse them onto the live map");
    assertEquals(
        34_000_000L,
        snapshotsOf(restored).set().poolParams().get(POOL_HEX).cost(),
        "the whole reward-relevant row travels, not just the payee");
    assertEquals(
        Ratio.of(1, 5),
        snapshotsOf(restored).set().poolParams().get(POOL_HEX).margin(),
        "including the margin");

    assertArrayEquals(
        cbor,
        LedgerStateCheckpointCodec.encode(restored.snapshot()),
        "encode is byte-identical across a checkpoint round-trip");
  }

  @Test
  @DisplayName("(+) a v6 checkpoint still decodes, with no frozen parameters and no wipe")
  void aPreV7CheckpointStillDecodes() {
    LedgerState s = live();
    s.tickEpoch();

    byte[] v6 = downgradeToV6(LedgerStateCheckpointCodec.encode(s.snapshot()));

    LedgerState restored = new LedgerState();
    restored.restore(LedgerStateCheckpointCodec.decode(v6));

    assertNull(
        snapshotsOf(restored).mark().poolParams(),
        "a v6 checkpoint carries no frozen parameters; the reward calculation falls back to the"
            + " live map, which is exactly what that checkpoint's writer meant");
    assertNotNull(
        snapshotsOf(restored).mark().poolVrfs(),
        "the v3 frozen pool set must still arrive — v7 must not disturb the older fields");
    assertEquals(101L, restored.currentEpoch(), "the rest of the v6 payload decodes unchanged");
    assertTrue(
        restored.computeRewardUpdate(20L, 432_000L, 45_000_000_000_000_000L).isPresent(),
        "a restored pre-v7 checkpoint must still produce a reward update rather than throwing");
  }

  /**
   * Re-frame a v7 encoding as the v6 it extends: version 7 → 6 and each nested stake snapshot from
   * 4 elements back to 3, dropping the frozen parameters. The top-level arity is unchanged (v7 adds
   * nothing there). Built by re-reading what the encoder actually produced, so the fixture cannot
   * drift away from the format.
   */
  private static byte[] downgradeToV6(byte[] v7) {
    CborReader r = new CborReader(MemorySegment.ofArray(v7));
    long arity = r.readArrayHeader();
    CborWriter w = new CborWriter();
    w.writeArrayHeader(arity).writeText(r.readTextString());
    r.readUInt(); // the v7 version word
    w.writeUInt(6);

    // Payload item 0: the mark/set/go triple plus the epoch.
    r.readArrayHeader(); // 4
    w.writeArrayHeader(4);
    for (int snapshot = 0; snapshot < 3; snapshot++) {
      r.readArrayHeader(); // 4 in v7
      w.writeArrayHeader(3); // 3 in v6
      for (int field = 0; field < 3; field++) {
        w.writeEncoded(CborSegments.bytes(r.readRawItem()));
      }
      r.skipValue(); // drop the v7 frozen parameters
    }
    w.writeEncoded(CborSegments.bytes(r.readRawItem())); // currentEpoch

    // Every remaining payload item, verbatim.
    for (long i = 1; i < arity - 2; i++) {
      w.writeEncoded(CborSegments.bytes(r.readRawItem()));
    }
    return w.toByteArray();
  }
}
