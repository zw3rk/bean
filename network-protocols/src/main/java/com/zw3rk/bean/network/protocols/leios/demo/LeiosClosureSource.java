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

import java.util.Objects;

/**
 * One peer the EB tx closure can be fetched from: a demo-wire endpoint plus its network magic.
 *
 * <p>A deliberately local value type rather than {@code NetworkTarget}: {@code network-protocols}
 * does not depend on {@code node-diffusion}, and the closure path needs only these three fields.
 * Equality is by value, which is what lets {@link LeiosClosureSources} collapse the common
 * duplicate (an operator passing the same host as both {@code --target} and {@code --peers}).
 */
public record LeiosClosureSource(String host, int port, long magic) {

  public LeiosClosureSource {
    Objects.requireNonNull(host, "host");
  }

  @Override
  public String toString() {
    return host + ":" + port + ":" + magic;
  }
}
