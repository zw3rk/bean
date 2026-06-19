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
package com.zw3rk.bean.sentry.spool;

/**
 * Thrown by {@link Spool#append} when the spool is at its byte cap and no acknowledged segment can
 * be reclaimed. The caller (the event sink) catches this and applies its priority drop policy —
 * shedding low-value records (raw bodies first) while preserving ids/headers (design §6.2).
 */
public final class SpoolFullException extends RuntimeException {
  public SpoolFullException(String message) {
    super(message);
  }
}
