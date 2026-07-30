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
package com.zw3rk.bean.index;

import java.util.Objects;

/** Fail-closed restore, conversion, and replay decisions for accounting checkpoints. */
final class AccountingRestorePlanner {

  enum Format {
    PROVIDER_V3,
    PROVIDER_V2,
    BEAN_V1,
    BEAN_V2,
    INVALID_OR_MISSING
  }

  enum Position {
    AT_TIP,
    BEHIND,
    AHEAD,
    NONE
  }

  enum Decision {
    RESTORE,
    RESTORE_AND_REPLAY,
    CONVERT,
    REPLAY,
    FAIL
  }

  record Request(
      Format format,
      Position position,
      boolean supplementalSeedComplete,
      boolean fullUtxo,
      boolean replayAvailable) {

    Request {
      Objects.requireNonNull(format, "format");
      Objects.requireNonNull(position, "position");
    }
  }

  record Plan(Decision decision) {

    Plan {
      Objects.requireNonNull(decision, "decision");
    }
  }

  private AccountingRestorePlanner() {}

  static Plan plan(Request request) {
    Objects.requireNonNull(request, "request");
    Decision decision =
        switch (request.format()) {
          case PROVIDER_V3 ->
              switch (request.position()) {
                case AT_TIP -> Decision.RESTORE;
                case BEHIND ->
                    request.replayAvailable() ? Decision.RESTORE_AND_REPLAY : Decision.FAIL;
                case AHEAD, NONE -> replayOrFail(request);
              };
          case PROVIDER_V2, BEAN_V1, BEAN_V2 ->
              request.position() == Position.AT_TIP
                      && request.supplementalSeedComplete()
                      && request.fullUtxo()
                  ? Decision.CONVERT
                  : replayOrFail(request);
          case INVALID_OR_MISSING -> replayOrFail(request);
        };
    return new Plan(decision);
  }

  private static Decision replayOrFail(Request request) {
    return request.replayAvailable() ? Decision.REPLAY : Decision.FAIL;
  }
}
