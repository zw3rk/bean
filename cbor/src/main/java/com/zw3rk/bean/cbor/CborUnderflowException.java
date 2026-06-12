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
package com.zw3rk.bean.cbor;

/**
 * Thrown when decoding runs past the end of the available input — i.e. the bytes so far are a valid
 * prefix but the item is incomplete. Distinct from a plain {@link CborException} (which signals
 * genuinely malformed / ill-formed data — note the decoder accepts non-canonical-but-well-formed
 * encodings, e.g. non-minimal integers) so the mux framing layer can tell "wait for more bytes"
 * apart from "this stream is broken".
 */
public final class CborUnderflowException extends CborException {

  public CborUnderflowException(String message) {
    super(message);
  }
}
