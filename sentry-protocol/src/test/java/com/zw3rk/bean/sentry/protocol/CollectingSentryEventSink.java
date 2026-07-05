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
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/** In-memory {@link SentryEventSink} for tests: collects payloads and raw objects for assertions. */
public final class CollectingSentryEventSink implements SentryEventSink {

  public final List<SentryPayload> payloads = new CopyOnWriteArrayList<>();
  public final List<RawObject> rawObjects = new CopyOnWriteArrayList<>();

  @Override
  public void publish(SentryPayload payload, PeerContext peer) {
    payloads.add(payload);
  }

  @Override
  public void publishLocal(SentryPayload payload) {
    payloads.add(payload);
  }

  @Override
  public String publishRawObject(RawObject object) {
    rawObjects.add(object);
    return object.localRef();
  }

  @Override
  public void flush() {}

  @Override
  public long droppedCount() {
    return 0;
  }

  @Override
  public void close() {}

  /** The first payload whose {@code eventKind} matches, if any. */
  public Optional<SentryPayload> firstOfKind(String eventKind) {
    return payloads.stream().filter(p -> p.eventKind().equals(eventKind)).findFirst();
  }
}
