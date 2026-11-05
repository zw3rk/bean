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

import com.zw3rk.bean.network.protocols.HeaderWithdrawn;
import com.zw3rk.bean.network.protocols.Point;

/**
 * Thrown by a {@link CertRbInline.ClosureSource} while it waits for a CertRB's closure when the
 * CertRB is no longer served (it left the chain, for example because the fold parked it and the
 * follower dropped it). The responder has not sent it, so it answers the client's request again
 * from the chain as it now is: what any ChainSync server does when its chain changes.
 */
public final class CertRbWithdrawn extends RuntimeException implements HeaderWithdrawn {

  private final transient Point point;

  public CertRbWithdrawn(Point point) {
    super("CertRB " + point + " left the chain while its EB's transactions were awaited");
    this.point = point;
  }

  public Point point() {
    return point;
  }
}
