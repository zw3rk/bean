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

import com.zw3rk.bean.sentry.event.RawObject;
import com.zw3rk.bean.sentry.event.SentryPayload;

/**
 * Where every captured observation goes. The capture code calls {@link #publish} on the protocol
 * threads; the sink stamps the envelope (sensor identity, clocks, sequence) and persists durably,
 * <em>without blocking on the network upload</em> (design §6.2). Raw tx/block CBOR goes through
 * {@link #publishRawObject}, which returns a content-addressed reference for the event to carry.
 *
 * <p>Implementations must be safe to call from many virtual threads at once.
 */
public interface SentryEventSink extends AutoCloseable {

  /** Stamp and persist an observation captured on a peer connection. */
  void publish(SentryPayload payload, PeerContext peer);

  /** Persist a sensor-local observation (e.g. health) with no peer context. */
  void publishLocal(SentryPayload payload);

  /** Persist a raw artifact (tx/block CBOR) by content hash; returns its reference for events. */
  String publishRawObject(RawObject object);

  /** Force buffered records to durable storage. */
  void flush();

  /** How many records have been dropped under capacity pressure (priority shedding). */
  long droppedCount();

  @Override
  void close();
}
