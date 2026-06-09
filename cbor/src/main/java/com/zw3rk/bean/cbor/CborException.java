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
 * Thrown when CBOR input is malformed, truncated, of an unexpected type, or not
 * in the canonical form Cardano requires. Unchecked: decoding sits on hot paths
 * and a malformed item is a programming/protocol error, not a recoverable
 * condition the caller is expected to branch on.
 *
 * <p>Subclassed by {@link CborUnderflowException} for the incomplete-input case.
 */
public sealed class CborException extends RuntimeException permits CborUnderflowException {

  public CborException(String message) {
    super(message);
  }

  public CborException(String message, Throwable cause) {
    super(message, cause);
  }
}
