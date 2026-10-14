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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.rewardAccount;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.txWithBody;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.filled;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Q4: the owners of a pool are a set. An owner counts once toward the pool's pledge and the
 * operator's share, however often a registration names it, and from Conway a registration that
 * names one twice does not decode.
 *
 * <p><b>The rules</b>, cardano-ledger {@code a8202cd7f3}:
 *
 * <ul>
 *   <li>{@code libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:461} — {@code
 *       sppOwners :: Set (KeyHash Staking)}; {@code :707} decodes it with {@code decCBOR};
 *   <li>{@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:942-952} —
 *       {@code decodeSet}: {@code decodeSetEnforceNoDuplicates} from decoder version 9 (the decode
 *       fails when the set is smaller than the number of elements read, {@code :1043-1052}), {@code
 *       Set.fromList} below it (a repeated element is dropped);
 *   <li>{@code libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:209-214} — {@code
 *       spssSelfDelegatedOwnersStake} sums the stake over {@code Set.elems selfDelegatedOwners}:
 *       one term per owner;
 *   <li>{@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:360, :387-392} — that sum is
 *       the pledge test and the operator's relative stake.
 * </ul>
 *
 * <p>The tag the relays run, {@code cardano-ledger-conway-1.22.1.0}, has the same rules ({@code
 * StakePool.hs:428, :560}, {@code Decoder.hs:917-927, :1018-1027}, {@code SnapShots.hs:200-205},
 * {@code Rewards.hs:360, :386-391}).
 *
 * <p>Before the fix the calculator added an owner's stake once per entry of the list, and both
 * certificate readers kept every entry. Hand-built inputs.
 */
final class Regression_q4_pool_owner_is_counted_once {

  private static final HexFormat HEX = HexFormat.of();

  // ---- the reward calculation ---------------------------------------------------------------

  private static final byte[] POOL = filled(28, 0xA1);
  private static final String POOL_HEX = HEX.formatHex(POOL);
  private static final Credential OWNER_A = Credential.keyHash(filled(28, 0x11));
  private static final Credential OWNER_B = Credential.keyHash(filled(28, 0x12));
  private static final Credential MEMBER = Credential.keyHash(filled(28, 0x13));
  private static final Credential REWARD = Credential.keyHash(filled(28, 0x14));

  /**
   * One epoch, one pool holding all the stake. {@code maxSupply = 2 000 000}, {@code reserves = 1
   * 000 000}, so {@code totalStake = 1 000 000}. {@code rho = 1/10}, {@code tau = 1/5}, {@code a0 =
   * 0}, {@code nOpt = 1}, no fees, {@code d = 0}, ten blocks of ten expected ({@code eta = 1}):
   * {@code deltaR1 = 100 000}, {@code R = 80 000}, {@code maxPool = 80 000}, apparent performance
   * 1, so the pool's pot is 80 000. Pledge 0, cost 2 000, margin 0.
   */
  private static RewardsCalculator.Result compute(
      Map<Credential, Long> stake, List<Credential> owners) {
    Map<Credential, byte[]> delegations = new java.util.HashMap<>();
    stake.keySet().forEach(c -> delegations.put(c, POOL));
    StakeSnapshot go = new StakeSnapshot(stake, delegations);
    Map<String, PoolParameters> pools =
        Map.of(POOL_HEX, new PoolParameters(0L, 2_000L, Ratio.ZERO, REWARD, owners));
    Pots pots = new Pots(0L, 1_000_000L, 0L);
    RewardParams rp = new RewardParams(Ratio.of(1, 10), Ratio.of(1, 5), Ratio.ZERO, 1L);
    return RewardsCalculator.compute(
        go, pools, Map.of(POOL_HEX, 10L), pots, 0L, rp, 20L, 200L, 2_000_000L);
  }

  private static final long POT = 80_000L;

  /**
   * The defect. Owner A holds 600 000 of the pool's 1 000 000, a member the other 400 000. The
   * operator's share is {@code cost + floor(ownerStake/poolStake * (pot - cost)) = 2 000 +
   * floor(6/10 * 78 000) = 48 800}, the member's {@code floor(4/10 * 78 000) = 31 200}: the pot,
   * exactly. With A's stake added once per entry the operator was paid {@code 2 000 + floor(12/10 *
   * 78 000) = 95 600}, more than the pot, the excess drawn from the reserves.
   */
  @Test
  void anOwnerNamedTwiceIsPaidAsOneOwner() {
    Map<Credential, Long> stake = Map.of(OWNER_A, 600_000L, MEMBER, 400_000L);
    RewardsCalculator.Result twice = compute(stake, List.of(OWNER_A, OWNER_A));
    assertEquals(48_800L, twice.rewards().get(REWARD), "the operator's share");
    assertEquals(31_200L, twice.rewards().get(MEMBER), "the member's share");
    assertEquals(POT, twice.effectiveRewards(), "the pool pays its pot, no more");
    RewardsCalculator.Result once = compute(stake, List.of(OWNER_A));
    assertEquals(once.rewards(), twice.rewards(), "the same rewards as with the owner named once");
    assertEquals(once.deltaReserves(), twice.deltaReserves(), "and the same draw on the reserves");
  }

  /** The valid neighbour: two owners, each delegating to the pool, both count. */
  @Test
  void distinctOwnersEachCount() {
    Map<Credential, Long> stake = Map.of(OWNER_A, 300_000L, OWNER_B, 300_000L, MEMBER, 400_000L);
    RewardsCalculator.Result two = compute(stake, List.of(OWNER_A, OWNER_B));
    assertEquals(48_800L, two.rewards().get(REWARD), "ownerStake = 300 000 + 300 000");
    assertEquals(31_200L, two.rewards().get(MEMBER));
    assertFalse(two.rewards().containsKey(OWNER_A), "an owner earns no member reward");
    assertFalse(two.rewards().containsKey(OWNER_B));
    assertEquals(POT, two.effectiveRewards());
  }

  // ---- the certificate ----------------------------------------------------------------------

  private static final byte[] OWNER = filled(28, 0x88);
  private static final byte[] OTHER = filled(28, 0x99);

  /** A body whose one certificate is a pool registration with the given {@code owners} item. */
  private static byte[] body(byte[] owners) {
    byte[] cert =
        cat(
            hex("8a03"),
            bstr(filled(28, 0xAA)),
            bstr(filled(32, 0xBB)),
            hex("0000" + "d81e820102"), // pledge, cost, margin 1/2
            rewardAccount(),
            owners,
            hex("80" + "f6")); // relays, metadata
    return TailFieldFixtures.cert(cert);
  }

  private static List<byte[]> segments(byte[] body) {
    return List.of(cat(hex("81"), body), hex("81a0"), hex("a0"), hex("80"));
  }

  private static List<byte[]> ownersOf(Transaction tx) {
    return ((Cert.PoolRegister) tx.certificates().certs().get(0)).owners();
  }

  /** The same 28 bytes under a one-byte and under a two-byte length: one key hash. */
  private static final byte[] WIDE_OWNER = cat(hex("59001c"), OWNER);

  private static final byte[][] REPEATED = {
    cat(hex("82"), bstr(OWNER), bstr(OWNER)),
    cat(hex("d9010282"), bstr(OWNER), bstr(OWNER)), // under the set tag
    cat(hex("82"), bstr(OWNER), WIDE_OWNER),
    cat(hex("83"), bstr(OWNER), bstr(OTHER), bstr(OWNER))
  };

  @Test
  void aConwayRegistrationThatRepeatsAnOwnerDoesNotDecode() {
    for (byte[] owners : REPEATED) {
      byte[] body = body(owners);
      String what = HEX.formatHex(owners, 0, 4);
      assertThrows(
          RuntimeException.class,
          () -> ConwayTx.decodeBody(body, false, ConwayTx.BodyLevel.TOP_LEVEL, 9),
          what);
      assertThrows(
          RuntimeException.class, () -> ConwayBlockBody.decode(segments(body)), what + " (block)");
      for (int major : new int[] {9, 11, 12}) {
        assertThrows(
            RuntimeException.class,
            () -> ConwayTx.decodeTransaction(txWithBody(body), major),
            what + " @" + major);
      }
    }
  }

  /** Below decoder version 9 the set is {@code Set.fromList}: the repeat is dropped. */
  @Test
  void aPreConwayRegistrationKeepsARepeatedOwnerOnce() {
    for (byte[] owners :
        new byte[][] {REPEATED[0], REPEATED[2], REPEATED[3]}) { // no set tag before Conway
      byte[] body = body(owners);
      Transaction tx = ConwayBlockBody.decode(segments(body), true).transactions().get(0).tx();
      List<byte[]> kept = ownersOf(tx);
      assertEquals(owners == REPEATED[3] ? 2 : 1, kept.size(), HEX.formatHex(owners, 0, 4));
      assertArrayEquals(OWNER, kept.get(0));
    }
  }

  /** The valid neighbour: distinct owners decode at every version, in wire order. */
  @Test
  void distinctOwnersDecodeAtEveryVersion() {
    byte[] body = body(cat(hex("82"), bstr(OWNER), bstr(OTHER)));
    for (boolean preConway : new boolean[] {false, true}) {
      Transaction tx = ConwayBlockBody.decode(segments(body), preConway).transactions().get(0).tx();
      List<byte[]> kept = ownersOf(tx);
      assertEquals(2, kept.size());
      assertArrayEquals(OWNER, kept.get(0));
      assertArrayEquals(OTHER, kept.get(1));
      assertTrue(
          tx.requiredKeyWitnesses().stream().anyMatch(w -> java.util.Arrays.equals(w, OTHER)),
          "every owner signs");
    }
    for (int major : new int[] {9, 11, 12}) {
      assertDoesNotThrow(
          () -> ConwayTx.decodeTransaction(txWithBody(body), major), "protocol major " + major);
    }
  }
}
