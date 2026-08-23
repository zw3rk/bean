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

  /** The protocol/channel id whose CLEAN close produced this, or -1 for any other transport fault. */
  private final int closedChannelId;

  public MuxException(String message) {
    super(message);
    this.closedChannelId = -1;
  }

  public MuxException(String message, Throwable cause) {
    super(message, cause);
    this.closedChannelId = -1;
  }

  private MuxException(String message, int closedChannelId) {
    super(message);
    this.closedChannelId = closedChannelId;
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
}
