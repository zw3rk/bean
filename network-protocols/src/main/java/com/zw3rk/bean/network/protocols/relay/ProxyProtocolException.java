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
package com.zw3rk.bean.network.protocols.relay;

import java.io.IOException;

/**
 * A PROXY protocol header was present on the stream but malformed or truncated. Distinct from
 * {@link ProxyProtocolHeader.Absent} (no header at all): a present-but-broken header is an
 * adversarial or corrupt signal on a listener that expects a PROXY-protocol balancer, so the relay
 * rejects
 * that connection. Extends {@link IOException} so it flows through the accept path's I/O handling,
 * but is caught explicitly before the generic peer-disconnect handling so the rejection is logged.
 */
public final class ProxyProtocolException extends IOException {

  public ProxyProtocolException(String message) {
    super(message);
  }
}
