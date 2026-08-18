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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.n2c.StakingLsqQueries;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Deliverable&nbsp;2 — the <b>offline, byte-exact golden cross-check</b> for the N2C staking-query
 * encoders (n2c-staking-queries I6). It loads a stock cardano-node ledger snapshot's {@code state}
 * file (the SAME {@code state} the oracle serves), seeds bean's {@link LedgerState} from it via the
 * <em>production</em> {@link SnapshotLoader} seed path, builds each staking-query reply through the
 * <em>production</em> {@link LocalStateQueryDispatcher} / {@link SnapshotNodeQueryState} / {@link
 * StakingQueryCodec}, and asserts it is <b>byte-identical</b> to the golden an external N2C capture
 * tool recorded from the stock node.
 *
 * <p>Because the encoder runs on the EXACT ledger state the golden was captured from, a diff means
 * an encoding bug — never a state mismatch (the M4.3 / {@code LedgerStateCrossCheckIT} discipline).
 * The staking queries served here all read the snapshot {@code state} (pool params, delegations,
 * reward balances, mark/set/go snapshots, pool distribution, governance proposals); the UTxO {@code
 * tables} file is not needed for them, so this test loads only {@code state} and stays lightweight.
 *
 * <p>It SKIPS (does not fail) unless BOTH a snapshot {@code state} and the goldens dir are
 * supplied, so the JVM-only build is green without the (large, uncommitted) Preview snapshot:
 *
 * <pre>
 *   -Dstaking.crosscheck.state=&lt;path to db/preview/db/ledger/&lt;slot&gt;/state&gt;
 *   -Dstaking.crosscheck.goldens=&lt;dir of captured *.cbor + manifest.txt&gt;
 *   [-Dstaking.crosscheck.networkId=0]   # 0 testnet (default), 1 mainnet — fixes reward-account header
 * </pre>
 *
 * The goldens dir is produced by {@code make oracle} (stock node) + {@code
 * :node-ops-tools:captureStakingQueries} (see {@code lode/runbooks/staking-crosscheck.md}); its
 * {@code manifest.txt} carries the exact era / cred / pool arguments, so this test asks bean the
 * identical query.
 */
final class StakingQueryGoldenCrossCheckIT {

  private static final HexFormat HEX = HexFormat.of();
  private static final long MAGIC = 2; // Preview (only fixes the system-start date, unused here)

  /** The nine staking goldens this cross-check covers, file name → reply file. */
  private static final List<String> QUERY_NAMES =
      List.of(
          "getStakePools",
          "getFilteredDelegationsAndRewardAccounts",
          "getStakeDelegDeposits",
          "getFilteredVoteDelegatees",
          "getStakePoolParams",
          "getPoolState",
          "getStakeSnapshots",
          "getStakeDistribution2",
          "getProposals");

  @Test
  void everyStakingQueryReplyIsByteIdenticalToTheStockNodeGolden() throws IOException {
    String statePath = System.getProperty("staking.crosscheck.state");
    String goldensPath = System.getProperty("staking.crosscheck.goldens");
    Assumptions.assumeTrue(
        statePath != null && goldensPath != null,
        "staking cross-check skipped: set -Dstaking.crosscheck.state and"
            + " -Dstaking.crosscheck.goldens to a fold state file and its golden directory");

    Path stateFile = Path.of(statePath);
    Path goldensDir = Path.of(goldensPath);
    Assumptions.assumeTrue(
        Files.isRegularFile(stateFile), "snapshot state file not found: " + stateFile);
    Assumptions.assumeTrue(Files.isDirectory(goldensDir), "goldens dir not found: " + goldensDir);

    int networkId = Integer.getInteger("staking.crosscheck.networkId", 0);
    byte[] stateBytes = Files.readAllBytes(stateFile);

    // Read the capture manifest — the EXACT arguments the oracle was asked, so bean is asked the
    // same.
    Properties manifest = new Properties();
    Path manifestFile = goldensDir.resolve("manifest.txt");
    Assumptions.assumeTrue(
        Files.isRegularFile(manifestFile), "manifest.txt not found in " + goldensDir);
    try (var in = Files.newInputStream(manifestFile)) {
      manifest.load(in);
    }
    int era =
        Integer.parseInt(
            manifest.getProperty("era", String.valueOf(StakingLsqQueries.conwayEra())));
    List<StakingLsqQueries.Credential> creds = parseCreds(manifest.getProperty("creds", ""));
    List<byte[]> pools = parsePools(manifest.getProperty("pools", ""));

    // Seed bean's LedgerState from the snapshot's state file — the production SnapshotLoader path
    // (the same calls FullNodeMain.buildLedgerStateTracker makes, minus the UTxO scan the staking
    // queries don't need).
    LedgerState ls = seedLedgerStateFromSnapshotState(stateBytes);

    // Build the production query state + dispatcher over that ledger.
    SnapshotNodeQueryState state =
        new SnapshotNodeQueryState(
            SnapshotLoader.rawProtocolParams(stateBytes), null, stubReader(), true);
    state.setNetworkId(networkId);
    state.setMaxLovelaceSupply(45_000_000_000_000_000L);
    state.bindLedgerState(() -> ls);
    // Vote delegations (staker → DRep) from the snapshot DState — the byte-exact source for
    // GetFilteredVoteDelegatees (28); an empty query filter returns this full map.
    try {
      var voteDelegations =
          com.zw3rk.bean.ledger.conway.VoteDelegationState.ofDelegations(
              SnapshotLoader.loadVoteDelegations(stateBytes));
      state.bindVoteDelegation(() -> voteDelegations);
    } catch (RuntimeException e) {
      System.err.println("vote-delegations unbound for the cross-check: " + e);
    }
    // Governance proposals: bind the snapshot's verbatim GovActionState CBOR (the byte-exact source
    // for GetProposals), with no live-tabled filter (every snapshot proposal is served — matching a
    // stock node queried at the snapshot point).
    try {
      var govStates =
          SnapshotGovStateLoader.loadProposalGovActionStatesRaw(
              SnapshotLoader.rawConwayGovState(stateBytes));
      state.bindProposals(govStates, null);
    } catch (RuntimeException e) {
      // a gov-state decode hiccup → GetProposals serves the empty Seq; the golden would too only if
      // the snapshot has no proposals. Leave unbound; the assertion will surface any mismatch.
      System.err.println("gov-state proposals unbound for the cross-check: " + e);
    }
    LocalStateQueryDispatcher dispatcher = new LocalStateQueryDispatcher(MAGIC, state);

    // Build the shared arguments exactly as the capture tool did.
    byte[] credSet = StakingLsqQueries.credentialSet(creds);
    byte[] poolSet = StakingLsqQueries.poolIdSet(pools);
    byte[] maybePools = pools.isEmpty() ? null : poolSet;

    Map<String, byte[]> queries =
        Map.of(
            "getStakePools", StakingLsqQueries.getStakePools(era),
            "getFilteredDelegationsAndRewardAccounts",
                StakingLsqQueries.getFilteredDelegationsAndRewards(era, credSet),
            "getStakeDelegDeposits", StakingLsqQueries.getStakeDelegDeposits(era, credSet),
            "getFilteredVoteDelegatees", StakingLsqQueries.getFilteredVoteDelegatees(era, credSet),
            "getStakePoolParams", StakingLsqQueries.getStakePoolParams(era, poolSet),
            "getPoolState", StakingLsqQueries.getPoolState(era, maybePools),
            "getStakeSnapshots", StakingLsqQueries.getStakeSnapshots(era, maybePools),
            "getStakeDistribution2", StakingLsqQueries.getStakeDistribution2(era),
            "getProposals",
                StakingLsqQueries.getProposals(era, StakingLsqQueries.emptyGovActionIdSet()));

    int compared = 0;
    List<String> mismatches = new ArrayList<>();
    for (String name : QUERY_NAMES) {
      Path goldenFile = goldensDir.resolve(name + ".cbor");
      if (!Files.isRegularFile(goldenFile)) {
        continue; // a golden the capture didn't produce (e.g. an unsupported query on the oracle)
      }
      byte[] golden = Files.readAllBytes(goldenFile);
      byte[] bean = dispatcher.answer(queries.get(name));
      if (!java.util.Arrays.equals(golden, bean)) {
        mismatches.add(
            name + ":\n  golden=" + HEX.formatHex(golden) + "\n  bean  =" + HEX.formatHex(bean));
      }
      compared++;
    }
    assertTrue(compared > 0, "no goldens found to compare in " + goldensDir);
    assertArrayEquals(
        new String[0],
        mismatches.toArray(new String[0]),
        "byte-exact mismatch(es) vs the stock-node goldens:\n" + String.join("\n", mismatches));
  }

  /**
   * Seed a {@link LedgerState} from a snapshot {@code state} file via the production {@link
   * SnapshotLoader} calls — the staking subset of {@code FullNodeMain.buildLedgerStateTracker}:
   * pool VRF keys / params / relays-and-metadata raw wire, the mark/set/go snapshots + pool
   * distribution, reward balances + delegations, and the per-credential stake deposits. The UTxO
   * incremental-stake scan is omitted (the staking queries here read the frozen snapshot state, not
   * the live UTxO half).
   */
  private static LedgerState seedLedgerStateFromSnapshotState(byte[] stateBytes) {
    long snapshotEpoch = SnapshotLoader.loadEpoch(stateBytes);
    LedgerState ls = new LedgerState();
    ls.seedSnapshots(
        SnapshotLoader.loadStakeSnapshot(stateBytes, 0),
        SnapshotLoader.loadStakeSnapshot(stateBytes, 1),
        SnapshotLoader.loadStakeSnapshot(stateBytes, 2),
        snapshotEpoch);
    ls.seedPoolVrf(SnapshotLoader.loadPoolDistr(stateBytes));
    ls.seedPoolVrfKeys(SnapshotLoader.loadStakePoolVrfKeys(stateBytes));
    ls.seedPoolParams(SnapshotLoader.loadPoolParameters(stateBytes, 2));
    // The byte-exact, CURRENT pool params for GetStakePoolParams/GetPoolState (psStakePools —
    // owners
    // and all fields current, with verbatim relays/metadata), distinct from the frozen reward-calc
    // params above.
    ls.seedCurrentPoolParams(SnapshotLoader.loadCurrentPoolParameters(stateBytes));
    try {
      ls.seedPoolRelays(SnapshotLoader.loadStakePoolParams(stateBytes));
    } catch (RuntimeException ignored) {
      // peer-discovery relays only; never affects the N2C reply (the raw-wire seed below is the
      // byte-exact source for the relays/metadata fields).
    }
    try {
      ls.seedPoolRawWire(SnapshotLoader.loadStakePoolRawWire(stateBytes));
    } catch (RuntimeException e) {
      System.err.println("pool raw-wire unbound (relays/metadata re-encoded, may differ): " + e);
    }
    ls.seedPots(SnapshotLoader.loadPots(stateBytes));
    ls.seedRewardParams(SnapshotLoader.loadRewardParams(stateBytes));
    ls.seedBlocksPrevEpoch(SnapshotLoader.loadBlocks(stateBytes, true));
    ls.seedBlocksThisEpoch(SnapshotLoader.loadBlocks(stateBytes, false));
    Map<Credential, Long> rewardBalances = new java.util.HashMap<>();
    Map<Credential, byte[]> delegations = new java.util.HashMap<>();
    SnapshotLoader.loadAccounts(stateBytes)
        .forEach(
            (cred, account) -> {
              rewardBalances.put(cred, account.rewards());
              if (account.poolDelegation() != null) {
                delegations.put(cred, account.poolDelegation());
              }
            });
    ls.seedRewards(rewardBalances);
    ls.seedDelegations(delegations);
    // Live incremental stake (utxosStakeDistr) — the basis for GetStakeDistribution2's
    // poolsByTotalStakeFraction (computed from the current ledger state, not a frozen snapshot).
    ls.seedIncrementalStakeByCredential(SnapshotLoader.loadIncrementalStakeCredMap(stateBytes));
    try {
      ls.seedStakeDeposits(SnapshotLoader.loadAccountDeposits(stateBytes));
    } catch (RuntimeException e) {
      System.err.println("stake-deposit seed unbound (GetStakeDelegDeposits falls back): " + e);
    }
    return ls;
  }

  // ---- capture-manifest parsing ----------------------------------------------------------------

  private static List<StakingLsqQueries.Credential> parseCreds(String spec) {
    List<StakingLsqQueries.Credential> creds = new ArrayList<>();
    if (spec == null || spec.isBlank()) {
      return creds;
    }
    for (String tok : spec.split(",")) {
      String t = tok.trim();
      if (t.isEmpty()) {
        continue;
      }
      if (t.startsWith("S:") || t.startsWith("s:")) {
        creds.add(StakingLsqQueries.Credential.scriptHash(HEX.parseHex(t.substring(2))));
      } else if (t.startsWith("K:") || t.startsWith("k:")) {
        creds.add(StakingLsqQueries.Credential.keyHash(HEX.parseHex(t.substring(2))));
      } else {
        creds.add(StakingLsqQueries.Credential.keyHash(HEX.parseHex(t)));
      }
    }
    return creds;
  }

  private static List<byte[]> parsePools(String spec) {
    List<byte[]> ids = new ArrayList<>();
    if (spec == null || spec.isBlank()) {
      return ids;
    }
    for (String tok : spec.split(",")) {
      String t = tok.trim();
      if (!t.isEmpty()) {
        ids.add(HEX.parseHex(t));
      }
    }
    return ids;
  }

  private static ChainReader stubReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }
}
