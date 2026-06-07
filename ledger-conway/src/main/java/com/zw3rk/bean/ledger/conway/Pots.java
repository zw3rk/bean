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
 * The protocol money pots at an epoch boundary: the {@code treasury} and
 * {@code reserves} (from the {@code AccountState}) and the {@code fees}
 * accumulated over the epoch (the snapshot's {@code ssFee}). The reward
 * calculation draws monetary expansion from {@code reserves} and adds
 * {@code fees} to the reward pot.
 */
public record Pots(long treasury, long reserves, long fees) {}
