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

import java.io.IOException;

/**
 * A non-2xx {@code HttpSignerAggregatorClient} response, carrying the HTTP status code so {@link
 * MithrilSignerLoop} can classify a failed submission as terminal (a 4xx — the aggregator has
 * definitively rejected this request; the message is closed, or the registration is a duplicate)
 * versus retryable (5xx / network — the current, unclassified behaviour: log and retry next
 * cycle). Message text is unchanged from a plain {@link IOException} — only the status code is
 * new, surfaced information.
 */
final class AggregatorHttpException extends IOException {

  private final int statusCode;

  AggregatorHttpException(String message, int statusCode) {
    super(message);
    this.statusCode = statusCode;
  }

  int statusCode() {
    return statusCode;
  }

  /**
   * {@code 4xx} — a definitive client-side rejection, never fixed by an identical retry. The
   * three 4xx statuses that name a transient condition (ZD87) are NOT definitive: 408 Request
   * Timeout, 425 Too Early and 429 Too Many Requests are retried like a 5xx, so a throttled POST
   * does not durably drop the beacon's signature.
   */
  boolean isClientError() {
    return statusCode >= 400
        && statusCode < 500
        && statusCode != 408
        && statusCode != 425
        && statusCode != 429;
  }
}
