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
package com.zw3rk.bean.ledger.conway;

import java.util.List;

/**
 * The stake-pool parameters the reward calculation needs: the operator's {@code pledge} and fixed
 * {@code cost}, the {@code margin} (operator's cut), the {@code rewardAccount} credential its
 * leader reward is paid to, and the {@code owners} (key credentials whose stake counts toward the
 * pledge). Decoded from the snapshot's frozen pool parameters (the {@code SnapShot}'s second
 * field).
 */
public record PoolParameters(
    long pledge, long cost, Ratio margin, Credential rewardAccount, List<Credential> owners) {}
