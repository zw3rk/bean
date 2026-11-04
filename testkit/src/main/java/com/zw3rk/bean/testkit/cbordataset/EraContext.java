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
package com.zw3rk.bean.testkit.cbordataset;

/**
 * The era a run decodes under, as the dataset's own reference report states it (CBD rule 7): never
 * a guess.
 *
 * @param era {@code conway} or {@code dijkstra}
 * @param protocolVersion the report's {@code protocol_version}, e.g. {@code 11.0}
 * @param corpus the report's {@code corpus} name, e.g. {@code conway-123-100}
 */
public record EraContext(String era, String protocolVersion, String corpus, String datasetCommit) {

  public EraContext(String era, String protocolVersion, String corpus) {
    this(era, protocolVersion, corpus, "0".repeat(40));
  }

  /** The major protocol version, the number before the dot. */
  public int protocolMajor() {
    int dot = protocolVersion.indexOf('.');
    return Integer.parseInt(dot < 0 ? protocolVersion : protocolVersion.substring(0, dot));
  }
}
