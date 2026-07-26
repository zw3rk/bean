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
package com.zw3rk.bean.node.mithril;


/**
 * The Mithril {@code CardanoDbBeacon} — what identifies a {@code CardanoDatabase} signed entity —
 * plus the {@code network} name mithril's own certificate metadata / registration messages carry
 * alongside it (research digest {@code lode/research/mithril/bean-native-signer.md} §6, the {@code
 * Entity} table: {@code CardanoDbBeacon{epoch, immutable_file_number}}).
 *
 * @param network the canonical Cardano network name ({@code "mainnet"}/{@code "preprod"}/{@code
 *     "preview"} — {@link com.zw3rk.bean.consensus.runtime.EpochSchedule#networkName}), <b>not</b> the
 *     Mithril aggregator environment name ({@code "release-mainnet"}); see that method's Javadoc.
 * @param epoch the current epoch.
 * @param immutableFileNumber the highest immutable-file index bean's {@link
 *     com.zw3rk.bean.storage.ImmutableDb} has settled — see {@link
 *     BeanMithrilChainObserver}'s class Javadoc for exactly how this is derived and its open
 *     precision question (S3-OQ-1; the byte-exact cardano-node chunk framer is S2, not yet built).
 */
public record MithrilBeacon(String network, long epoch, long immutableFileNumber) {}
