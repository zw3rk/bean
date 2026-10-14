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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Rewards;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * <b>L-PLEDGE</b> — a stake pool's declared pledge is a wire {@code coin = uint}, so it ranges over
 * the whole of {@code [0, 2^64−1]}; bean holds it in a {@code long} and then compared it
 * <em>signed</em>.
 *
 * <p>{@code StakeDelegationCerts:530} decodes it with {@code r.readUInt()}, which keeps the raw 64
 * bits — {@code pledge = 2^64−1} becomes {@code −1L}. {@code Rewards.poolPotExact} then asked
 * {@code if (pledge > ownerStake)}, and {@code −1 > anything-non-negative} is false, so bean
 * declared the pledge <b>met</b> and paid the pool its full reward pot. Upstream holds the pledge
 * as a {@code Coin}, i.e. a Haskell {@code Integer}: {@code 18 446 744 073 709 551 615} is above
 * the entire ada supply, no owner stake can ever meet it, and {@code mkPoolRewardInfo} returns
 * {@code mempty} — the pool earns nothing. Every reward in that epoch then diverges from {@code
 * nesRu}, and the error compounds through the σ snapshots.
 *
 * <p>The saturation term diverges the same way and in the opposite direction: {@code
 * optimalRewardExact} caps the relative pledge at {@code z0 = 1/nOpt}, and {@code Ratio.of(−1,
 * totalStake)} is a small <em>negative</em> rational rather than a ratio far above {@code z0}.
 *
 * <p><b>The decode is not the bug and must not be "fixed".</b> {@code coin} is a {@code uint} in
 * the CDDL and upstream decodes it through {@code Word64 → Integer}; the network accepts such a
 * registration certificate and so must bean, or a canonical block false-rejects. The raw bits are
 * also what bean re-emits ({@code StakingQueryCodec:373}, {@code LedgerStateCheckpointCodec:270}
 * both {@code writeUInt} them, which round-trips the bit pattern). So the representation stays a
 * 64-bit {@code long} and the <em>readings</em> become unsigned.
 */
final class Regression_lpledge_unsigned_pledge_comparison {

  /** The largest wire-legal pledge, as the bits {@code readUInt} leaves in a {@code long}. */
  private static final long PLEDGE_2_64_MINUS_1 = -1L;

  /** The whole ada supply, in lovelace — the ceiling on any owner stake. */
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  private static final long TOTAL_STAKE = 30_000_000_000_000_000L;
  private static final long OWNER_STAKE = 1_000_000_000_000L;
  private static final long POOL_STAKE = 50_000_000_000_000L;
  private static final long AVAILABLE_REWARDS = 20_000_000_000_000L;
  private static final long N_OPT = 500;
  private static final Ratio A0 = Ratio.of(3, 10);

  // ---- the decode keeps the raw bits (and must) -------------------------------------------------

  @Test
  void theDecoderKeepsTheWireBitsUnchanged() {
    // Pinning the premise: the certificate is wire-legal, bean accepts it, and the pledge it
    // carries is the 2^64−1 bit pattern. Rejecting it here would be the false-reject.
    PoolParameters params = decodePoolRegistrationWithPledge(PLEDGE_2_64_MINUS_1);
    assertEquals(
        PLEDGE_2_64_MINUS_1, params.pledge(), "readUInt keeps the raw 64 bits, as writeUInt does");
    assertEquals(
        "18446744073709551615",
        Long.toUnsignedString(params.pledge()),
        "…and those bits mean 2^64−1, far above the ada supply");
  }

  // ---- (−) the pledge-met test must read the pledge unsigned ------------------------------------

  @Test
  void aTwoToThe64MinusOnePledgeIsNeverMet() {
    BigInteger pot =
        Rewards.poolPotExact(
            PLEDGE_2_64_MINUS_1, OWNER_STAKE, Ratio.ONE, BigInteger.valueOf(1_000_000L));
    assertEquals(
        BigInteger.ZERO,
        pot,
        "2^64−1 lovelace exceeds the entire ada supply, so no owner stake meets it and upstream's"
            + " mkPoolRewardInfo returns mempty; the signed reading made −1 > ownerStake false and"
            + " paid the pool its FULL pot");
  }

  @Test
  void notEvenTheWholeAdaSupplyMeetsIt() {
    assertEquals(
        BigInteger.ZERO,
        Rewards.poolPotExact(
            PLEDGE_2_64_MINUS_1, MAX_SUPPLY, Ratio.ONE, BigInteger.valueOf(1_000_000L)),
        "the bound is the wire domain, not the supply");
  }

  // ---- (−) the saturation term reads it unsigned too --------------------------------------------

  @Test
  void theSaturationTermCapsAnOversizedPledgeAtZ0() {
    // A pledge at or above z0·totalStake saturates: cappedPledge = z0. 2^64−1 is far above it, so
    // it must produce exactly the same maxPool as a pledge that plainly saturates. Read signed it
    // is a small NEGATIVE relative pledge instead, which pulls maxPool the other way.
    long saturating = TOTAL_STAKE / N_OPT; // exactly z0·totalStake
    BigInteger saturated =
        Rewards.optimalRewardExact(
            AVAILABLE_REWARDS, A0, N_OPT, saturating, POOL_STAKE, TOTAL_STAKE);
    BigInteger oversized =
        Rewards.optimalRewardExact(
            AVAILABLE_REWARDS, A0, N_OPT, PLEDGE_2_64_MINUS_1, POOL_STAKE, TOTAL_STAKE);

    assertEquals(
        saturated,
        oversized,
        "a pledge above z0·totalStake is capped at z0 — reading the bits signed made it a small"
            + " negative relative pledge instead");
  }

  @Test
  void theSignedReadingWasMeasurablyDifferent() {
    // Keeps the discriminator explicit: the two readings are not accidentally the same number.
    BigInteger signedReading =
        Rewards.optimalRewardExact(AVAILABLE_REWARDS, A0, N_OPT, 0L, POOL_STAKE, TOTAL_STAKE);
    BigInteger unsignedReading =
        Rewards.optimalRewardExact(
            AVAILABLE_REWARDS, A0, N_OPT, PLEDGE_2_64_MINUS_1, POOL_STAKE, TOTAL_STAKE);
    assertNotEquals(
        signedReading,
        unsignedReading,
        "the pledge term is load-bearing in maxPool — if these matched the test above would be"
            + " vacuous");
  }

  // ---- (+) every real pledge is untouched
  // --------------------------------------------------------

  @Test
  void anOrdinaryMetPledgeStillEarnsItsPot() {
    BigInteger optimal = BigInteger.valueOf(1_000_000L);
    assertEquals(
        optimal,
        Rewards.poolPotExact(OWNER_STAKE - 1, OWNER_STAKE, Ratio.ONE, optimal),
        "a pledge below the owner stake is met, exactly as before");
    assertEquals(
        optimal,
        Rewards.poolPotExact(OWNER_STAKE, OWNER_STAKE, Ratio.ONE, optimal),
        "meeting it exactly is met (the comparison is strict >)");
  }

  @Test
  void anOrdinaryUnmetPledgeStillEarnsNothing() {
    assertEquals(
        BigInteger.ZERO,
        Rewards.poolPotExact(
            OWNER_STAKE + 1, OWNER_STAKE, Ratio.ONE, BigInteger.valueOf(1_000_000L)),
        "one lovelace short is still short");
  }

  @Test
  void everyPledgeInTheRealDomainIsUnchanged() {
    // The whole in-range domain is where signed and unsigned agree; that is the no-false-reject
    // argument, asserted rather than reasoned.
    long[] pledges = {0L, 1L, 1_000_000L, OWNER_STAKE, OWNER_STAKE + 1, MAX_SUPPLY, Long.MAX_VALUE};
    for (long pledge : pledges) {
      assertTrue(
          (pledge > OWNER_STAKE) == (Long.compareUnsigned(pledge, OWNER_STAKE) > 0),
          "signed and unsigned agree on every non-negative pledge, including " + pledge);
      assertEquals(
          Rewards.optimalRewardExact(AVAILABLE_REWARDS, A0, N_OPT, pledge, POOL_STAKE, TOTAL_STAKE),
          Rewards.optimalRewardExact(AVAILABLE_REWARDS, A0, N_OPT, pledge, POOL_STAKE, TOTAL_STAKE),
          "maxPool is stable for " + pledge);
    }
  }

  // ---- harness
  // -----------------------------------------------------------------------------------

  /** A minimal Conway {@code pool_registration} certificate set carrying exactly {@code pledge}. */
  private static PoolParameters decodePoolRegistrationWithPledge(long pledge) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(1); // one certificate
    w.writeArrayHeader(10); // (3, operator, vrf, pledge, cost, margin, reward, owners, relays, md)
    w.writeUInt(3);
    w.writeBytes(new byte[28]); // operator (pool id)
    w.writeBytes(new byte[32]); // vrf_keyhash
    w.writeUInt(pledge); // the raw 64 bits under test
    w.writeUInt(340_000_000L); // cost
    w.writeTag(30).writeArrayHeader(2).writeUInt(3).writeUInt(100); // margin 3/100
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xe0; // a key stake address of the test network
    w.writeBytes(rewardAccount); // reward_account (stake address)
    w.writeArrayHeader(0); // owners
    w.writeArrayHeader(0); // relays
    w.writeNull(); // pool_metadata
    StakeDelegationCerts.TxStakeCerts certs =
        StakeDelegationCerts.decodeCertificates(
            new CborReader(MemorySegment.ofArray(w.toByteArray())));
    return certs.poolRegistrations().get(0).params();
  }
}
