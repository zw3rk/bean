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
package com.zw3rk.bean.network.protocols.localchainsync;

import com.zw3rk.bean.network.protocols.OwnerEndsConnection;

/**
 * Thrown by a {@link CertRbInline.ClosureSource} that stops waiting because the client has gone.
 * The responder ends quietly: nothing is logged or counted for a client that is not there.
 */
public final class ClientLeft extends RuntimeException implements OwnerEndsConnection {

  public ClientLeft() {
    super("the LocalChainSync client left while a CertRB's EB transactions were awaited");
  }
}
