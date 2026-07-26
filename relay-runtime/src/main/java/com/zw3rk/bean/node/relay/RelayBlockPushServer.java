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

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Responders;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.follow.FollowBlock;
import com.zw3rk.bean.node.follow.FollowSink;

/**
 * The <b>relay side</b> of the trusted block-push (SW-2 / #172): the responder that ingests a
 * forge-time block the producer PUSHES down the authenticated {@code :400x} duplex directly into
 * the relay's served window — no {@code RollForward}-announce + {@code BlockFetch}-pull round
 * trips. It is a <em>fast-path addition</em>, not a replacement: the relay still runs its normal
 * {@code RelayFollower.syncIntoEgress} pull follow as the correctness backstop for every
 * non-forged/catch-up block and for a push that arrives before the relay linked its parent.
 *
 * <p><b>Trust:</b> the push rides the same authenticated channel the pull rides — the dialer
 * already proved it is this pool's producer ({@link RelayAuth#challengeAndVerify}) before this
 * responder is even started, so the relay trusts a pushed block exactly as it trusts a pulled one.
 * No new trust root; the block is canonical by construction (bean forged it).
 *
 * <p><b>Byte-identical to the pull path.</b> The relay re-derives {@code (blockNo, slot, hash,
 * prevHash)} by decoding the pushed {@code ns8Header} with {@link BlockHeader#decode} — <em>exactly
 * as {@code N2nFollowEngine} does for the RollForward header</em> — and stores the pushed {@code
 * ns8Header} + {@code cardanoBlock} bytes verbatim. For a given forged block those are the same two
 * byte strings a pull would deliver, so the ingested block is byte-identical whichever path filled
 * the window (preserving the CBOR tag-24 original-bytes invariant — nothing is re-encoded here).
 *
 * <p><b>Extend-only.</b> Ingest is a plain {@link FollowSink#addBlock}, whose sole check is that
 * the block links the current tip; it never rolls back, clears or re-anchors the window. A push
 * that does not link the tip (the relay is behind) is refused with {@code accepted=false} and left
 * to the pull path — the push can never wipe or fork the {@code #52}-safe served window.
 */
public final class RelayBlockPushServer {

  private final MuxChannel channel;
  private final FollowSink window;
  private final String peer;
  private final ProtocolViolationLog violations;

  public RelayBlockPushServer(MuxChannel channel, FollowSink window) {
    this(channel, window, "?", ProtocolViolationLog.shared());
  }

  /**
   * As above, attributing any producer protocol violation on this push channel to {@code peer} and
   * routing it through {@code violations}.
   */
  public RelayBlockPushServer(
      MuxChannel channel, FollowSink window, String peer, ProtocolViolationLog violations) {
    this.channel = channel;
    this.window = window;
    this.peer = peer;
    this.violations = violations;
  }

  /**
   * Ingest pushed blocks until the producer says {@code Done} or the channel closes. Each accepted
   * push is answered with {@code msgAck(accepted)} — the {@code addBlock} verdict — AFTER the block
   * is already in the window (so it is fannable to public peers at once; the ack is confirmation,
   * not on the fan-out critical path).
   */
  public void run() {
    try {
      while (true) {
        RelayBlockPush.Request request = channel.receive(RelayBlockPush::decodeRequest);
        switch (request) {
          case RelayBlockPush.Request.Push push -> {
            boolean accepted = ingest(window, push.header(), push.block());
            channel.send(RelayBlockPush.ack(accepted));
          }
          case RelayBlockPush.Request.Done ignored -> {
            return;
          }
        }
      }
    } catch (MuxException disconnected) {
      // producer disconnected / channel closed (also a send after the peer left) — expected, quiet.
    } catch (RuntimeException violation) {
      // Malformed / out-of-protocol message from the (authenticated but still fallible) producer —
      // end cleanly (MUX-W2), attributing the violation to the peer so it is logged + counted.
      Responders.endOnViolation(violations, peer, "relay-block-push", violation);
    }
  }

  /**
   * Ingest one pushed block into {@code window}, EXTEND-ONLY: decode the header to recover the
   * chain position (byte-identical to the pull path), then {@link FollowSink#addBlock}. Returns the
   * {@code addBlock} verdict ({@code true} = linked the tip and is now served/fannable; {@code
   * false} = did not link — the relay is behind, and its pull follow closes the gap). Throws a
   * {@link ProtocolException} on a header whose era codec is not implemented (the same fail-loud
   * gate the pull path applies), so a garbage/unknown-era push is a protocol violation, never a
   * silent gap.
   */
  public static boolean ingest(FollowSink window, byte[] ns8Header, byte[] cardanoBlock) {
    BlockHeader header = BlockHeader.decode(ns8Header);
    if (!header.isParsed()) {
      throw new ProtocolException(
          "relay cannot window a pushed unparsed header (era codecs pending): "
              + header.era().map(e -> e.displayName()).orElse("unknown era"));
    }
    // via="push": tag the TW-1 (#173) arrival line so a block delivered by the SW-2 fast-path is
    // distinguishable from a pulled one in the tip-diffusion wavefront (WindowedChainReader honors
    // the label; any other FollowSink ignores it).
    return window.addBlock(
        new FollowBlock(
            header.blockNo(),
            header.slot(),
            header.headerHash(),
            header.prevHash(),
            ns8Header,
            cardanoBlock),
        "push");
  }
}
