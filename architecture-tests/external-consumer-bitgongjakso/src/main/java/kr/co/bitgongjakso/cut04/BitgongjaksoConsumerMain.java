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
package kr.co.bitgongjakso.cut04;

import com.zw3rk.bean.cbor.CborDiagnostic;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.commons.json.BoundedJson;
import com.zw3rk.bean.consensus.LeadershipScheduleProbe;
import com.zw3rk.bean.consensus.leios.LeiosVotingKey;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PParamsScalars;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmission;
import com.zw3rk.bean.network.protocols.n2c.StakingLsqQueries;
import com.zw3rk.bean.node.NetworkTarget;
import com.zw3rk.bean.node.n2n.ChainSyncPipeline;
import com.zw3rk.bean.node.n2n.N2nFollowSession;
import com.zw3rk.bean.node.n2n.N2nFollowSessionFactory;
import com.zw3rk.bean.node.n2n.N2nFollowSessions;
import com.zw3rk.bean.node.n2n.PeerDiscovery;
import com.zw3rk.bean.node.n2n.PeerEndpoint;
import com.zw3rk.bean.node.n2n.PipelinedFollow;
import com.zw3rk.bean.observability.tip.TipEventV1;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Minimal wallet/relay/control-plane-shaped consumer of the provisional zw3rk artifact family. */
public final class BitgongjaksoConsumerMain {

  private BitgongjaksoConsumerMain() {}

  public static void main(String[] args) {
    byte[] done = LocalTxSubmission.done();
    byte[] stakingQuery = StakingLsqQueries.getStakePools(6);
    Object bounded = BoundedJson.parse("{\"owner\":\"bitgongjakso\"}");
    NetworkTarget target = NetworkTarget.fromSpec("127.0.0.1:3001:42");
    TipEventV1 tip = new TipEventV1(101L, 7L, new byte[] {1, 2, 3}, 1_700_000_000_000L);
    PeerEndpoint endpoint = PeerEndpoint.parse("[::1]:3001");
    ScriptedFollowSession scripted = new ScriptedFollowSession();
    N2nFollowSessionFactory scriptedFactory =
        connected -> {
          if (!connected.equals(new PeerEndpoint("127.0.0.1", 3001))) {
            throw new IllegalArgumentException("unexpected scripted endpoint " + connected);
          }
          return scripted;
        };
    ChainSyncPipeline pipeline = new ChainSyncPipeline(2);
    ChainSyncMessage reply;
    try (N2nFollowSession session = scriptedFactory.connect("127.0.0.1:3001")) {
      session.findIntersect(List.of(Point.ORIGIN));
      session.fetchRange(Point.ORIGIN, Point.ORIGIN);
      reply = PipelinedFollow.receive(session, pipeline, Long.MIN_VALUE);
    }
    N2nFollowSessionFactory initiatorOnly = N2nFollowSessions.initiatorOnly(42);
    List<PeerEndpoint> directDiscovery = PeerDiscovery.discover(List.of(), 42, 1);
    List<PeerEndpoint> transitiveDiscovery =
        PeerDiscovery.discoverTransitive(List.of(), 42, 1, 0, 1);

    byte[] epochNonce = new byte[32];
    byte[] vrfSecret = new byte[SodiumVrf.SECRET_KEY_SIZE];
    LeadershipScheduleProbe.Request leadershipRequest =
        new LeadershipScheduleProbe.Request(
            0, 0, epochNonce, vrfSecret, Ratio.ZERO, Ratio.of(1, 20));
    LeadershipScheduleProbe.Result leadership = LeadershipScheduleProbe.probe(leadershipRequest);
    epochNonce[0] = 99;
    vrfSecret[0] = 99;

    byte[] seed = new byte[LeiosVotingKey.SEED_LENGTH];
    BigInteger secretKey = new BigInteger("123456789012345678901234567890");
    LeiosVotingKey votingKey =
        new LeiosVotingKey(seed, secretKey, new byte[] {3, 4}, new byte[] {5, 6});
    PraosNonces neutralNonces =
        new PraosNonces(Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL);
    byte[] checkpointHash = {7, 8};
    PraosNonceCheckpoint checkpoint =
        new PraosNonceCheckpoint(9, checkpointHash, 1, neutralNonces, Map.of("pool", 2L));
    PParamsScalars pparams = PParamsScalars.decode(positionalPParams());

    seed[0] = 99;
    checkpointHash[0] = 99;
    if (!"[3]".equals(CborDiagnostic.toDiagnostic(done))
        || stakingQuery.length == 0
        || !(bounded instanceof java.util.Map<?, ?> owner)
        || !owner.get("owner").equals("bitgongjakso")
        || target.magic() != 42L
        || !target.slotLength().equals(java.time.Duration.ofSeconds(1))
        || !TipEventV1.SCHEMA.equals("cardano-bean.tip-event.v1")
        || tip.slot() != 101L
        || tip.blockNo() != 7L
        || tip.hash().length != 3
        || !endpoint.equals(new PeerEndpoint("::1", 3001))
        || !(reply instanceof ChainSyncMessage.AwaitReply)
        || scripted.sent != 2
        || !scripted.closed
        || pipeline.inFlight() != 2
        || initiatorOnly == null
        || !directDiscovery.isEmpty()
        || !transitiveDiscovery.isEmpty()
        || !leadership.leaderSlots().isEmpty()
        || leadershipRequest.epochNonce()[0] != 0
        || leadershipRequest.vrfSecretKey()[0] != 0
        || votingKey.seed()[0] != 0
        || !votingKey.toString().contains("secret=redacted")
        || votingKey.toString().contains(secretKey.toString())
        || !PraosNonceCheckpoint.defaultPath(Path.of("db")).equals(Path.of("db/praos-nonce"))
        || checkpoint.hash()[0] != 7
        || checkpoint.opcertCounters().get("pool") != 2L
        || pparams.protocolMajor() != 11
        || pparams.protocolMinor() != 0
        || pparams.scalars().size() != 17
        || pparams.scalars().get("dRepActivity") != 29L) {
      throw new IllegalStateException("published wallet/relay protocol closure disagrees");
    }
    System.out.println("BITGONGJAKSO_CONSUMER_OK");
  }

  static byte[] positionalPParams() {
    return positionalPParams(2);
  }

  static byte[] positionalPParams(int protocolVersionArity) {
    CborWriter writer = new CborWriter().writeArrayHeader(30);
    for (int index = 0; index < 30; index++) {
      if (index == 12) {
        writer.writeArrayHeader(protocolVersionArity);
        for (int item = 0; item < protocolVersionArity; item++) {
          writer.writeUInt(item == 0 ? 11 : item - 1L);
        }
      } else {
        writer.writeUInt(index);
      }
    }
    return writer.toByteArray();
  }

  static final class ScriptedFollowSession implements N2nFollowSession {
    int sent;
    boolean closed;

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      return new ChainSyncMessage.IntersectFound(Point.ORIGIN, new Tip(Point.ORIGIN, 0));
    }

    @Override
    public ChainSyncMessage requestNext() {
      return new ChainSyncMessage.AwaitReply();
    }

    @Override
    public void sendRequestNext() {
      sent++;
    }

    @Override
    public ChainSyncMessage receiveNext() {
      return new ChainSyncMessage.AwaitReply();
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      return List.of(new byte[] {42});
    }

    @Override
    public void close() {
      closed = true;
    }
  }
}
