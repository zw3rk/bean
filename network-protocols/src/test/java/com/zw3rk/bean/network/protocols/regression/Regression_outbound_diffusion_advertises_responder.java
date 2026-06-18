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
package com.zw3rk.bean.network.protocols.regression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.handshake.VersionData;
import java.lang.foreign.MemorySegment;
import java.util.NavigableMap;
import org.junit.jupiter.api.Test;

/**
 * Regression (DIFF-1): bean forged blocks but they never reached the network core. N2N diffusion is
 * pull-based — a peer ChainSyncs/BlockFetches our forged blocks only if our handshake {@code
 * VersionData} advertises that we serve, i.e. {@code initiatorOnly=false} (InitiatorAndResponder).
 * Bean's <em>outbound</em> (dialed) connections run the full {@code N2nDuplex} responder bundle yet
 * proposed with the client default {@code initiatorOnly=true}, so every well-connected relay bean
 * dialed was told "I don't serve" and never pulled our chain (live diagnostic: 0 outbound block
 * pulls vs dozens inbound). Inbound peers pulled fine because {@code RelayServer} answers with
 * {@code VersionData.server} (initiatorOnly=false).
 *
 * <p>The fix threads an explicit diffusion-mode flag through {@link Handshake#proposeVersions(long,
 * int, int, boolean)} and has the chain-serving callers ({@code MultiPeerFollower.tcpFactory},
 * {@code NodeFollower.follow}) declare {@code initiatorOnly=false}. This regression locks the wire
 * contract those callers depend on, for both version-data arities (v≤10 = [magic, initiatorOnly];
 * v≥11 adds [peerSharing, query]), and the complementary negative: a <em>pure</em> client (the
 * no-flag default) must keep {@code initiatorOnly=true} so it does not falsely advertise serving a
 * chain it will not serve.
 */
final class Regression_outbound_diffusion_advertises_responder {

  private static final long MAGIC = 2; // Preview

  private static NavigableMap<Integer, VersionData> decode(byte[] proposal) {
    return Handshake.decodeProposal(new CborReader(MemorySegment.ofArray(proposal)));
  }

  @Test
  void servingOutboundProposalAdvertisesInitiatorAndResponderForEveryVersion() {
    // The form MultiPeerFollower.tcpFactory / NodeFollower.follow use on a connection that also
    // runs
    // the responder bundle: every offered version must carry initiatorOnly=false on the wire,
    // across
    // both the 2-tuple (v≤10) and 4-tuple (v≥11) version-data shapes.
    NavigableMap<Integer, VersionData> versions =
        decode(Handshake.proposeVersions(MAGIC, Handshake.MIN_VERSION, 14, false));
    for (int v = Handshake.MIN_VERSION; v <= 14; v++) {
      assertFalse(
          versions.get(v).initiatorOnly(),
          "v"
              + v
              + " must advertise InitiatorAndResponder so dialed relays pull our forged blocks");
    }
  }

  @Test
  void pureClientProposalStaysInitiatorOnly() {
    // The no-flag default (one-shot follow, peer-sharing probe) must NOT claim to serve: declaring
    // initiatorOnly=true keeps a peer from trying to ChainSync a chain we will not serve over it.
    NavigableMap<Integer, VersionData> versions =
        decode(Handshake.proposeVersions(MAGIC, Handshake.MIN_VERSION, 14));
    for (int v = Handshake.MIN_VERSION; v <= 14; v++) {
      assertTrue(
          versions.get(v).initiatorOnly(),
          "v" + v + " pure-client proposal must stay initiator-only by default");
    }
  }
}
