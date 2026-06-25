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
package com.zw3rk.bean.index.dex;

import java.math.BigInteger;

/**
 * One OHLC candlestick for a trading pair over a slot bucket (ADR-0028). Prices are ADA per token
 * (raw — decimal-adjustment is a serving concern); {@code volumeAda} is the summed ADA-side volume.
 */
public record Candle(
    long bucketStart,
    long intervalSlots,
    double open,
    double high,
    double low,
    double close,
    BigInteger volumeAda,
    long trades) {}
