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
package com.zw3rk.bean.network.protocols.objectdiffusion;

import com.zw3rk.bean.network.protocols.ProtocolException;
import java.util.Objects;

/**
 * A typed ObjectDiffusion protocol violation (upstream {@code ObjectDiffusionInboundError} /
 * {@code ObjectDiffusionOutboundError} in ouroboros-consensus {@code
 * MiniProtocol/ObjectDiffusion/{Inbound,Outbound}.hs}). Every violation is terminal for the
 * connection: the detecting driver records a {@link
 * com.zw3rk.bean.network.protocols.ProtocolViolation} and closes the mux.
 */
public final class ObjectDiffusionProtocolException extends ProtocolException {

  /** The eleven upstream ObjectDiffusion errors: four inbound, seven outbound. */
  public enum Kind {
    // ObjectDiffusionInboundError (the client/pulled-from peer misbehaved)
    OBJECTS_DIFFERENT_THAN_REQUESTED,
    OBJECT_IDS_NOT_REQUESTED,
    OBJECT_IDS_ALREADY_KNOWN,
    OBJECT_IDS_DUPLICATE,
    // ObjectDiffusionOutboundError (the requesting peer misbehaved)
    ACKED_TOO_MANY_OBJECT_IDS,
    REQUESTED_NOTHING,
    REQUESTED_TOO_MANY_OBJECT_IDS,
    REQUEST_BLOCKING,
    REQUEST_NON_BLOCKING,
    REQUESTED_UNAVAILABLE_OBJECT,
    REQUESTED_DUPLICATE_OBJECT
  }

  private final Kind kind;

  public ObjectDiffusionProtocolException(Kind kind, String message) {
    super(message);
    this.kind = Objects.requireNonNull(kind, "kind");
  }

  /** The typed violation kind (the stable metrics bucket). */
  public Kind kind() {
    return kind;
  }
}
