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
package com.zw3rk.bean.network.protocols.api;

/**
 * The api&lt;-&gt;internal {@code Point}/{@code Tip} bridge, single-sourced per DRY-5.
 *
 * <p>Pure converters between the published {@link N2nResponderSession.Point}/{@link
 * N2nResponderSession.Tip} records and the internal {@code
 * com.zw3rk.bean.network.protocols.Point}/{@code Tip} wire types. Both {@link
 * InboundN2nListener} and {@link OutboundN2nCaptureTransport} delegate here so the conversion can
 * never drift between the inbound and outbound sides.
 */
final class ApiPoints {

  private ApiPoints() {}

  /**
   * Whether a wire point can be expressed as a facade point. The wire decoders accept a 1..32 byte
   * hash, the facade only 32 bytes; a shorter hash names no block of any chain, so a peer-supplied
   * one must be answered as "not found", never handed to {@link #fromInternal} (ZD40).
   */
  static boolean representable(com.zw3rk.bean.network.protocols.Point point) {
    return point.isOrigin() || point.hash().length == 32;
  }

  static com.zw3rk.bean.network.protocols.Point toInternal(N2nResponderSession.Point point) {
    return point.isOrigin()
        ? com.zw3rk.bean.network.protocols.Point.ORIGIN
        : com.zw3rk.bean.network.protocols.Point.at(point.slot(), point.hash());
  }

  static N2nResponderSession.Point fromInternal(
      com.zw3rk.bean.network.protocols.Point point) {
    return point.isOrigin()
        ? N2nResponderSession.Point.origin()
        : N2nResponderSession.Point.at(point.slotNo(), point.hash());
  }

  static N2nResponderSession.Tip fromInternal(com.zw3rk.bean.network.protocols.Tip tip) {
    return new N2nResponderSession.Tip(fromInternal(tip.point()), tip.blockNo());
  }
}
