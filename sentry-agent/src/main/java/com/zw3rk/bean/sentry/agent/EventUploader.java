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
package com.zw3rk.bean.sentry.agent;

import com.zw3rk.bean.sentry.protocol.SpoolingEventSink;

/**
 * Drains the durable spools and ships them onward — the slow, async side of the pipeline that the
 * capture threads never block on (design §6.2). The default {@link LocalDirUploader} ships to local
 * files (runnable with no central service); a future HTTP/gRPC+mTLS uploader ships to the regional
 * ingest gateway (infra doc) behind the same interface.
 */
public interface EventUploader {

  /**
   * Drain everything currently spooled, ship it, and acknowledge it (so the spool reclaims the
   * segments). Returns the number of records shipped. Must not throw on a transient ship failure —
   * leave the records unacknowledged for the next cycle.
   */
  int drainOnce(SpoolingEventSink sink);
}
