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
package com.zw3rk.bean.index.http;

import java.nio.charset.StandardCharsets;

/**
 * A transport-neutral HTTP reply a {@link HttpRoute} returns: status, content type (nullable — no
 * Content-Type header set when null), and body bytes. The {@link QueryHttpTransport} writes it
 * verbatim (a HEAD request suppresses the body but keeps the status/headers, per RFC 9110).
 */
public record HttpReply(int status, String contentType, byte[] body) {

  /** A {@code application/json} reply from a UTF-8 JSON string. */
  public static HttpReply json(int status, String json) {
    return new HttpReply(status, "application/json", json.getBytes(StandardCharsets.UTF_8));
  }

  /** A {@code text/plain} reply from a UTF-8 string (e.g. Prometheus exposition). */
  public static HttpReply text(int status, String contentType, String body) {
    return new HttpReply(status, contentType, body.getBytes(StandardCharsets.UTF_8));
  }
}
