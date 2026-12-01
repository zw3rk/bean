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
package com.zw3rk.bean.node.genesis;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * B3.1a offline σ gate (lode/plan/leios-block-adoption-milestone.md) — the from-genesis
 * stake-distribution pipeline computes each pool's σ <b>exactly, by construction</b> on a
 * magic-164 Leios/Dijkstra {@code shelley-genesis.json}. Mirrors {@code
 * SyntheticSigmaExactnessTest} (ledger-conway), but drives the production from-genesis seed {@link
 * GenesisStakeDistribution#seedInto} → {@link LedgerState#poolDistributionForEpoch} instead of the
 * live-ledger primitives — so it pins the exact σ a magic-164 producer would elect with.
 *
 * <p>Unlike {@code GenesisProducerSeedTest} (a single pool, σ=1) this uses <b>two pools of distinct
 * stake</b> so the per-pool σ ratios (7/10, 3/10) are non-trivial and hand-computable, and it pins
 * that undelegated funds — an enterprise address (no stake credential) and a base address whose
 * stake credential is not in {@code staking.stake} — are excluded from every pool's σ and from the
 * total active stake. Purely offline, CI-able, no snapshot/node/network.
 */
final class SyntheticLeiosSigmaExactnessTest {

  private static final HexFormat HEX = HexFormat.of();

  // Two registered pools with DISTINCT delegated stake, plus two undelegated funds (excluded).
  private static final String POOL_A = hex(28, 0xA1);
  private static final String POOL_A_VRF = hex(32, 0xB1);
  private static final String POOL_B = hex(28, 0xA2);
  private static final String POOL_B_VRF = hex(32, 0xB2);
  private static final String CRED_A = hex(28, 0xC1); // delegates to POOL_A
  private static final String CRED_B = hex(28, 0xC2); // delegates to POOL_B
  private static final String CRED_UNDELEGATED = hex(28, 0xCE); // base addr, NOT in staking.stake

  private static final long STAKE_A = 700_000L;
  private static final long STAKE_B = 300_000L;
  private static final long ENTERPRISE_COIN = 999_000L; // no stake credential ⇒ excluded
  private static final long UNDELEGATED_COIN = 555_000L; // has a cred, but not delegated ⇒ excluded

  private static byte[] fill(int n, int b) {
    byte[] out = new byte[n];
    for (int i = 0; i < n; i++) {
      out[i] = (byte) (b + i);
    }
    return out;
  }

  private static String hex(int n, int b) {
    return HEX.formatHex(fill(n, b));
  }

  /** A CIP-19 base address (57B): header 0x00, arbitrary payment cred [1,29), stake cred [29,57). */
  private static String baseAddr(String stakeCredHex) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    for (int i = 0; i < 28; i++) {
      a[1 + i] = (byte) (0x40 + i);
    }
    System.arraycopy(HEX.parseHex(stakeCredHex), 0, a, 29, 28);
    return HEX.formatHex(a);
  }

  /** An enterprise address (29B): header 0x60 (key payment, NO stake half) ⇒ no σ contribution. */
  private static String enterpriseAddr(int payByte) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    System.arraycopy(fill(28, payByte), 0, a, 1, 28);
    return HEX.formatHex(a);
  }

  /** A magic-164 Leios/Dijkstra shelley-genesis: two delegated pools + two undelegated funds. */
  private static String genesisJson() {
    return "{"
        + "\"networkMagic\": 164, \"networkId\": \"Testnet\","
        + " \"epochLength\": 432000, \"slotLength\": 1, \"activeSlotsCoeff\": 0.05,"
        + " \"securityParam\": 2160, \"slotsPerKESPeriod\": 129600, \"maxKESEvolutions\": 62,"
        + " \"updateQuorum\": 1, \"maxLovelaceSupply\": 2000000000000,"
        + " \"systemStart\": \"2024-01-01T00:00:00Z\","
        + " \"protocolParams\": {\"protocolVersion\": {\"major\": 12, \"minor\": 0},"
        + "   \"decentralisationParam\": 0, \"rho\": 0.003, \"tau\": 0.2, \"a0\": 0.3, \"nOpt\": 150,"
        + "   \"minFeeA\": 44, \"minFeeB\": 155381, \"maxBlockBodySize\": 90112, \"maxTxSize\": 16384,"
        + "   \"maxBlockHeaderSize\": 1100, \"keyDeposit\": 2000000, \"poolDeposit\": 500000000,"
        + "   \"minPoolCost\": 0},"
        + " \"genDelegs\": {},"
        + " \"initialFunds\": {"
        + "   \"" + baseAddr(CRED_A) + "\": " + STAKE_A + ","
        + "   \"" + baseAddr(CRED_B) + "\": " + STAKE_B + ","
        + "   \"" + baseAddr(CRED_UNDELEGATED) + "\": " + UNDELEGATED_COIN + ","
        + "   \"" + enterpriseAddr(0xD9) + "\": " + ENTERPRISE_COIN
        + " },"
        + " \"staking\": {"
        + "   \"pools\": {"
        + "     \"" + POOL_A + "\": {\"publicKey\": \"" + POOL_A + "\", \"vrf\": \"" + POOL_A_VRF
        + "\", \"pledge\": 0, \"cost\": 0, \"margin\": 0, \"rewardAccount\": \"\", \"owners\": [],"
        + " \"relays\": []},"
        + "     \"" + POOL_B + "\": {\"publicKey\": \"" + POOL_B + "\", \"vrf\": \"" + POOL_B_VRF
        + "\", \"pledge\": 0, \"cost\": 0, \"margin\": 0, \"rewardAccount\": \"\", \"owners\": [],"
        + " \"relays\": []}"
        + "   },"
        + "   \"stake\": {\"" + CRED_A + "\": \"" + POOL_A + "\", \"" + CRED_B + "\": \"" + POOL_B
        + "\"}"
        + " }"
        + "}";
  }

  private static PoolDistribution.PoolStake poolOf(PoolDistribution pd, String poolIdHex) {
    return pd.pools().stream()
        .filter(p -> HEX.formatHex(p.poolId()).equals(poolIdHex))
        .findFirst()
        .orElseThrow(() -> new AssertionError("pool absent from distribution: " + poolIdHex));
  }

  @Test
  void perPoolSigmaFromGenesisIsExactlyTheDistinctDelegatedStake() {
    LedgerState ls = new LedgerState();
    GenesisStakeDistribution.seedInto(ls, ShelleyGenesisInjection.parse(genesisJson()));
    assertEquals(0L, ls.currentEpoch());

    PoolDistribution pd = ls.poolDistributionForEpoch(0L).orElseThrow();
    PoolDistribution.PoolStake a = poolOf(pd, POOL_A);
    PoolDistribution.PoolStake b = poolOf(pd, POOL_B);

    // Absolute stake = the delegated initial funds, exactly.
    assertEquals(STAKE_A, a.totalStake(), "POOL_A absolute stake");
    assertEquals(STAKE_B, b.totalStake(), "POOL_B absolute stake");

    // σ by construction: numerator = the pool's active stake, denominator = the total active stake
    // (700k + 300k = 1M) ⇒ σ(A) = 700k/1M = 7/10, σ(B) = 300k/1M = 3/10.
    long totalActive = STAKE_A + STAKE_B;
    assertEquals(STAKE_A, a.stakeNumerator(), "σ(POOL_A) numerator");
    assertEquals(totalActive, a.stakeDenominator(), "σ(POOL_A) denominator = total active stake");
    assertEquals(STAKE_B, b.stakeNumerator(), "σ(POOL_B) numerator");
    assertEquals(totalActive, b.stakeDenominator(), "σ(POOL_B) denominator = total active stake");

    // The VRF key each pool is seeded with (used at leader election) is the genesis one.
    assertEquals(POOL_A_VRF, HEX.formatHex(a.vrfKeyHash()));
    assertEquals(POOL_B_VRF, HEX.formatHex(b.vrfKeyHash()));
  }

  @Test
  void undelegatedAndEnterpriseFundsAreExcludedFromSigma() {
    LedgerState ls = new LedgerState();
    GenesisStakeDistribution.seedInto(ls, ShelleyGenesisInjection.parse(genesisJson()));
    PoolDistribution pd = ls.poolDistributionForEpoch(0L).orElseThrow();

    // Total active stake counts ONLY the two delegated pools (700k + 300k). The enterprise fund
    // (no stake credential) and the base fund whose credential is not in staking.stake are excluded
    // — even though together they hold 999k + 555k = 1.554M of raw coin.
    assertEquals(STAKE_A + STAKE_B, pd.totalActiveStake(), "only delegated stake is active");
    assertEquals(2, pd.pools().size(), "exactly the two registered pools appear");
  }
}
