#!/usr/bin/env python3
"""PiPilot PTY bridge (stdlib only; Python 3 ships with Raspberry Pi OS).

fd 0  : raw input bytes for the terminal
fd 1  : raw output bytes from the terminal
fd 3  : control channel, newline-delimited "resize <cols> <rows>"
argv  : the shell to run, e.g. /bin/bash -l

Runs the shell as the invoking (unprivileged) user; it never elevates privileges.
"""
import fcntl
import os
import pty
import select
import signal
import struct
import sys
import termios


def set_size(fd, cols, rows):
    fcntl.ioctl(fd, termios.TIOCSWINSZ, struct.pack("HHHH", rows, cols, 0, 0))


def main():
    argv = sys.argv[1:] or ["/bin/bash", "-l"]
    cols = int(os.environ.get("PIPILOT_COLS", "80"))
    rows = int(os.environ.get("PIPILOT_ROWS", "24"))
    pid, master = pty.fork()
    if pid == 0:
        os.environ["TERM"] = "xterm-256color"
        os.execvp(argv[0], argv)
    set_size(master, cols, rows)
    ctl = 3
    ctl_buf = b""
    fds = [0, master, ctl]
    try:
        while True:
            r, _, _ = select.select(fds, [], [], 1.0)
            if master in r:
                try:
                    data = os.read(master, 65536)
                except OSError:
                    break
                if not data:
                    break
                os.write(1, data)
            if 0 in r:
                data = os.read(0, 65536)
                if not data:
                    break
                os.write(master, data)
            if ctl in r:
                chunk = os.read(ctl, 1024)
                if not chunk:
                    fds.remove(ctl)
                    continue
                ctl_buf += chunk
                while b"\n" in ctl_buf:
                    line, ctl_buf = ctl_buf.split(b"\n", 1)
                    parts = line.decode("ascii", "ignore").split()
                    if len(parts) == 3 and parts[0] == "resize":
                        c, rw = int(parts[1]), int(parts[2])
                        if 10 <= c <= 500 and 5 <= rw <= 300:
                            set_size(master, c, rw)
                            os.kill(pid, signal.SIGWINCH)
            # Exit when the shell exits.
            done, _ = os.waitpid(pid, os.WNOHANG)
            if done:
                break
    finally:
        try:
            os.kill(pid, signal.SIGHUP)
        except ProcessLookupError:
            pass


if __name__ == "__main__":
    main()
