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

/**
 * The protocol parameters that drive the epoch reward calculation: {@code rho}
 * (monetary expansion, the fraction of reserves released each epoch), {@code tau}
 * (treasury cut), {@code a0} (pledge influence), and {@code nOpt} (the desired
 * number of pools {@code k}, giving the saturation point {@code z0 = 1/nOpt}).
 * Positional indices 8–11 of the Conway protocol-parameter array.
 */
public record RewardParams(Ratio rho, Ratio tau, Ratio a0, long nOpt) {}
