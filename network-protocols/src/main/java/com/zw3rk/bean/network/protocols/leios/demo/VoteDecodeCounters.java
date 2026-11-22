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
package com.zw3rk.bean.network.protocols.leios.demo;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Counters of the LeiosNotify vote decoder. Process wide because {@link DemoLeiosNotify}'s decoder
 * is a static function of the message bytes, with no session to hang a counter on (an interface
 * cannot hold mutable private state); read by {@link DemoLeiosNotify#uncompressedSignaturesRefused}
 * and the relay status line.
 */
final class VoteDecodeCounters {

  /** {@code MsgLeiosVotes} messages refused because a signature lacked the compression flag. */
  static final AtomicLong UNCOMPRESSED_SIGNATURES_REFUSED = new AtomicLong();

  private VoteDecodeCounters() {}
}
