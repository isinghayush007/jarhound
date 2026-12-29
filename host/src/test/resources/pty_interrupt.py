import fcntl
import os
import pty
import select
import signal
import struct
import sys
import termios
import time


def fail(message, output):
    sys.stderr.write(message + "\n" + bytes(output).decode("utf-8", "replace")[-4000:] + "\n")
    sys.exit(1)


def main():
    scenario, marker, pid_file = sys.argv[1], sys.argv[2], sys.argv[3]
    command = sys.argv[4:]
    pid, master = pty.fork()
    if pid == 0:
        os.execvp(command[0], command)
    fcntl.ioctl(master, termios.TIOCSWINSZ, struct.pack("HHHH", 24, 80, 0, 0))
    output = bytearray()

    def read_until(text, timeout, start=0):
        deadline = time.time() + timeout
        while time.time() < deadline:
            if text in bytes(output[start:]):
                return True
            readable, _, _ = select.select([master], [], [], 0.05)
            if readable:
                try:
                    chunk = os.read(master, 4096)
                except OSError:
                    break
                if not chunk:
                    break
                output.extend(chunk)
        return text in bytes(output[start:])

    def send(data):
        os.write(master, data)

    def marker_seen():
        if not os.path.exists(marker):
            return False
        text = open(marker, errors="ignore").read()
        return bool(text.strip()) if scenario == "llm" else "start a" in text

    try:
        if not read_until(b"> ", 30):
            fail("no prompt at startup", output)
        if scenario in ("approval", "approval_ctrl_c", "form", "form_ctrl_c"):
            send(b"Fill\n" if scenario in ("form", "form_ctrl_c") else b"Act\n")
            if scenario in ("form", "form_ctrl_c"):
                if not read_until(b"workspace: Name (required)", 15):
                    fail("form did not appear", output)
                before_answer = len(output)
                send(b"\x03" if scenario == "form_ctrl_c" else b"abc\r\r1\ry\r")
            else:
                if not read_until(b"Allow this? [y/N]", 15):
                    fail("approval did not appear", output)
                before_answer = len(output)
                send(b"\x03" if scenario == "approval_ctrl_c" else b"n\r")
            if not read_until(b"Second answer.", 15, before_answer):
                fail("question did not continue after the answer", output)
            send(b"exit\n")
            deadline = time.time() + 15
            while True:
                wpid, status = os.waitpid(pid, os.WNOHANG)
                if wpid == pid:
                    code = os.waitstatus_to_exitcode(status)
                    break
                if time.time() > deadline:
                    os.kill(pid, signal.SIGKILL)
                    fail("host did not exit", output)
                time.sleep(0.05)
            if code != 0:
                fail("host exited with %d" % code, output)
            print("PTY-OK")
            return
        send(b"First?\n" if scenario == "llm" else b"Run slow\n")
        deadline = time.time() + 15
        while not marker_seen():
            if time.time() > deadline:
                fail("marker did not appear", output)
            time.sleep(0.05)
        before_interrupt = len(output)
        send(b"\x03")
        if not read_until(b"> ", 15, before_interrupt):
            fail("no prompt after Ctrl-C", output)
        deadline = time.time() + 5
        while not os.path.exists(pid_file) or not open(pid_file).read().strip():
            if time.time() > deadline:
                fail("no server pid", output)
            time.sleep(0.05)
        server_pid = int(open(pid_file).read().strip())
        try:
            os.kill(server_pid, 0)
        except ProcessLookupError:
            fail("server process %d died on Ctrl-C" % server_pid, output)
        before_second = len(output)
        send(b"Second?\n")
        if not read_until(b"Second answer.", 15, before_second):
            fail("next question did not answer", output)
        send(b"exit\n")
        deadline = time.time() + 15
        while True:
            wpid, status = os.waitpid(pid, os.WNOHANG)
            if wpid == pid:
                code = os.waitstatus_to_exitcode(status)
                break
            if time.time() > deadline:
                os.kill(pid, signal.SIGKILL)
                fail("host did not exit", output)
            time.sleep(0.05)
        if code != 0:
            fail("host exited with %d" % code, output)
        print("PTY-OK")
    finally:
        try:
            os.kill(pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        os.close(master)


if __name__ == "__main__":
    main()
