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
package com.zw3rk.bean.network.protocols;

/**
 * Marks an owner-callback failure that says the header being served is no longer on our chain (it
 * left while its payload was being built). A ChainSync responder that meets it has not sent the
 * header, so it answers the same request again from the chain as it now is: the next header, a
 * rollback, or a wait at the tip. This is the ordinary ChainSync handling of a chain change.
 */
public interface HeaderWithdrawn {}
