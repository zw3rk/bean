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
package com.zw3rk.bean.node.mithril;

import com.zw3rk.bean.node.mithril.MithrilFetchPolicy.ValidatedFetch;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Opens one HTTPS response for a {@link ValidatedFetch}, dialling a pinned address (CON-19).
 *
 * <p>The contract: {@code open} connects to {@code dial} — one of the addresses the fetch was
 * validated at — literally, never re-resolving {@code target.host()}. TLS still authenticates the
 * original host (SNI, Host header, hostname verification), so pinning the TCP dial does not weaken
 * the TLS authentication; it only removes the DNS-rebinding window between the policy check and the
 * connect. The production implementation is {@link PinnedHttpsTransport}; tests inject fakes to
 * drive redirect and rebinding cases hermetically.
 */
public interface PinnedTransport {

  /** One HTTP response: the status, the headers, and the open body (caller closes it). */
  record Response(int statusCode, Map<String, List<String>> headers, InputStream body) {}

  /**
   * GET {@code target.uri()} from {@code dial}. {@code connectTimeout} bounds the TCP+TLS connect;
   * {@code readTimeout} bounds each blocking read on the returned body. Throws {@link IOException}
   * when the connect fails (callers may retry with the next validated address).
   */
  Response open(
      ValidatedFetch target, InetAddress dial, Duration connectTimeout, Duration readTimeout)
      throws IOException;
}
