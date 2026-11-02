#!/usr/bin/env python3
# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
"""Run a Python script with every network entry point blocked, and fail if it tried to connect.

    offline_run.py <attempts-log> <script.py> [args...]

Used by preview.sh to run the suite's `scripts/build.py --preview`, which would otherwise download
the reports of any node that lacks a local preview file. Blocks urllib.request.urlopen,
socket.create_connection, socket.getaddrinfo and socket.socket.connect/connect_ex. Every attempt
is appended to <attempts-log> BEFORE it is refused, because build.py catches exceptions per node
and would otherwise swallow it; the exit status is 1 when the log is non-empty.
"""
import os
import runpy
import socket
import sys
import urllib.request


def main():
    if len(sys.argv) < 3:
        sys.exit("usage: offline_run.py <attempts-log> <script.py> [args...]")
    log, script = sys.argv[1], sys.argv[2]

    def blocked(what):
        def refuse(*args, **kwargs):
            # socket.connect/connect_ex are methods: args[0] is the socket, args[1] the address.
            skip = 1 if what.startswith("socket.connect") and len(args) > 1 else 0
            shown = args[skip] if len(args) > skip else kwargs
            with open(log, "a") as f:
                f.write("%s %r\n" % (what, getattr(shown, "full_url", shown)))
            raise OSError("network access blocked by offline_run.py: %s" % what)
        return refuse

    urllib.request.urlopen = blocked("urllib.request.urlopen")
    socket.create_connection = blocked("socket.create_connection")
    socket.getaddrinfo = blocked("socket.getaddrinfo")
    socket.socket.connect = blocked("socket.connect")
    socket.socket.connect_ex = blocked("socket.connect_ex")

    sys.argv = [script] + sys.argv[3:]
    sys.path.insert(0, os.path.dirname(os.path.abspath(script)))
    status = 0
    try:
        runpy.run_path(script, run_name="__main__")
    except SystemExit as e:
        status = e.code if isinstance(e.code, int) else (0 if e.code is None else 1)
        if not isinstance(e.code, (int, type(None))):
            print(e.code, file=sys.stderr)
    try:
        with open(log) as f:
            attempts = f.read().strip()
    except FileNotFoundError:
        attempts = ""
    if attempts:
        print("offline_run: the script tried to use the network:\n" + attempts, file=sys.stderr)
        return 1
    return status


if __name__ == "__main__":
    sys.exit(main())
