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
package com.zw3rk.bean.network.protocols.keepalive;

import com.zw3rk.bean.network.protocols.ProtocolException;

/**
 * CN119: the typed counterpart of the reference's {@code KeepAliveCookieMissmatch}
 * (KeepAlive/Client.hs:53): the peer echoed a different cookie than the one sent. A {@link
 * ProtocolException}, so every existing catch keeps working; the message is unchanged.
 */
public final class KeepAliveCookieMismatchException extends ProtocolException {

  private static final long serialVersionUID = 1L;

  private final int sent;
  private final int echoed;

  public KeepAliveCookieMismatchException(int sent, int echoed) {
    super("keep-alive cookie mismatch: sent " + sent + ", got " + echoed);
    this.sent = sent;
    this.echoed = echoed;
  }

  /** The cookie we sent. */
  public int sent() {
    return sent;
  }

  /** The cookie the peer echoed. */
  public int echoed() {
    return echoed;
  }
}
