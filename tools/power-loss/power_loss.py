"""PowerLossTest: power cuts on a rooted emulator while the session log writes (log-as-source-detail.md 10.1).

A process death keeps the kernel's page cache and a power cut does not, so the store's fsyncs need a test of their own.
For each run this script starts the instrumented workload (PowerLossTest#workload in agent-runtime-android's
androidTest), reads from logcat the seq each thread reports after each flush that returns, and after a random delay
resets the guest with `echo b > /proc/sysrq-trigger`, which loses whatever the guest had not synced. After the boot it
runs PowerLossTest#verify, which checks that every log loads open, its seqs run from 0 without a gap and the highest seq
seen flushed for each thread is there.

It needs a rooted image (a google_apis emulator image: `adb root` works) and the test APK installed:

    ./gradlew :agent-runtime-android:assembleDebugAndroidTest
    adb -s emulator-5554 install -r -t agent-runtime-android/build/outputs/apk/androidTest/debug/agent-runtime-android-debug-androidTest.apk
    python3 tools/power-loss/power_loss.py --serial emulator-5554 --runs 20

It always names the device with -s and refuses to run without --serial. An emulator's virtual disk writes to the host's
files, so this exercises the guest's own syncs (the kernel, f2fs or ext4, SQLite); the tablet's flash cache is M10's.
"""

from __future__ import annotations

import argparse
import random
import re
import subprocess
import sys
import threading
import time

PACKAGE = "cc.noharry.agent.runtime.android.test"
RUNNER = f"{PACKAGE}/androidx.test.runner.AndroidJUnitRunner"
TEST = "cc.noharry.agent.runtime.log.PowerLossTest"
FLUSHED = re.compile(r"flushed (\w+) (\d+)")


def adb(serial: str, *args: str, timeout: float = 120) -> subprocess.CompletedProcess:
    return subprocess.run(["adb", "-s", serial, *args], capture_output=True, text=True, timeout=timeout)


def wait_for_boot(serial: str, timeout: float = 300) -> None:
    deadline = time.time() + timeout
    while time.time() < deadline:
        result = adb(serial, "shell", "getprop", "sys.boot_completed", timeout=30)
        if result.stdout.strip() == "1":
            return
        time.sleep(2)
    raise RuntimeError(f"{serial} did not boot in {timeout} s")


def uptime(serial: str) -> float:
    return float(adb(serial, "shell", "cat", "/proc/uptime").stdout.split()[0])


def root(serial: str) -> None:
    adb(serial, "root")
    adb(serial, "wait-for-device", timeout=120)
    whoami = adb(serial, "shell", "id", "-u").stdout.strip()
    if whoami != "0":
        raise RuntimeError(f"{serial} is not rooted (uid {whoami}): use a google_apis image")


def follow_flushes(serial: str, seen: dict[str, int], stop: threading.Event) -> subprocess.Popen:
    """Reads the workload's reports from logcat into `seen` until the device goes away."""
    adb(serial, "logcat", "-c")
    process = subprocess.Popen(["adb", "-s", serial, "logcat", "-v", "brief", "PowerLoss:I", "*:S"],
                               stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)

    def read() -> None:
        for line in process.stdout:
            match = FLUSHED.search(line)
            if match:
                name, seq = match.group(1), int(match.group(2))
                seen[name] = max(seen.get(name, -1), seq)
            if stop.is_set():
                break

    threading.Thread(target=read, daemon=True).start()
    return process


def instrument(serial: str, method: str, extra: list[str], timeout: float) -> subprocess.Popen:
    command = ["adb", "-s", serial, "shell", "am", "instrument", "-w", "-e", "class", f"{TEST}#{method}", *extra, RUNNER]
    return subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)


def one_run(serial: str, run: int, delay: float) -> tuple[bool, str]:
    name = f"power-loss-{run}"
    seen: dict[str, int] = {}
    stop = threading.Event()
    logcat = follow_flushes(serial, seen, stop)
    workload = instrument(serial, "workload", ["-e", "powerLoss", "workload", "-e", "root", name], timeout=600)
    deadline = time.time() + 120
    while not seen and time.time() < deadline and workload.poll() is None:
        time.sleep(0.05)
    if not seen:
        workload.kill()
        logcat.kill()
        return False, f"the workload never flushed: {workload.stdout.read() if workload.stdout else ''}"
    time.sleep(delay)
    reported = dict(seen)
    before = uptime(serial)
    adb(serial, "shell", "echo b > /proc/sysrq-trigger", timeout=30)
    stop.set()
    workload.kill()
    logcat.kill()
    time.sleep(5)
    adb(serial, "wait-for-device", timeout=300)
    wait_for_boot(serial)
    root(serial)
    if uptime(serial) >= before:
        return False, "the device did not reset"
    arg = ",".join(f"{k}:{v}" for k, v in sorted(reported.items()))
    verify = instrument(serial, "verify", ["-e", "powerLoss", "verify", "-e", "root", name, "-e", "reported", arg], timeout=600)
    output = verify.communicate(timeout=600)[0]
    ok = "OK (1 test)" in output
    return ok, f"reported {arg} after {delay:.2f} s; verify: {output.strip().splitlines()[-1] if output.strip() else '(none)'}" + \
        ("" if ok else "\n" + output)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--serial", required=True, help="the emulator to cut, e.g. emulator-5554")
    parser.add_argument("--runs", type=int, default=20)
    parser.add_argument("--seed", type=int, default=None)
    parser.add_argument("--min-delay", type=float, default=0.2)
    parser.add_argument("--max-delay", type=float, default=4.0)
    args = parser.parse_args()
    seed = args.seed if args.seed is not None else int(time.time())
    rng = random.Random(seed)
    print(f"seed {seed}")
    root(args.serial)
    failures = 0
    for run in range(args.runs):
        ok, detail = one_run(args.serial, run, rng.uniform(args.min_delay, args.max_delay))
        failures += 0 if ok else 1
        print(f"run {run}: {'ok' if ok else 'FAILED'}: {detail}", flush=True)
    print(f"{args.runs - failures} of {args.runs} runs passed (seed {seed})")
    return 0 if failures == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
