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

/**
 * Mithril tests.
 *
 * <h2>Local-only real-data gates (opt-in)</h2>
 *
 * <p>These tests read large real mainnet data that is never committed. Each one has no default
 * path. Without its property or variable it is skipped, and the skip message names that property.
 *
 * <table>
 *   <caption>Opt-in properties</caption>
 *   <tr><th>Test</th><th>Property</th><th>Names</th></tr>
 *   <tr><td>{@code IncrementalTrioDigesterMainnetByronEbbLocalTest}</td>
 *       <td>{@code -Dcardano.bean.mithril.realdata.dir}</td>
 *       <td>directory with {@code mainnet-byron-ebb/immutable/} and {@code
 *           mainnet-cdb-digests-latest.json}</td></tr>
 *   <tr><td>{@code IncrementalTrioDigesterMainnetRealDataTest}</td>
 *       <td>{@code -Dcardano.bean.mithril.realdata.dir}</td>
 *       <td>directory with {@code cdb-real-immutable-09231-09233/}, {@code
 *           mainnet-cdb-digests-latest.json} and {@code
 *           mainnet-artifact_cardano-database.json}</td></tr>
 *   <tr><td>{@code history.HistoryBackfillLocalGateTest}</td>
 *       <td>{@code -Dbean.evidence.dir}</td>
 *       <td>directory with {@code mithril-history/}</td></tr>
 *   <tr><td>{@code CsdMarkEpoch659CertifiedRootGateTest}</td>
 *       <td>environment variable {@code BEAN_H1_SIGMA}</td>
 *       <td>path of the {@code h1-sigma.json} dump</td></tr>
 * </table>
 *
 * <p>Gradle forwards {@code cardano.bean.mithril.realdata.dir} and {@code bean.evidence.dir} from
 * its own command line to the test JVM.
 */
package com.zw3rk.bean.node.mithril;
