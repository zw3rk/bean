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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.node.follow.FollowBlock;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Immutability checks for raw-byte values crossing the zw3rk/Bitgong relay boundary. */
final class RelayBoundaryValueTest {

  private static byte[] bytes(int value) {
    return new byte[] {(byte) value, (byte) (value + 1)};
  }

  private static void mutate(byte[] value) {
    value[0] ^= 0x7f;
  }

  private static void assertConstructorAndAccessorCopies(
      byte[] constructorInput, byte[] expected, java.util.function.Supplier<byte[]> accessor) {
    mutate(constructorInput);
    assertArrayEquals(expected, accessor.get(), "constructor input is copied");
    byte[] returned = accessor.get();
    mutate(returned);
    assertArrayEquals(expected, accessor.get(), "accessor result is copied");
  }

  @Test
  void neutralRelayByteValuesAreDefensivelyCopiedOnInputAndAccess() {
    byte[] ip = bytes(1);
    byte[] expectedIp = ip.clone();
    RelayHealthCheck.Address address = new RelayHealthCheck.Address(ip, 3001);
    assertConstructorAndAccessorCopies(ip, expectedIp, address::ip);

    byte[] nonce = bytes(3);
    byte[] expectedNonce = nonce.clone();
    RelayAuth.Challenge challenge = new RelayAuth.Challenge(nonce);
    assertConstructorAndAccessorCopies(nonce, expectedNonce, challenge::nonce);

    byte[] vkey = new byte[32];
    byte[] signature = new byte[64];
    RelayAuthCert cert = new RelayAuthCert(vkey, 0, 2, Long.MAX_VALUE, signature);
    byte[] challengeSignature = bytes(5);
    byte[] expectedChallengeSignature = challengeSignature.clone();
    RelayAuth.Response response = new RelayAuth.Response(cert, challengeSignature);
    assertConstructorAndAccessorCopies(
        challengeSignature, expectedChallengeSignature, response::challengeSignature);

    byte[] secret = bytes(7);
    byte[] expectedSecret = secret.clone();
    RelayEgressAuth egressAuth = new RelayEgressAuth(secret, cert);
    assertConstructorAndAccessorCopies(secret, expectedSecret, egressAuth::authSecret);

    byte[] pushHeader = bytes(9);
    byte[] expectedPushHeader = pushHeader.clone();
    byte[] pushBlock = bytes(11);
    byte[] expectedPushBlock = pushBlock.clone();
    RelayBlockPush.Request.Push push = new RelayBlockPush.Request.Push(pushHeader, pushBlock);
    assertConstructorAndAccessorCopies(pushHeader, expectedPushHeader, push::header);
    assertConstructorAndAccessorCopies(pushBlock, expectedPushBlock, push::block);

    byte[] nextHeader = bytes(13);
    byte[] expectedNextHeader = nextHeader.clone();
    byte[] nextBlock = bytes(15);
    byte[] expectedNextBlock = nextBlock.clone();
    RelayBlockPushClient.BlockSource.Next next =
        new RelayBlockPushClient.BlockSource.Next(1, nextHeader, nextBlock);
    assertConstructorAndAccessorCopies(nextHeader, expectedNextHeader, next::header);
    assertConstructorAndAccessorCopies(nextBlock, expectedNextBlock, next::block);
  }

  @Test
  void followBlockByteValuesAreDefensivelyCopiedOnInputAndAccess() {
    byte[] hash = bytes(17);
    byte[] expectedHash = hash.clone();
    byte[] prevHash = bytes(19);
    byte[] expectedPrevHash = prevHash.clone();
    byte[] header = bytes(21);
    byte[] expectedHeader = header.clone();
    byte[] body = bytes(23);
    byte[] expectedBody = body.clone();
    FollowBlock block = new FollowBlock(1, 2, hash, prevHash, header, body);

    assertConstructorAndAccessorCopies(hash, expectedHash, block::hash);
    assertConstructorAndAccessorCopies(prevHash, expectedPrevHash, block::prevHash);
    assertConstructorAndAccessorCopies(header, expectedHeader, block::header);
    assertConstructorAndAccessorCopies(body, expectedBody, block::body);
  }

  @Test
  void upstreamProtocolsAreOneImmutableNeutralBoundaryValue() {
    Set<Integer> expected =
        Set.of(
            MiniProtocolId.HANDSHAKE.number(),
            MiniProtocolId.CHAIN_SYNC.number(),
            MiniProtocolId.BLOCK_FETCH.number(),
            MiniProtocolId.TX_SUBMISSION2.number(),
            MiniProtocolId.KEEP_ALIVE.number(),
            MiniProtocolId.RELAY_UPSTREAM_AUTH.number(),
            MiniProtocolId.RELAY_BLOCK_PUSH.number());

    assertEquals(expected, RelayUpstreamProtocols.PROTOCOLS);
    assertSame(
        RelayUpstreamProtocols.PROTOCOLS,
        RelayUpstreamListener.UPSTREAM_PROTOCOLS,
        "the relay listener consumes the neutral protocol-set seam");
    assertThrows(
        UnsupportedOperationException.class,
        () -> RelayUpstreamProtocols.PROTOCOLS.add(Integer.MAX_VALUE));
  }
}
