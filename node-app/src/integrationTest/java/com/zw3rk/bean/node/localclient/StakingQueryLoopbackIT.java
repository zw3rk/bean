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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Relay;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.n2c.NodeToClientSession;
import com.zw3rk.bean.network.protocols.n2c.StakingLsqQueries;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Deliverable&nbsp;3 — the loopback self-test of the capture pipeline, end-to-end and <b>without a
 * stock node</b>: stand up bean's own {@link NodeToClientServer} (its {@link
 * LocalStateQueryDispatcher} over a known {@link SnapshotNodeQueryState}) on a real Unix-domain
 * socket, query it through the public {@link NodeToClientSession} seam, and assert the returned
 * bytes are <em>byte-identical</em> to the bytes the server's dispatcher produced for the same
 * query. This proves the shared session round-trip (handshake + LSQ acquire/query/release, raw
 * {@code MsgResult} payload preservation) so the only remaining variable in the stock-node
 * cross-check is the <em>server's</em> encoder — which is exactly what I6 gates.
 */
final class StakingQueryLoopbackIT {

  private static final long MAGIC = 42;
  private static final int ERA = StakingLsqQueries.conwayEra();

  private static byte[] h28(int b) {
    byte[] out = new byte[28];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  private static byte[] h32(int b) {
    byte[] out = new byte[32];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  /** A 15-field Conway PParams positional array (idx-5 keyDeposit = 2_000_000). */
  private static byte[] pparams() {
    CborWriter w = new CborWriter().writeArrayHeader(15);
    for (int i = 0; i < 15; i++) {
      w.writeUInt(i == 5 ? 2_000_000L : 0);
    }
    return w.toByteArray();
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

  /** A ledger with a fully-specified pool 0x07 + a registered, delegated stake cred 0xaa. */
  private static LedgerState populatedLedger() {
    LedgerState ls = new LedgerState();
    PoolParameters params =
        new PoolParameters(
            1_000_000L,
            340L,
            new Ratio(BigInteger.ONE, BigInteger.valueOf(50)),
            Credential.keyHash(h28(0x55)),
            List.of(Credential.keyHash(h28(0xaa))),
            List.of(new Relay.Host("relay.bean", 3001)));
    ls.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(
                new StakeDelegationCerts.PoolDelegation(Credential.keyHash(h28(0xaa)), h28(0x07))),
            List.of(Credential.keyHash(h28(0xaa))),
            List.of(),
            List.of(new StakeDelegationCerts.PoolRegistration(h28(0x07), h32(0x99), params)),
            List.of()));
    ls.seedRewards(java.util.Map.of(Credential.keyHash(h28(0xaa)), 1_000_000L));
    return ls;
  }

  @Test
  @Timeout(60)
  void capturedBytesEqualServerEncoderForEveryStakingQuery() throws Exception {
    LedgerState ledger = populatedLedger();
    SnapshotNodeQueryState state = new SnapshotNodeQueryState(pparams(), null, stubReader(), true);
    state.bindLedgerState(() -> ledger);
    LocalStateQueryDispatcher dispatcher = new LocalStateQueryDispatcher(MAGIC, state);

    Path socket = Path.of("/tmp", "cb-stk-loopback-" + System.nanoTime() + ".sock");
    Path out = Files.createTempDirectory("staking-loopback-goldens");

    try (NodeToClientServer server =
        new NodeToClientServer(socket, MAGIC, Mempool.witnessesValid(1 << 20), dispatcher)) {
      server.start();

      // The argument sets the capture tool / test share — one registered cred, one known pool.
      List<StakingLsqQueries.Credential> creds =
          List.of(StakingLsqQueries.Credential.keyHash(h28(0xaa)));
      List<byte[]> pools = List.of(h28(0x07));
      byte[] credSet = StakingLsqQueries.credentialSet(creds);
      byte[] poolSet = StakingLsqQueries.poolIdSet(pools);

      record Q(String name, byte[] query) {}
      List<Q> queries =
          List.of(
              new Q("getStakePools", StakingLsqQueries.getStakePools(ERA)),
              new Q(
                  "getFilteredDelegationsAndRewardAccounts",
                  StakingLsqQueries.getFilteredDelegationsAndRewards(ERA, credSet)),
              new Q("getStakeDelegDeposits", StakingLsqQueries.getStakeDelegDeposits(ERA, credSet)),
              new Q(
                  "getFilteredVoteDelegatees",
                  StakingLsqQueries.getFilteredVoteDelegatees(ERA, credSet)),
              new Q("getStakePoolParams", StakingLsqQueries.getStakePoolParams(ERA, poolSet)),
              new Q("getPoolState", StakingLsqQueries.getPoolState(ERA, poolSet)),
              new Q("getStakeSnapshots", StakingLsqQueries.getStakeSnapshots(ERA, poolSet)),
              new Q("getStakeDistribution2", StakingLsqQueries.getStakeDistribution2(ERA)),
              new Q(
                  "getProposals",
                  StakingLsqQueries.getProposals(ERA, StakingLsqQueries.emptyGovActionIdSet())));

      try (NodeToClientSession session = NodeToClientSession.connect(socket, MAGIC)) {
        assertTrue(
            session.negotiatedVersion() >= 16, "N2C handshake negotiated a Conway-capable version");
        for (Q q : queries) {
          // The byte the dispatcher would produce directly (the [1, result] success envelope),
          // which
          // the LocalStateQueryServer sends verbatim as the MsgResult payload.
          byte[] expected = dispatcher.answer(stripBlockQueryEnvelopeNot(q.query()));
          NodeToClientSession.QueryResult queryResult = session.query(q.query());
          byte[] captured =
              assertInstanceOf(NodeToClientSession.QueryResult.Success.class, queryResult)
                  .resultCbor();
          assertArrayEquals(
              expected,
              captured,
              q.name() + ": captured MsgResult payload must equal the server dispatcher's reply");
          // And the capture-to-disk path writes those exact bytes.
          Files.write(out.resolve(q.name() + ".cbor"), captured);
          assertArrayEquals(
              captured,
              Files.readAllBytes(out.resolve(q.name() + ".cbor")),
              q.name() + ": on-disk golden is byte-identical to the captured reply");
        }
      }
      assertEquals(9, queries.size(), "all nine staking queries captured");
    } finally {
      Files.deleteIfExists(socket);
    }
  }

  /**
   * The dispatcher's {@code answer} takes the top-level query CBOR (the same bytes the client sends
   * as the MsgQuery payload), so no stripping is needed — this is the identity, named for clarity
   * against the wire layering ([4, query] strips to query; the dispatcher answers query directly).
   */
  private static byte[] stripBlockQueryEnvelopeNot(byte[] query) {
    return query;
  }
}
