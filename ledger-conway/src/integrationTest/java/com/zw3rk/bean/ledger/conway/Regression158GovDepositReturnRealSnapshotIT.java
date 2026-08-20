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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * #158 — <b>confirmation on real Preview data</b> that the governance-action deposit return fix
 * resolves the σ false-reject of canonical block 4,411,744 (pool1397kpa7, epoch 1337).
 *
 * <p>It seeds a {@link LedgerState} from a <b>real</b> Preview <b>epoch-1330</b> snapshot's ledger
 * state (slot 114,916,101) exactly as {@code FullNodeMain.buildLedgerStateTracker} does — including
 * the #158 seeds (proposal deposits from the gov state, {@code govActionLifetime}) — then ticks the
 * epoch boundaries (with a {@code null} reward update, so the <em>only</em> reward movement is a
 * deposit return). At epoch 1330 the on-chain credential {@code 104b7df2…} still has its {@code
 * TreasuryWithdrawals} action tabled (deposit 100,000,000,000 = 100k ADA; proposed epoch 1303,
 * {@code gasExpiresAfter = 1303 + govActionLifetime(30) = 1333}). cardano-ledger removes a gov
 * action — and returns its deposit — when {@code gasExpiresAfter < reCurrentEpoch} ({@code
 * Conway/Rules/Ratify.hs:357}, cardano-ledger {@code 9edd1c66}), and {@code reCurrentEpoch} is the
 * epoch that just <b>completed</b>, one behind the boundary being entered: {@code
 * setFreshDRepPulsingState eNo} builds the pulser at the boundary <em>into</em> {@code eNo} with
 * {@code dpCurrentEpoch = epochNo} ({@code Conway/Rules/Epoch.hs:372}) and it is consumed one
 * boundary later, supplying {@code reCurrentEpoch = dpCurrentEpoch} ({@code
 * Governance/DRepPulser.hs:404}). So removal is at the boundary entering {@code expiresAfter + 2} =
 * <b>epoch 1335</b> ({@code 1333 < reCurrentEpoch 1334}), with the return applied <em>after</em>
 * SNAP ({@code Epoch.hs}: SNAP precedes {@code returnProposalDeposits}). The fix must return that
 * deposit to 104b7df2's reward balance entering epoch 1335 — exactly the {@code ~100,000,000,000}
 * that pool1397kpa7's σ was short of canonical at epoch 1337 (the reject gap was {@code
 * 100,000,271,293}); post-SNAP at 1335, it first reaches a frozen σ at 1337, the epoch of the
 * reject. (Koios's {@code dropped_epoch=1335} is the ledger removal; its {@code
 * expired_epoch=1334} is the epoch after {@code gasExpiresAfter}, one <em>before</em> the removal
 * boundary. An earlier revision of this file had the two the other way round — asserting 1334 and
 * dismissing 1335 as a db-sync lag — which is the same off-by-one the production fix corrected.)
 *
 * <p>This is the real-data counterpart to the synthetic {@code
 * Regression_158_gov_deposit_refund_sigma}: the synthetic test proves the mechanism with a
 * hand-computable σ; this proves it on the <em>actual</em> proposal/credential that caused #158,
 * through the production seed + tick path, with no network and no block replay (the return is on
 * the reward half, independent of UTxO movement, so the 600 MB {@code tables} are not needed).
 *
 * <p><b>Skipped</b> unless the snapshot state is present (a ~32 MB local artifact, gitignored).
 */
final class Regression158GovDepositReturnRealSnapshotIT {

  /**
   * Real Preview epoch-1330 snapshot ledger state (slot 114,916,101), resolved under the {@link
   * SnapshotFixtures} root. Absent by default, so this suite skips; point at a running node's
   * on-disk state with {@code -Dsnapshot.state=…/db/NETWORK/db/ledger/114916101/state}.
   */
  private static final String DEFAULT_STATE =
      SnapshotFixtures.path("preview/ledger/114916101/state");

  /** The on-chain credential whose missed deposit return caused the σ(1337) shortfall. */
  private static final byte[] CRED_104B7DF2 =
      HexFormat.of().parseHex("104b7df27adb3d1cb021b9d86d11a5d32e826d7e96a4f59138fc9203");

  /** The pool 104b7df2 delegates to — whose σ fell below threshold, rejecting block 4,411,744. */
  private static final String POOL_1397KPA7 =
      "897d60f7c4f8915f807b944c351cc202a953e0ffea5c578086673108";

  /** The deposit locked by 104b7df2's TreasuryWithdrawals action (old Preview govActionDeposit). */
  private static final long GOV_ACTION_DEPOSIT = 100_000_000_000L;

  /** {@code gasExpiresAfter} of that action: proposed epoch 1303 + govActionLifetime 30. */
  private static final long EXPIRES_AFTER = 1303L + 30L;

  /**
   * The boundary the deposit comes back at: {@code expiresAfter + 2} = 1335 — the removal test
   * {@code gasExpiresAfter < reCurrentEpoch} runs against the epoch that just completed (class
   * javadoc). This is Koios's {@code dropped_epoch} for the action.
   */
  private static final long RETURN_EPOCH = EXPIRES_AFTER + 2L;

  @Test
  @Timeout(180)
  void real104b7df2GovDepositReturnsToItsRewardRaisingPoolSigma() throws Exception {
    Path state = Path.of(System.getProperty("snapshot.state", DEFAULT_STATE));
    Assumptions.assumeTrue(
        Files.isRegularFile(state), "Preview epoch-1330 snapshot state not present: " + state);

    byte[] stateBytes = Files.readAllBytes(state);
    long snapshotEpoch = SnapshotLoader.loadEpoch(stateBytes);

    // Seed exactly as FullNodeMain.buildLedgerStateTracker (the reward half + the #158 seeds; the
    // UTxO tables are not needed since the deposit return is on the reward half).
    LedgerState ls = new LedgerState();
    ls.seedSnapshots(
        SnapshotLoader.loadStakeSnapshot(stateBytes, 0),
        SnapshotLoader.loadStakeSnapshot(stateBytes, 1),
        SnapshotLoader.loadStakeSnapshot(stateBytes, 2),
        snapshotEpoch);
    Map<Credential, Long> rewards = new HashMap<>();
    Map<Credential, byte[]> delegations = new HashMap<>();
    SnapshotLoader.loadAccounts(stateBytes)
        .forEach(
            (cred, account) -> {
              rewards.put(cred, account.rewards());
              if (account.poolDelegation() != null) {
                delegations.put(cred, account.poolDelegation());
              }
            });
    ls.seedRewards(rewards);
    ls.seedDelegations(delegations);
    var gov = SnapshotGovStateLoader.decode(SnapshotLoader.rawConwayGovState(stateBytes));
    ls.seedProposalDeposits(gov.govState().tabledProposals(), gov.expiresAfter());
    ls.seedGovActionLifetime(
        SnapshotLoader.loadGovActionLifetime(SnapshotLoader.rawProtocolParams(stateBytes)));

    Credential cred = Credential.keyHash(CRED_104B7DF2);
    System.out.printf(
        "[real-158] snapshot epoch=%d  104b7df2 delegates to %s%n",
        snapshotEpoch, ls.delegatedPool(cred).orElse("<none>"));
    assertEquals(1330L, snapshotEpoch, "expected the epoch-1330 snapshot (slot 114,916,101)");
    assertEquals(
        POOL_1397KPA7,
        ls.delegatedPool(cred).orElse(""),
        "104b7df2 must delegate to pool1397kpa7 in this snapshot");

    long reward0 = ls.rewardBalanceOf(cred);
    long poolSigma0 = ls.liveDelegatedStake(POOL_1397KPA7);

    // Tick (null reward update — so a reward change can ONLY be a deposit return) across the
    // boundaries through entering epoch 1336 (one past RETURN_EPOCH, within the σ(1337) window).
    // Record the per-epoch reward delta for 104b7df2.
    Map<Long, Long> credDeltaByEpoch = new TreeMap<>();
    Map<Long, Long> poolDeltaByEpoch = new TreeMap<>();
    for (long e = snapshotEpoch + 1; e <= 1336; e++) {
      long credBefore = ls.rewardBalanceOf(cred);
      long poolBefore = ls.liveDelegatedStake(POOL_1397KPA7);
      ls.tickEpoch(); // enter epoch e (SNAP → POOLREAP → gov deposit returns)
      long credAfter = ls.rewardBalanceOf(cred);
      long poolAfter = ls.liveDelegatedStake(POOL_1397KPA7);
      if (credAfter != credBefore) {
        credDeltaByEpoch.put(e, credAfter - credBefore);
      }
      if (poolAfter != poolBefore) {
        poolDeltaByEpoch.put(e, poolAfter - poolBefore);
      }
    }

    long reward1 = ls.rewardBalanceOf(cred);
    long poolSigma1 = ls.liveDelegatedStake(POOL_1397KPA7);
    System.out.printf(
        "[real-158] 104b7df2 reward %d → %d (Δ=%d) at epochs %s%n",
        reward0, reward1, reward1 - reward0, credDeltaByEpoch);
    System.out.printf(
        "[real-158] pool1397kpa7 liveσ %d → %d (Δ=%d) at epochs %s%n",
        poolSigma0, poolSigma1, poolSigma1 - poolSigma0, poolDeltaByEpoch);

    // The decisive assertion: the real TreasuryWithdrawals deposit (100k ADA) is returned to
    // 104b7df2's reward balance entering RETURN_EPOCH = expiresAfter + 2 = 1335 (gasExpiresAfter
    // 1333 < reCurrentEpoch 1334, Conway/Rules/Ratify.hs:357) — exactly the ~100k pool1397kpa7's σ
    // was short of canonical at epoch 1337.
    assertEquals(
        GOV_ACTION_DEPOSIT,
        credDeltaByEpoch.getOrDefault(RETURN_EPOCH, 0L),
        "104b7df2's 100k-ADA gov-action deposit is returned to its reward entering epoch "
            + RETURN_EPOCH);
    // It flows into pool1397kpa7's σ at the same boundary (closing the 4,411,744 reject gap).
    assertTrue(
        poolDeltaByEpoch.getOrDefault(RETURN_EPOCH, 0L) >= GOV_ACTION_DEPOSIT,
        "pool1397kpa7's σ rises by at least the returned deposit entering epoch "
            + RETURN_EPOCH
            + "; got "
            + poolDeltaByEpoch.getOrDefault(RETURN_EPOCH, 0L));
    // And the return happens exactly once across the whole window (no double-return, no drift).
    assertEquals(
        GOV_ACTION_DEPOSIT,
        reward1 - reward0,
        "104b7df2's reward rises by exactly one deposit across epochs 1331-1336");
  }
}
