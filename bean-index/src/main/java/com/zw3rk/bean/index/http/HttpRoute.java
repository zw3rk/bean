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

/**
 * The bean-index route logic, transport-agnostic: it maps a {@link HttpReq} to a {@link HttpReply}
 * and should map its own expected errors (400/404/405/…) to a reply. An <em>uncaught</em> exception
 * is turned into a reply by the transport's error mapper (so the server keeps its own 500 shape).
 * The same {@code HttpRoute} runs unchanged on either {@link QueryHttpTransport}.
 */
@FunctionalInterface
public interface HttpRoute {
  HttpReply handle(HttpReq req);
}
