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
package com.zw3rk.bean.network.protocols.leios.demo;

/**
 * A {@code MsgLeiosVotes} whose signature lacks the compression flag (bit 7 of byte 0): a decode
 * failure, as in both upstream revisions (rc-2026w47 {@code mkLeiosSignatureBytes}, {@code
 * LeiosDemoTypes.hs:1362-1366, 1398} at d91b35575; rc-2026w46 {@code decodeFixedSized} unpacking
 * the point). An {@link IllegalStateException}, like every other vote decode failure, so a
 * consumer loop ends its session on it; its own type lets a caller that must tell a protocol
 * violation from a dropped connection (NodeFollower) recognise it.
 */
public final class LeiosVoteUncompressedSignatureException extends IllegalStateException {

  private static final long serialVersionUID = 1L;

  LeiosVoteUncompressedSignatureException() {
    super("LeiosNotify vote signature is not a compressed G1 point (flag bit clear)");
  }
}
