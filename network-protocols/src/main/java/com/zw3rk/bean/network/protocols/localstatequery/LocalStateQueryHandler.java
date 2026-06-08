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
package com.zw3rk.bean.network.protocols.localstatequery;

/**
 * Answers a LocalStateQuery query: opaque query CBOR in, opaque result CBOR out. The protocol server
 * ({@link LocalStateQueryServer}) stays generic over the (HardFork/era-specific) query encodings;
 * the node supplies an implementation that decodes the query and produces the result from genesis,
 * the chain tip and (where loaded) the ledger state.
 */
@FunctionalInterface
public interface LocalStateQueryHandler {

  /**
   * Answer {@code queryCbor}, returning the result as one CBOR item (spliced verbatim into
   * {@code [4, result]}). Implementations should throw for a query they cannot serve; the server
   * turns that into a protocol error (tearing down just this connection).
   */
  byte[] answer(byte[] queryCbor);
}
