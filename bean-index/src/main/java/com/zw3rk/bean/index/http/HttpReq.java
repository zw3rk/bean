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

import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * A transport-neutral view of an HTTP request the bean-index route logic reads: method, path,
 * query/header lookups, and the body. It is shared by every {@link QueryHttpTransport} (JDK and
 * Helidon) so a {@link HttpRoute} is written once and runs unchanged on either.
 *
 * <p>The {@code query}/{@code header} lookups read the live underlying request, so a {@link HttpReq}
 * is valid only during the {@link HttpRoute}'s {@code handle()} call — do not retain it or call
 * {@link #q}/{@link #header} after responding or off-thread. {@code body} is an eager snapshot. Both
 * lookups are first-wins on a repeated name and return {@link Optional#empty()} when absent; an empty
 * string is a present-but-empty value, distinct from absent.
 */
public record HttpReq(
    String method,
    String path,
    UnaryOperator<String> query,
    UnaryOperator<String> header,
    byte[] body) {

  /** The (first) query parameter {@code name}, percent-decoded, or empty if absent. */
  public Optional<String> q(String name) {
    return Optional.ofNullable(query.apply(name));
  }

  /** The (first) request header {@code name}, or empty if absent. Case-insensitive. */
  public Optional<String> header(String name) {
    return Optional.ofNullable(header.apply(name));
  }
}
