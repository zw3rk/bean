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
package com.zw3rk.bean.node.forkoracle;

/**
 * Thrown by {@link SentryChainClient#fetch(String, int)} when the {@code /v1/chain} call fails — a
 * transport failure, a non-200 response, or a malformed/unexpected-shape response body.
 *
 * <p>Deliberately a <b>checked</b> exception: whether a fork-oracle miss should fail-soft (e.g.
 * fall back to a purely local view) or fail-hard is a caller decision, not one this shared
 * foundation should make by silently swallowing errors into an empty {@link ChainSnapshot}.
 */
public final class SentryChainException extends Exception {

  public SentryChainException(String message) {
    super(message);
  }

  public SentryChainException(String message, Throwable cause) {
    super(message, cause);
  }
}
