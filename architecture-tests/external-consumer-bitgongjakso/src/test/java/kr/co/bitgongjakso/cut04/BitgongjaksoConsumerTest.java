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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.commons.json.BoundedJson;
import com.zw3rk.bean.commons.json.BoundedJson.BoundedJsonException;
import com.zw3rk.bean.consensus.LeadershipScheduleProbe;
import com.zw3rk.bean.consensus.leios.LeiosVotingKey;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PParamsScalars;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmission;
import com.zw3rk.bean.network.protocols.n2c.StakingLsqQueries;
import com.zw3rk.bean.node.n2n.ChainSyncPipeline;
import com.zw3rk.bean.node.n2n.N2nFollowSessionFactory;
import com.zw3rk.bean.node.n2n.N2nFollowSessions;
import com.zw3rk.bean.node.n2n.PeerDiscovery;
import com.zw3rk.bean.node.n2n.PeerEndpoint;
import com.zw3rk.bean.node.n2n.PipelinedFollow;
import com.zw3rk.bean.observability.tip.TipEventV1;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class BitgongjaksoConsumerTest {

  @Test
  void bitgongjaksoOwnedCommonsSourceIsInTheCleanClosure() {
    assertEquals(
        "bitgongjakso",
        ((java.util.Map<?, ?>) BoundedJson.parse("{\"owner\":\"bitgongjakso\"}")).get("owner"));
    assertThrows(BoundedJsonException.class, () -> BoundedJson.parse("{\"owner\":1,\"owner\":2}"));
  }

  @Test
  void publishedLocalTxSubmissionApiEncodesDone() {
    assertArrayEquals(new byte[] {(byte) 0x81, 0x03}, LocalTxSubmission.done());
  }

  @Test
  void publishedStakingQueryApiEncodesThePinnedStakePoolsShape() {
    assertArrayEquals(
        new byte[] {(byte) 0x82, 0, (byte) 0x82, 0, (byte) 0x82, 6, (byte) 0x81, 0x10},
        StakingLsqQueries.getStakePools(6));
  }

  @Test
  void publishedVersionedTipEventSeamIsUsable() {
    byte[] hash = {1, 2, 3};
    TipEventV1 event = new TipEventV1(101L, 7L, hash, 1_700_000_000_000L);
    hash[0] = 9;

    assertEquals("cardano-bean.tip-event.v1", TipEventV1.SCHEMA);
    assertEquals(101L, event.slot());
    assertEquals(7L, event.blockNo());
    assertArrayEquals(new byte[] {1, 2, 3}, event.hash());
  }

  @Test
  void publishedN2nFollowSurfaceIsScriptableWithoutANetwork() {
    PeerEndpoint ipv6 = PeerEndpoint.parse("[::1]:3001");
    assertEquals("::1", ipv6.host());
    assertEquals(3001, ipv6.port());
    assertEquals("[::1]:3001", ipv6.toString());
    assertThrows(IllegalArgumentException.class, () -> PeerEndpoint.parse("::1:3001"));
    assertThrows(IllegalArgumentException.class, () -> PeerEndpoint.parse("peer:0"));

    BitgongjaksoConsumerMain.ScriptedFollowSession session =
        new BitgongjaksoConsumerMain.ScriptedFollowSession();
    N2nFollowSessionFactory factory = endpoint -> session;
    ChainSyncPipeline pipeline = new ChainSyncPipeline(2);
    ChainSyncMessage reply =
        PipelinedFollow.receive(factory.connect("127.0.0.1:3001"), pipeline, Long.MIN_VALUE);

    assertTrue(reply instanceof ChainSyncMessage.AwaitReply);
    assertEquals(2, session.sent);
    assertEquals(2, pipeline.inFlight(), "AwaitReply keeps its request in flight");
    assertEquals(2, pipeline.depth());
    assertTrue(PeerDiscovery.discover(List.of(), 42, 1).isEmpty());
    assertTrue(PeerDiscovery.discoverTransitive(List.of(), 42, 1, 0, 1).isEmpty());
    assertTrue(N2nFollowSessions.initiatorOnly(42) instanceof N2nFollowSessionFactory);
  }

  @Test
  void publishedLeadershipProbeIsOfflineAndDefensiveForAnEmptyRange() {
    byte[] epochNonce = new byte[32];
    byte[] vrfSecret = new byte[SodiumVrf.SECRET_KEY_SIZE];
    LeadershipScheduleProbe.Request request =
        new LeadershipScheduleProbe.Request(
            7, 7, epochNonce, vrfSecret, Ratio.ZERO, Ratio.of(1, 20));
    epochNonce[0] = 99;
    vrfSecret[0] = 99;
    request.epochNonce()[1] = 99;
    request.vrfSecretKey()[1] = 99;

    assertFalse(Arrays.equals(epochNonce, request.epochNonce()));
    assertFalse(Arrays.equals(vrfSecret, request.vrfSecretKey()));
    assertTrue(LeadershipScheduleProbe.probe(request).leaderSlots().isEmpty());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new LeadershipScheduleProbe.Request(
                0, 0, new byte[31], new byte[SodiumVrf.SECRET_KEY_SIZE], Ratio.ZERO, Ratio.ONE));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new LeadershipScheduleProbe.Request(
                2, 1, new byte[32], new byte[SodiumVrf.SECRET_KEY_SIZE], Ratio.ZERO, Ratio.ONE));
  }

  @Test
  void publishedLeiosKeyDtoDoesNotExposeMutableOrSecretMaterial() {
    byte[] seed = new byte[LeiosVotingKey.SEED_LENGTH];
    byte[] publicKey = {1, 2};
    byte[] proof = {3, 4};
    BigInteger secretKey = new BigInteger("123456789012345678901234567890");
    LeiosVotingKey key = new LeiosVotingKey(seed, secretKey, publicKey, proof);
    seed[0] = 99;
    publicKey[0] = 99;
    proof[0] = 99;
    key.seed()[1] = 88;
    key.publicKey()[1] = 88;
    key.proofOfPossession()[1] = 88;

    assertArrayEquals(new byte[LeiosVotingKey.SEED_LENGTH], key.seed());
    assertArrayEquals(new byte[] {1, 2}, key.publicKey());
    assertArrayEquals(new byte[] {3, 4}, key.proofOfPossession());
    assertTrue(key.toString().contains("secret=redacted"));
    assertFalse(key.toString().contains(secretKey.toString()));
  }

  @Test
  void publishedPraosCheckpointPathAndDtoAreStateScopedAndDefensive() {
    PraosNonces neutral =
        new PraosNonces(Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL);
    byte[] hash = {1, 2};
    PraosNonceCheckpoint checkpoint =
        new PraosNonceCheckpoint(3, hash, 4, neutral, Map.of("pool", 5L));
    hash[0] = 99;
    checkpoint.hash()[1] = 99;

    assertEquals(Path.of("state/praos-nonce"), PraosNonceCheckpoint.defaultPath(Path.of("state")));
    assertArrayEquals(new byte[] {1, 2}, checkpoint.hash());
    assertEquals(Map.of("pool", 5L), checkpoint.opcertCounters());
    assertThrows(
        UnsupportedOperationException.class, () -> checkpoint.opcertCounters().put("other", 6L));
  }

  @Test
  void publishedProtocolParameterProjectionDecodesDeterministicallyAndFailsClosed() {
    byte[] encoded = BitgongjaksoConsumerMain.positionalPParams();
    PParamsScalars fields = PParamsScalars.decode(encoded);

    assertEquals(11, fields.protocolMajor());
    assertEquals(0, fields.protocolMinor());
    assertEquals(17, fields.scalars().size());
    assertEquals(29L, fields.scalars().get("dRepActivity"));
    assertThrows(UnsupportedOperationException.class, () -> fields.scalars().put("blocked", 1L));
    assertThrows(
        CborException.class,
        () -> PParamsScalars.decode(Arrays.copyOf(encoded, encoded.length - 1)));
    assertThrows(
        CborException.class,
        () -> PParamsScalars.decode(BitgongjaksoConsumerMain.positionalPParams(1)));
  }
}
