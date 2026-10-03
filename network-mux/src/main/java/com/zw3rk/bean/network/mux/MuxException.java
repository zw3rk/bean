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
package com.zw3rk.bean.network.mux;

/** Signals a mux/bearer transport failure (I/O error, EOF, or a closed channel). */
public final class MuxException extends RuntimeException {

  /**
   * The protocol/channel id whose CLEAN close produced this, or -1 for any other transport fault.
   */
  private final int closedChannelId;

  /**
   * Whether this is a peer EOF that landed exactly on an SDU frame boundary — see {@link
   * #peerClosed}.
   */
  private final boolean idlePeerClose;

  public MuxException(String message) {
    super(message);
    this.closedChannelId = -1;
    this.idlePeerClose = false;
  }

  public MuxException(String message, Throwable cause) {
    super(message, cause);
    this.closedChannelId = -1;
    this.idlePeerClose = false;
  }

  private MuxException(String message, int closedChannelId) {
    super(message);
    this.closedChannelId = closedChannelId;
    this.idlePeerClose = false;
  }

  private MuxException(String message, boolean idlePeerClose) {
    super(message);
    this.closedChannelId = -1;
    this.idlePeerClose = idlePeerClose;
  }

  /**
   * A peer EOF during an SDU read, carrying the same typed-marker discipline as {@link
   * #channelClosed}: {@code read == 0} means the FIN landed exactly on a frame boundary — the peer
   * finished what it was saying and hung up — while {@code read > 0} is a truncated SDU, which is
   * abnormal. Consumers must not re-derive that from the message text.
   */
  public static MuxException peerClosed(int read, int len) {
    return new MuxException(
        "bearer reached end of stream (peer closed) after " + read + "/" + len + " bytes",
        read == 0);
  }

  /**
   * L-08: a typed marker for a mux CHANNEL CLOSE, so consumers classify it by identity rather than
   * by substring-matching the message text ("channel 0 closed"). {@link #closedChannelId()} then
   * lets a caller tell the benign handshake-channel (0) teardown from a real violation.
   */
  public static MuxException channelClosed(int protocolId) {
    return new MuxException("mux channel " + protocolId + " closed", protocolId);
  }

  /** The cleanly-closed channel id, or -1 if this is not a channel-close. */
  public int closedChannelId() {
    return closedChannelId;
  }

  /**
   * True iff this is a peer EOF that arrived on an SDU frame boundary (nothing half-read). On a
   * bearer whose clients are one-shot — an N2C tool that queries and exits — that is the normal end
   * of every session, not a fault. Walks nothing: see {@link Mux#idlePeerClose} for the cause-chain
   * search a caller needs when the throw may have been wrapped.
   */
  public boolean idlePeerClose() {
    return idlePeerClose;
  }
}
