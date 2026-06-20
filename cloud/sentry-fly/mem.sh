#!/bin/sh
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# Peak (VmHWM) + current (VmRSS) RSS of the sentry JVM, in kB (÷1024 = MB). On a fly machine PID 1 is
# fly's init, NOT the JVM, so find the java process and read its /proc/<pid>/status.
for d in /proc/[0-9]*; do
  if [ "$(cat "$d/comm" 2>/dev/null)" = "java" ]; then
    echo "java pid=$(basename "$d")"
    grep -E 'VmHWM|VmRSS' "$d/status"
    exit 0
  fi
done
echo "no java process found (is the sentry running?)"
exit 1
