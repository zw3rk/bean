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

import java.util.List;

/**
 * Where a follower reports peer addresses it discovered over the N2N <b>PeerSharing</b>
 * mini-protocol — the basis for finding sentry-peers via the P2P network rather than a static list
 * (design §6.1). The agent's {@link PeerPool} is the production sink; tests use a collector.
 */
@FunctionalInterface
public interface PeerSink {

  /** Offer freshly-discovered peer addresses to the pool. */
  void discovered(List<PeerAddress> peers);

  /** A sink that drops everything — for a follower run with no discovery wired. */
  PeerSink NONE = peers -> {};
}
