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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * WS69 — {@link SnapshotLoader}'s per-pool snapshot row at two cardano-ledger pins.
 *
 * <p>cardano-ledger {@code d93c6546} (the Leios {@code prototype-2026w38a} pin, WS61 decision 2 /
 * {@code lode/.../ws61-upstream/cardano-ledger-d93c}) grows {@code StakePoolSnapShot} from 10 to 11
 * fields, inserting {@code spssBlsKey :: StrictMaybe BlsKeyState} between {@code spssVrf} (4) and
 * {@code spssPledge} — {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:260-291} (the record and {@code
 * encodeListLen 11}). Before this fix, {@link SnapshotLoader}'s row decoder always read index 5 as
 * {@code pledge} — a plain {@code UInt} — so on an 11-field w38a row it read the BLS key's CBOR
 * array header as a pledge amount instead (or threw, since {@code readUInt} rejects a non-integer
 * major type), the per-row exception propagated out of {@code readSnapshotPoolRows}, and the caller
 * ({@code SnapshotLoader#loadStakeSnapshot}) caught it and nulled <b>both</b> the frozen pool set
 * and the frozen pool parameters for the WHOLE snapshot — which silently reopens the
 * live-registration fallback in {@link LeiosLedgerCertVerifier#frozenKeyLookup}, so a w38a-booted
 * node's Leios committee would key itself from live registrations rather than the frozen snapshot
 * C2 requires.
 *
 * <p>The fix selects the row's shape from its own declared CBOR array length — 10 is the
 * live-network (mainnet/preview/preprod) shape unchanged, 11 is the w38a shape — never by peeking a
 * field's value. An arity that is neither throws loudly, naming the arity and the stream offset, so
 * a shape this loader does not know is never silently misread.
 */
final class Regression_ws69_snapshot_w38a_pool_row_arity {

  private static final HexFormat HEX = HexFormat.of();

  private static final byte[] POOL_A = filled(28, 0xA7);
  private static final byte[] VRF_A = filled(32, 0x1A);
  private static final byte[] ACCOUNT_CRED = filled(28, 0x95);
  private static final byte[] BLS_PUBKEY = filled(96, 0x5B);
  private static final byte[] BLS_POP = filled(48, 0x9F);
  private static final byte[] STAKER = filled(28, 0x01);

  private static final long PLEDGE = 1_000_000L;
  private static final long COST = 340_000_000L;
  private static final long REGISTERED_IN_EPOCH = 300L;
  private static final long STAKE = 500_000L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  // --- (+) the live-network 10-field row is unaffected --------------------------------------

  @Test
  void theLiveNetworkTenFieldRowStillDecodesUnchanged() {
    StakeSnapshot set = SnapshotLoader.loadStakeSnapshot(state(poolRowWriter(false, false)), 1);
    assertTrue(set.poolParams() != null, "a well-formed 10-field row must not null the frozen map");
    PoolParameters a = set.poolParams().get(HEX.formatHex(POOL_A));
    assertEquals(PLEDGE, a.pledge());
    assertEquals(COST, a.cost());
    assertEquals(HEX.formatHex(ACCOUNT_CRED), HEX.formatHex(a.rewardAccount().hash()));
    assertTrue(a.rawLeiosKey().isEmpty(), "the live-network shape has no BLS key slot at all");
    assertEquals(HEX.formatHex(VRF_A), HEX.formatHex(set.poolVrfs().get(HEX.formatHex(POOL_A))));
  }

  // --- (+) the w38a 11-field row, keyless seat -----------------------------------------------

  @Test
  void theW38aElevenFieldRowWithNoKeyDecodes() {
    StakeSnapshot set = SnapshotLoader.loadStakeSnapshot(state(poolRowWriter(true, false)), 1);
    assertTrue(
        set.poolParams() != null,
        "an 11-field w38a row with an empty BLS key slot must still decode its reward parameters");
    PoolParameters a = set.poolParams().get(HEX.formatHex(POOL_A));
    assertEquals(
        PLEDGE, a.pledge(), "pledge must be read from index 6, not index 5 (the key slot)");
    assertEquals(COST, a.cost());
    assertEquals(HEX.formatHex(ACCOUNT_CRED), HEX.formatHex(a.rewardAccount().hash()));
    assertTrue(a.rawLeiosKey().isEmpty(), "SNothing carries no key");
  }

  // --- (+) the w38a 11-field row carries its frozen key into the frozen committee ------------

  @Test
  void theW38aElevenFieldRowCarriesItsFrozenKeyToTheCommittee() {
    byte[] stateBytes = state(poolRowWriter(true, true));
    StakeSnapshot mark = SnapshotLoader.loadStakeSnapshot(stateBytes, 0);
    StakeSnapshot set = SnapshotLoader.loadStakeSnapshot(stateBytes, 1);
    StakeSnapshot go = SnapshotLoader.loadStakeSnapshot(stateBytes, 2);

    byte[] expectedRawKey = PoolParameters.encodeLeiosKey(BLS_PUBKEY, BLS_POP);
    PoolParameters a = set.poolParams().get(HEX.formatHex(POOL_A));
    assertArrayEquals(
        expectedRawKey,
        a.rawLeiosKey().orElseThrow(),
        "the frozen row's BlsKey (bksKey) is the verbatim [bstr96, bstr48] bean already models");

    // Seed a LedgerState exactly as a w38a bootstrap would and read the key back through the
    // SAME lookup node-app's producer/follower/certificate paths all share (L-CERTFOLLOW C2).
    LedgerState ledger = new LedgerState();
    ledger.seedSnapshots(mark, set, go, 302);
    Function<String, Optional<PoolParameters>> lookup =
        LeiosLedgerCertVerifier.frozenKeyLookup(ledger, 302, 374);
    assertArrayEquals(
        expectedRawKey,
        lookup.apply(HEX.formatHex(POOL_A)).flatMap(PoolParameters::rawLeiosKey).orElseThrow(),
        "the committee's own key lookup must see the w38a-frozen key, not fall back to a live"
            + " (non-existent) registration");
  }

  // --- (-) an arity that is neither 10 nor 11 fails loud, never silently -----------------------

  @Test
  void anUnrecognisedArityFailsLoudNamingTheArityAndOffset() {
    byte[] stateBytes = state(poolRowWriter12Fields());
    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () -> SnapshotLoader.loadPoolParameters(stateBytes, 1),
            "a 12-field row is neither known shape; it must not be silently misread as either");
    assertTrue(
        ex.getMessage().contains("12"), "the message must name the arity: " + ex.getMessage());
    assertTrue(
        ex.getMessage().contains("offset"), "the message must name the offset: " + ex.getMessage());

    // The bootstrap path that CATCHES this (loadStakeSnapshot) must degrade loudly — logged, not
    // silent — rather than crash the whole load; it already does (WS61 finding 2's companion
    // behaviour), verified here so the two codepaths cannot drift apart.
    StakeSnapshot degraded = SnapshotLoader.loadStakeSnapshot(stateBytes, 1);
    assertEquals(
        null, degraded.poolVrfs(), "an undecodable row degrades the WHOLE map, not a half");
    assertEquals(
        1,
        degraded.stake().size(),
        "the stake half of the snapshot (field 0) is read before the undecodable pool row"
            + " (field 1) and is unaffected by it");
    assertEquals(STAKE, degraded.stake().values().iterator().next());
  }

  // --- fixtures ---------------------------------------------------------------------------------

  /**
   * {@code [1, [ledgerState, headerState]]} down to {@code EpochState[2] = Snapshots = [mark, set,
   * go, fee]}, each {@code SnapShot = [{cred => [coin, poolId]}, {poolId => row}]} — the same
   * skeleton {@code Regression_156_snapshot_frozen_pool_set_keeps_sigma} verified against the real
   * decode path, parameterised over the per-pool row writer under test.
   */
  private static byte[] state(PoolRowWriter poolRow) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1) // snapshot encoding version
            .writeArrayHeader(1) // [ledgerState] (headerState omitted; never read)
            .writeArrayHeader(1) // telescope: one arm, the current era
            .writeArrayHeader(2) // current era = [bound, versioned]
            .writeUInt(0) // bound (skipped)
            .writeArrayHeader(2)
            .writeUInt(2) // versioned = [2, shelleyLedgerState]
            .writeArrayHeader(2)
            .writeUInt(0) // shelleyLedgerState = [tip(skipped), NewEpochState]
            .writeArrayHeader(4)
            .writeUInt(0) // nesEL
            .writeUInt(0) // nesBprev
            .writeUInt(0) // nesBcur
            .writeArrayHeader(3) // EpochState = [AccountState, LedgerState, Snapshots]
            .writeUInt(0) // AccountState (skipped)
            .writeUInt(0) // LedgerState (skipped)
            .writeArrayHeader(4); // Snapshots = [mark, set, go, fee]
    writeSnapShot(w, poolRow);
    writeSnapShot(w, poolRow); // set
    writeSnapShot(w, poolRow); // go
    return w.writeUInt(0).toByteArray(); // fee
  }

  private static void writeSnapShot(CborWriter w, PoolRowWriter poolRow) {
    w.writeArrayHeader(2)
        .writeMapHeader(1) // {credential => [coin, poolId]} — one staker, delegated to POOL_A
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(STAKER)
        .writeArrayHeader(2)
        .writeUInt(STAKE)
        .writeBytes(POOL_A);
    w.writeMapHeader(1);
    w.writeBytes(POOL_A);
    poolRow.write(w, VRF_A);
  }

  @FunctionalInterface
  private interface PoolRowWriter {
    void write(CborWriter w, byte[] vrf);
  }

  /** The live-network (mainnet/preview/preprod) 10-field row, unchanged by this fix. */
  private static PoolRowWriter poolRowWriter(boolean w38aShape, boolean withKey) {
    if (!w38aShape) {
      return (w, vrf) ->
          w.writeArrayHeader(10)
              .writeUInt(0) // 0 stake
              .writeUInt(0) // 1 relative stake
              .writeArrayHeader(0) // 2 owners
              .writeUInt(0) // 3 other stake measure
              .writeBytes(vrf) // 4 vrf
              .writeUInt(PLEDGE) // 5
              .writeUInt(COST) // 6
              .writeTag(30)
              .writeArrayHeader(2)
              .writeUInt(1)
              .writeUInt(50) // 7 margin = 1/50
              .writeUInt(0) // 8 (unused)
              .writeArrayHeader(2)
              .writeUInt(0)
              .writeBytes(ACCOUNT_CRED); // 9 rewardAccount
    }
    return (w, vrf) -> {
      w.writeArrayHeader(11)
          .writeUInt(0) // 0 stake
          .writeTag(30)
          .writeArrayHeader(2)
          .writeUInt(0)
          .writeUInt(1) // 1 stakeRatio
          .writeArrayHeader(0) // 2 selfDelegatedOwners
          .writeUInt(0) // 3 selfDelegatedOwnersStake
          .writeBytes(vrf); // 4 vrf
      if (withKey) {
        w.writeArrayHeader(1) // 5 StrictMaybe SJust
            .writeArrayHeader(2) // BlsKeyState = [bksKey, bksRegisteredIn]
            .writeArrayHeader(2)
            .writeBytes(BLS_PUBKEY)
            .writeBytes(BLS_POP) // bksKey = BlsKey = [bstr96, bstr48]
            .writeUInt(REGISTERED_IN_EPOCH); // bksRegisteredIn
      } else {
        w.writeArrayHeader(0); // 5 StrictMaybe SNothing
      }
      w.writeUInt(PLEDGE) // 6
          .writeUInt(COST) // 7
          .writeTag(30)
          .writeArrayHeader(2)
          .writeUInt(1)
          .writeUInt(50) // 8 margin = 1/50
          .writeUInt(0) // 9 numDelegators
          .writeArrayHeader(2)
          .writeUInt(0)
          .writeBytes(ACCOUNT_CRED); // 10 accountId
    };
  }

  /** A 12-field row — neither known shape — to prove an unrecognised arity fails loud. */
  private static PoolRowWriter poolRowWriter12Fields() {
    return (w, vrf) ->
        w.writeArrayHeader(12)
            .writeUInt(0) // 0
            .writeUInt(0) // 1
            .writeArrayHeader(0) // 2
            .writeUInt(0) // 3
            .writeBytes(vrf) // 4
            .writeArrayHeader(0) // 5 (looks like a keyless w38a slot, but the arity says otherwise)
            .writeUInt(PLEDGE) // 6
            .writeUInt(COST) // 7
            .writeTag(30)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeUInt(50) // 8
            .writeUInt(0) // 9
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(ACCOUNT_CRED) // 10
            .writeUInt(0); // 11 an extra trailing field neither shape declares
  }
}
