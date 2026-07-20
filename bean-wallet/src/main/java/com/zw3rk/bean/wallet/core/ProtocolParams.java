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
package com.zw3rk.bean.wallet.core;

/**
 * The subset of the node's live Conway protocol parameters the wallet CLI needs for auto-fee
 * ({@code minFeeA}/{@code minFeeB} — {@link TransactionBuilder#build}'s fixpoint fee calc is {@code
 * fee = minFeeB + minFeeA * signedSize}). Parsed from the {@code GetCurrentPParams} LocalStateQuery
 * result by {@link ProtocolParamsParser}; deliberately narrow — widen with more fields (key/pool
 * deposit, coinsPerUtxoByte) only when a caller actually needs them (deposit-sizing verbs, gaps 3/4
 * of {@code lode/plan/bean-wallet-gaps.md}).
 */
public record ProtocolParams(long minFeeA, long minFeeB) {}
