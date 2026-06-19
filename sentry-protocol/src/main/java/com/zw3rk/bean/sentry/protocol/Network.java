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
package com.zw3rk.bean.sentry.protocol;

/** A Cardano network the sentry can attach to, with its handshake {@code networkMagic}. */
public enum Network {
  PREVIEW(2L),
  PREPROD(1L),
  MAINNET(764824073L);

  private final long magic;

  Network(long magic) {
    this.magic = magic;
  }

  public long magic() {
    return magic;
  }

  /** The lower-case wire name carried in events (e.g. "mainnet"). */
  public String wireName() {
    return name().toLowerCase();
  }

  /** Parse a network by name (case-insensitive). */
  public static Network fromName(String name) {
    return Network.valueOf(name.trim().toUpperCase());
  }
}
