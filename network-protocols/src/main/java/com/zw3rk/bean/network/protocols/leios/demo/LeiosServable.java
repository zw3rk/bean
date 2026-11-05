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

import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;

/**
 * Whatever a relay can serve on the demo Leios wire: notifications (mux 18, {@link
 * DemoLeiosNotify}) and bodies (mux 19, {@link DemoLeiosFetch}, via the inherited {@link
 * DemoLeiosFetchServer.Store}).
 *
 * <p>This is the seam that lets a caller supply ITS OWN store to {@link
 * com.zw3rk.bean.network.protocols.api.InboundN2nListener} / the responder bundle, instead of
 * the hard-coded {@link LeiosRelayStore}. {@link LeiosRelayStore} already implements both methods,
 * so declaring it a {@code LeiosServable} is a pure type-level change (PLAN-RELAY-leios-carriage.md
 * §2.3). A second implementation, {@code LeiosVoteBuffer} (the fly relay's byte-bounded vote
 * carrier), serves votes only — its {@link DemoLeiosFetchServer.Store} half is always the empty
 * hold (no bodies).
 */
public interface LeiosServable extends DemoLeiosFetchServer.Store {

  /** The notification stream (mux 18) this layer offers a fresh downstream subscriber. */
  DemoLeiosNotifyServer.Source notificationSource();

  /**
   * As {@link #notificationSource()} for a subscriber that speaks {@code wire}. The default keeps
   * the no-argument source, which is what a layer with one stream already served. {@link
   * LeiosRelayStore} overrides it so a W42 subscriber takes the rc-2026w41 offer discipline.
   */
  default DemoLeiosNotifyServer.Source notificationSource(WireGeneration wire) {
    return notificationSource();
  }

  /**
   * As {@link #notificationSource(WireGeneration)} for the producer's backhaul to its relay: with
   * {@code replayOwn}, a layer that originates Leios traffic re-offers what the previous session may
   * have lost (see {@link LeiosRelayStore#notificationSource(WireGeneration, boolean)}). The default
   * ignores the flag.
   */
  default DemoLeiosNotifyServer.Source notificationSource(
      WireGeneration wire, boolean replayOwn) {
    return notificationSource(wire);
  }
}
