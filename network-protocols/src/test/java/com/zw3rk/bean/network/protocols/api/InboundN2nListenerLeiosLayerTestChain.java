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
package com.zw3rk.bean.network.protocols.api;

import java.util.List;
import java.util.Optional;

/** A chain view with nothing to serve, for tests that only exercise the Leios layer. */
final class InboundN2nListenerLeiosLayerTestChain {
  private InboundN2nListenerLeiosLayerTestChain() {}

  static InboundN2nListener.ChainView empty() {
    return new InboundN2nListener.ChainView() {
      @Override
      public N2nResponderSession.Tip tip() {
        return new N2nResponderSession.Tip(N2nResponderSession.Point.origin(), -1);
      }

      @Override
      public Optional<N2nResponderSession.Point> findIntersect(
          List<N2nResponderSession.Point> points) {
        return Optional.of(N2nResponderSession.Point.origin());
      }

      @Override
      public Optional<N2nResponderSession.Header> nextHeader(N2nResponderSession.Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(N2nResponderSession.Point point) {
        return Optional.empty();
      }
    };
  }
}
