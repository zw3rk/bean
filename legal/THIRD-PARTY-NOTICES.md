# Third-party notices

This distribution bundles the components below. Each entry starts with a `Component:` line that
names the shipped file stem; `scripts/check-local-node-distribution-notices.sh` fails staging when a
shipped third-party component has no entry here. License and notice texts are reproduced verbatim
from the shipped artifacts or from the pinned source of the native libraries.

The cardano-bean jars themselves are Apache-2.0 (zw3rk pte. ltd., Moritz Angermann); see `LICENSE`
and `NOTICE` at the distribution root and in each jar's `META-INF`.

"The Apache License 2.0" below means the unmodified text in `LICENSE` at the distribution root.

## Component: bcprov-jdk18on-1.78.1

Bouncy Castle Provider, `lib/bcprov-jdk18on-1.78.1.jar`. License: Bouncy Castle Licence (MIT-style).
Text taken from the jar's `org.bouncycastle.LICENSE.licenseText`.

```text
Copyright (c) 2000-2023 The Legion of the Bouncy Castle Inc. (https://www.bouncycastle.org) 

Permission is hereby granted, free of charge, to any person obtaining a copy of this software 
and associated documentation files (the "Software"), to deal in the Software without restriction, 
including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, 
and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so,
subject to the following conditions:

The above copyright notice and this permission notice shall be included in all copies or substantial
portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED,
INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR
PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE
LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR
OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER
DEALINGS IN THE SOFTWARE.
```

## Component: commons-codec-1.17.1

Apache Commons Codec, `lib/commons-codec-1.17.1.jar`. License: Apache-2.0 (the Apache License 2.0). Its `META-INF/NOTICE.txt` follows verbatim (Apache-2.0 section 4(d)).

```text
Apache Commons Codec
Copyright 2002-2024 The Apache Software Foundation

This product includes software developed at
The Apache Software Foundation (https://www.apache.org/).

```

## Component: commons-compress-1.27.1

Apache Commons Compress, `lib/commons-compress-1.27.1.jar`. License: Apache-2.0 (the Apache License 2.0). Its `META-INF/NOTICE.txt` follows verbatim (Apache-2.0 section 4(d)).

```text
Apache Commons Compress
Copyright 2002-2024 The Apache Software Foundation

This product includes software developed at
The Apache Software Foundation (https://www.apache.org/).

```

## Component: commons-io-2.16.1

Apache Commons IO, `lib/commons-io-2.16.1.jar`. License: Apache-2.0 (the Apache License 2.0). Its `META-INF/NOTICE.txt` follows verbatim (Apache-2.0 section 4(d)).

```text
Apache Commons IO
Copyright 2002-2024 The Apache Software Foundation

This product includes software developed at
The Apache Software Foundation (https://www.apache.org/).

```

## Component: commons-lang3-3.16.0

Apache Commons Lang, `lib/commons-lang3-3.16.0.jar`. License: Apache-2.0 (the Apache License 2.0). Its `META-INF/NOTICE.txt` follows verbatim (Apache-2.0 section 4(d)).

```text
Apache Commons Lang
Copyright 2001-2024 The Apache Software Foundation

This product includes software developed at
The Apache Software Foundation (https://www.apache.org/).

```

## Component: zstd-jni-1.5.6-8

zstd-jni, `lib/zstd-jni-1.5.6-8.jar`. License: BSD-2-Clause (per the artifact POM). License text from upstream tag `v1.5.6-8` of https://github.com/luben/zstd-jni (the jar carries no license file).

```text
Zstd-jni: JNI bindings to Zstd Library

Copyright (c) 2015-present, Luben Karavelov/ All rights reserved.

BSD License

Redistribution and use in source and binary forms, with or without modification,
are permitted provided that the following conditions are met:

* Redistributions of source code must retain the above copyright notice, this
  list of conditions and the following disclaimer.

* Redistributions in binary form must reproduce the above copyright notice, this
  list of conditions and the following disclaimer in the documentation and/or
  other materials provided with the distribution.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR
ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
(INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON
ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

```

The jar also bundles prebuilt Zstandard (libzstd) native libraries. Zstandard is dual-licensed BSD / GPLv2; this distribution uses it under the BSD license, text from upstream tag `v1.5.6` of https://github.com/facebook/zstd `LICENSE`:

```text
BSD License

For Zstandard software

Copyright (c) Meta Platforms, Inc. and affiliates. All rights reserved.

Redistribution and use in source and binary forms, with or without modification,
are permitted provided that the following conditions are met:

 * Redistributions of source code must retain the above copyright notice, this
   list of conditions and the following disclaimer.

 * Redistributions in binary form must reproduce the above copyright notice,
   this list of conditions and the following disclaimer in the documentation
   and/or other materials provided with the distribution.

 * Neither the name Facebook, nor Meta, nor the names of its contributors may
   be used to endorse or promote products derived from this software without
   specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR
ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
(INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON
ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

```

## Component: libblst

blst, `lib-native/libblst.*`. Version 0.3.16 (upstream tag `v0.3.16` of https://github.com/supranational/blst, the same tree as `nixpkgs#blst` in `flake.lock`), built by `scripts/build-portable-natives.sh` from the source archive https://github.com/supranational/blst/archive/refs/tags/v0.3.16.tar.gz, sha256 `e04805b7d6ef9e1d89b7f511a5b86136c57b455d97924d7324da2305a864673f`. License: Apache-2.0 (the Apache License 2.0). The upstream source tree has no NOTICE file; its `LICENSE` is the unmodified Apache License 2.0 text found in `LICENSE` at the distribution root.

## Component: libsecp256k1

libsecp256k1, `lib-native/libsecp256k1.*`. Version 0.3.2 (upstream tag `v0.3.2`, commit `acf5c55ae6a94e5ca847e07def40427547876101`, https://github.com/bitcoin-core/secp256k1), pinned by the `iohkNix` `secp256k1` input in `flake.lock`, built by `scripts/build-portable-natives.sh` from the source archive https://github.com/bitcoin-core/secp256k1/archive/acf5c55ae6a94e5ca847e07def40427547876101.tar.gz, sha256 `e8b6e9ea5a6b8020025335a22940ddca60d565bd42163fc8390eefba3163d41c`. License: MIT. Upstream `COPYING`:

```text
Copyright (c) 2013 Pieter Wuille

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.

```

## Component: libsodium

libsodium, `lib-native/libsodium.*`. Version 1.0.18 (nix package `libsodium-vrf`). This is the VRF-capable fork of libsodium published by IOG, https://github.com/input-output-hk/libsodium, commit `dbb48cce5429cb6585c9034f002568964f1ce567` (pinned by the `iohkNix` `sodium` input in `flake.lock`), built by `scripts/build-portable-natives.sh` from the source archive https://github.com/input-output-hk/libsodium/archive/dbb48cce5429cb6585c9034f002568964f1ce567.tar.gz, sha256 `e4f29ae3c16037e484bb69e3fa22a5565c42adf497f8f88e61ff8d9486ab863e`; upstream project: https://github.com/jedisct1/libsodium. License: ISC. `LICENSE` from that source tree:

```text
/*
 * ISC License
 *
 * Copyright (c) 2013-2019
 * Frank Denis <j at pureftpd dot org>
 *
 * Permission to use, copy, modify, and/or distribute this software for any
 * purpose with or without fee is hereby granted, provided that the above
 * copyright notice and this permission notice appear in all copies.
 *
 * THE SOFTWARE IS PROVIDED "AS IS" AND THE AUTHOR DISCLAIMS ALL WARRANTIES
 * WITH REGARD TO THIS SOFTWARE INCLUDING ALL IMPLIED WARRANTIES OF
 * MERCHANTABILITY AND FITNESS. IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR
 * ANY SPECIAL, DIRECT, INDIRECT, OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES
 * WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS, WHETHER IN AN
 * ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION, ARISING OUT OF
 * OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THIS SOFTWARE.
 */

```
