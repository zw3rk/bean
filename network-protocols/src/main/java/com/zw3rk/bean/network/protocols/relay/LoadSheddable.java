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
package com.zw3rk.bean.network.protocols.relay;

/**
 * An inbound-serving surface whose concurrent-connection load can be capped and shed under memory
 * pressure. {@link RelayServer} implements it; a memory governor (node-app's {@code
 * RelayMemoryGovernor}) polls a machine's RSS and drives the target down under pressure, back up
 * when it eases. The seam keeps the governor (which needs node-app's {@code ProcessMemory}) out of
 * this network-leaf module while letting it actuate the relay's inbound cap.
 *
 * <p>The two levers are complementary: {@link #setEffectiveMaxConnections(int)} bounds FUTURE
 * accepts (a soft cap below the hard ceiling), and {@link #shedExcess(int)} closes CURRENT
 * connections down to a target so the freed per-connection native memory is reclaimed immediately,
 * not only as peers happen to leave.
 */
public interface LoadSheddable {

  /** The hard configured ceiling — the effective cap is never raised above this. */
  int maxConnections();

  /** Inbound connections currently being served. */
  int activeConnections();

  /**
   * Set the soft cap on future accepts. Clamped to {@code [1, maxConnections()]}. Accepts beyond it
   * are refused (the socket is closed) until the cap is raised again.
   */
  void setEffectiveMaxConnections(int n);

  /**
   * Close live connections until at most {@code target} remain, reclaiming their native buffers
   * now. A no-op when already at/below {@code target}. Returns the number of connections closed.
   */
  int shedExcess(int target);
}
