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

import java.util.UUID;

/**
 * The stable-per-process identity stamped onto every {@link
 * com.zw3rk.bean.sentry.event.SentryEvent}. {@code bootId} changes on each start so a gap in
 * the per-sensor {@code eventSeq} can be told apart from a restart.
 *
 * @param sensorId stable sensor identity (e.g. "fra-light-02")
 * @param bootId unique per process start
 * @param network e.g. "preview"
 * @param captureProfile e.g. "light-body"
 * @param agentVersion the agent build version
 */
public record SensorIdentity(
    String sensorId,
    String bootId,
    String network,
    long networkMagic,
    String captureProfile,
    String agentVersion) {

  /** Build an identity with a freshly-generated boot id. */
  public static SensorIdentity boot(
      String sensorId, Network network, String captureProfile, String agentVersion) {
    return new SensorIdentity(
        sensorId,
        UUID.randomUUID().toString(),
        network.tag(),
        network.magic(),
        captureProfile,
        agentVersion);
  }
}
