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
package com.zw3rk.bean.network.protocols;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.blockfetch.BlockFetch;
import com.zw3rk.bean.network.protocols.chainsync.ChainSync;
import com.zw3rk.bean.network.protocols.keepalive.KeepAlive;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharing;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import com.zw3rk.bean.testkit.CddlSupport;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * CDDL conformance gate (G8 hardening) for the N2N mini-protocols bean drives as an initiator/peer:
 * every message bean encodes must conform to the vendored Cardano grammar in {@code cddl/specs/},
 * validated with the RFC-8610 {@code cddl} tool. Catches an encoder drifting from the spec before
 * it reaches the wire. The handshake has its own test ({@link
 * com.zw3rk.bean.network.protocols.handshake.HandshakeCddlConformanceTest}); this covers
 * ChainSync, BlockFetch, KeepAlive, and TxSubmission2. Skipped when {@code cddl} is unavailable.
 * Shared plumbing lives in {@link CddlSupport}.
 */
final class MiniProtocolCddlConformanceTest {

  // A concrete chain point: a valid slot + a 32-byte header hash. The mini-protocol CDDLs leave the
  // ledger-polymorphic `point` as `any`, so any well-formed point conforms — what we gate here is
  // the message framing (tag + arity) bean's codec controls.
  private static final Point POINT_A = Point.at(1_000L, new byte[32]);
  private static final Point POINT_B = Point.at(2_000L, hash32((byte) 0xAB));

  @Test
  void chainSyncRequestNextConforms() throws Exception {
    assertConforms("chain-sync.cddl", "ChainSync.MsgRequestNext", ChainSync.requestNext());
  }

  @Test
  void chainSyncFindIntersectConforms() throws Exception {
    byte[] msg = ChainSync.findIntersect(List.of(POINT_B, POINT_A));
    assertConforms("chain-sync.cddl", "ChainSync.MsgFindIntersect", msg);
  }

  @Test
  void blockFetchRequestRangeConforms() throws Exception {
    byte[] msg = BlockFetch.requestRange(POINT_A, POINT_B);
    assertConforms("block-fetch.cddl", "BlockFetch.MsgRequestRange", msg);
  }

  @Test
  void keepAliveConforms() throws Exception {
    // Cookie is a word16; pick one clearly inside [0, 65535].
    assertConforms("keep-alive.cddl", "KeepAlive.MsgKeepAlive", KeepAlive.keepAlive(12_345));
  }

  @Test
  void txSubmission2InitConforms() throws Exception {
    byte[] msg = TxSubmission2.encode(new TxSubmission2Message.Init());
    assertConforms("tx-submission2.cddl", "TxSubmission2.MsgInit", msg);
  }

  @Test
  void txSubmission2RequestTxIdsConforms() throws Exception {
    // Non-blocking request: ack 0 already-seen, request up to 3 more — both within word16.
    byte[] msg = TxSubmission2.encode(new TxSubmission2Message.RequestTxIds(false, 0, 3));
    assertConforms("tx-submission2.cddl", "TxSubmission2.MsgRequestTxIds", msg);
  }

  @Test
  void peerSharingShareRequestConforms() throws Exception {
    assertConforms("peer-sharing.cddl", "PeerSharing.MsgShareRequest", PeerSharing.shareRequest(5));
  }

  @Test
  void peerSharingDoneConforms() throws Exception {
    assertConforms("peer-sharing.cddl", "PeerSharing.MsgDone", PeerSharing.done());
  }

  @Test
  void peerSharingSharePeersConforms() throws Exception {
    // Both peerAddress arms: an IPv4 and an IPv6 peer in one reply.
    byte[] msg =
        PeerSharing.sharePeers(
            List.of(
                new PeerAddress.Ipv4(0x7F000001L, 3001), new PeerAddress.Ipv6(1L, 2L, 3L, 4L, 5)));
    assertConforms("peer-sharing.cddl", "PeerSharing.MsgSharePeers", msg);
  }

  /** Validate one encoded message against its vendored spec, skipping cleanly if cddl is absent. */
  private static void assertConforms(String spec, String what, byte[] cbor) throws Exception {
    CddlSupport.Result result;
    try {
      result = CddlSupport.validate(spec, cbor);
    } catch (CddlSupport.CddlUnavailable e) {
      Assumptions.abort(e.getMessage());
      return;
    }
    Assumptions.assumeFalse(
        result.toolFailedToLoad(),
        "cddl tool failed to load (environment); skipping:\n" + result.output());
    assertTrue(
        result.conforms(),
        "bean's " + what + " must conform to " + spec + "; cddl said:\n" + result.output());
  }

  private static byte[] hash32(byte fill) {
    byte[] h = new byte[32];
    java.util.Arrays.fill(h, fill);
    return h;
  }
}
