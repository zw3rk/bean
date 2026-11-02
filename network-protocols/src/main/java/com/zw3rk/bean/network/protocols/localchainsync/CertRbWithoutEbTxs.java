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

import com.zw3rk.bean.network.protocols.Point;
import java.util.Objects;

/**
 * Thrown by the N2C LocalChainSync server when it cannot send a certifying ranking block (CertRB)
 * with its certified EB's transactions. It ends that client's connection; the block is never sent
 * as stored. Mirrors ouroboros-consensus {@code CertRbWithoutEbTxs} ({@code 2416493b}, {@code
 * ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/
 * Server.hs:231-254}, added by {@code ef057f7b}, rc-2026w44).
 *
 * <p>Upstream: "A correct node never gets here, so this means a bug elsewhere in the node." bean
 * adopts a CertRB before it is sure to hold the closure (a conceded closure folds body-only), so
 * here it can also mean that bean does not hold the closure.
 */
public final class CertRbWithoutEbTxs extends RuntimeException
    implements com.zw3rk.bean.network.protocols.OwnerEndsConnection {

  /** Why the EB's transactions could not be added (upstream {@code CertRbWithoutEbTxsReason}). */
  public enum Reason {
    /** The block before the CertRB announced no EB, or is not known ({@code NoAnnouncement}). */
    NO_ANNOUNCEMENT,
    /** The stored CertRB does not decode as a Dijkstra block ({@code Undecodable}). */
    UNDECODABLE,
    /** The EB's transactions are not held, or one does not decode ({@code EbTxsUnavailable}). */
    EB_TXS_UNAVAILABLE
  }

  private final transient Point point;
  private final Reason reason;

  public CertRbWithoutEbTxs(Point point, Reason reason, String detail) {
    super(
        "CertRbWithoutEbTxs at "
            + point
            + ": "
            + Objects.requireNonNull(reason, "reason")
            + (detail == null || detail.isEmpty() ? "" : " (" + detail + ")"));
    this.point = point;
    this.reason = reason;
  }

  /** The CertRB's point. */
  public Point point() {
    return point;
  }

  public Reason reason() {
    return reason;
  }
}
