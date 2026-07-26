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
package com.zw3rk.bean.node.n2n;

/** Opens neutral initiator-side N2N follow sessions. */
@FunctionalInterface
public interface N2nFollowSessionFactory {

  N2nFollowSession connect(PeerEndpoint endpoint);

  /** Parse a {@code host:port} authority and delegate to the typed endpoint entry point. */
  default N2nFollowSession connect(String authority) {
    return connect(PeerEndpoint.parse(authority));
  }
}
