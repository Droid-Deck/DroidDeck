#!/usr/bin/env python3
"""Keep one Android device reachable over wireless ADB without guessing the address.

Wireless debugging hands out a random port, mDNS on this network is unreliable, and the
router sometimes drops host-to-device ARP frames while device-to-host still works, so a
previously good `ip:port` can stop answering for reasons the device never reports.

This finds the device again in that order and prints the serial to use:

  1. an already connected transport (nothing to do)
  2. the port `adb tcpip` pinned (5555) on the address it had last time, remembered on disk
  3. port 5555 on every host that answers on our own subnet
  4. the mDNS TLS service name, when discovery does work
  5. a scan of the wireless-debugging range on every live host (slow, last resort)

Every attempt retries, because a dropped ARP frame looks exactly like an offline device.
"""

from __future__ import annotations

import argparse
import asyncio
import ipaddress
import json
import os
import re
import socket
import struct
import subprocess
import sys
import time
from pathlib import Path

PINNED_PORT = 5555
DEBUG_PORT_RANGE = range(30000, 50000)
STATE = Path(__file__).with_name(".adb_wireless.json")
SCAN_TRIES = 3


WINDOWS_ADB = "/mnt/c/Users/minec/AppData/Local/Android/Sdk/platform-tools/adb.exe"


def adb_exe() -> str:
    """The server that owns the authorized transports.

    The WSL build here is older than the one on Windows, and the two run separate servers,
    so the device shows up on only one of them. Prefer the Windows binary from inside WSL,
    which is also what droiddeckctl is driven with.
    """
    chosen = os.environ.get("ADB")
    if chosen:
        return chosen
    if os.path.exists(WINDOWS_ADB):
        return WINDOWS_ADB
    return "adb"


def adb(*args: str, timeout: int = 30) -> subprocess.CompletedProcess[str]:
    return subprocess.run([adb_exe(), *args], capture_output=True, text=True, timeout=timeout)


def connected_serials() -> list[str]:
    """Serials adb already reports as authorized devices, best transport first."""
    result = adb("devices")
    serials = []
    for line in result.stdout.splitlines()[1:]:
        match = re.match(r"^(.+?)\s+device$", line.strip())
        if match:
            serials.append(match.group(1))
    return serials


def connect(address: str, tries: int = 4, delay: float = 2.0) -> bool:
    """`adb connect` until the transport is authorized.

    A phone that is up but briefly unreachable (sleeping radio, dropped ARP) comes back on
    its own, so a single timeout is not a verdict.
    """
    for attempt in range(tries):
        adb("disconnect", address)
        result = adb("connect", address, timeout=20)
        text = (result.stdout + result.stderr).strip()
        if "connected to" in text:
            if wait_authorized(address):
                return True
        if attempt + 1 < tries:
            time.sleep(delay)
    return False


def wait_authorized(serial: str, timeout: float = 6.0) -> bool:
    deadline = time.time() + timeout
    while time.time() < deadline:
        result = adb("-s", serial, "get-state")
        if result.returncode == 0 and result.stdout.strip() == "device":
            return True
        time.sleep(0.5)
    return False


def local_networks() -> list[ipaddress.IPv4Network]:
    """The /24s the *adb server's* host sits on.

    This script runs inside WSL but drives the Windows adb server, because that is the one
    holding the authorized transports. WSL's own adapters are docker bridges and a /32, so
    reading them here would sweep the wrong subnet entirely and miss the phone; ask Windows.
    """
    addresses: list[str] = []
    try:
        out = subprocess.run(
            [
                "powershell.exe",
                "-NoProfile",
                "-Command",
                "Get-NetIPAddress -AddressFamily IPv4 | ForEach-Object "
                "{ \"$($_.IPAddress)/$($_.PrefixLength)\" }",
            ],
            capture_output=True,
            text=True,
            timeout=25,
        ).stdout
        addresses = re.findall(r"\d+\.\d+\.\d+\.\d+/\d+", out)
    except (OSError, subprocess.TimeoutExpired):
        addresses = []

    if not addresses:
        try:
            out = subprocess.run(["ip", "-4", "-o", "addr", "show"], capture_output=True, text=True).stdout
            addresses = re.findall(r"inet (\d+\.\d+\.\d+\.\d+/\d+)", out)
        except OSError:
            addresses = []

    nets: dict[str, ipaddress.IPv4Network] = {}
    for entry in addresses:
        try:
            interface = ipaddress.ip_interface(entry)
        except ValueError:
            continue
        if interface.ip.is_loopback or interface.ip.is_link_local:
            continue
        # Sweep the /24 the address lives in. A wider prefix (docker's /16, a /20) would mean
        # thousands of sockets to answer one question, and adb only ever listens next to us.
        net = ipaddress.ip_interface(f"{interface.ip}/24").network
        nets[str(net)] = net
    return list(nets.values())


def default_gateway() -> str | None:
    try:
        out = subprocess.run(["ip", "route", "show", "default"], capture_output=True, text=True).stdout
    except OSError:
        return None
    match = re.search(r"default via (\d+\.\d+\.\d+\.\d+)", out)
    return match[1] if match else None


async def _open(ip: str, port: int, timeout: float) -> bool:
    try:
        _, writer = await asyncio.wait_for(asyncio.open_connection(ip, port), timeout)
        writer.close()
        return True
    except (OSError, asyncio.TimeoutError):
        return False


async def _sweep(hosts: list[str], ports: range, timeout: float, concurrency: int = 900) -> list[str]:
    sem = asyncio.Semaphore(concurrency)
    hits: list[str] = []

    async def one(ip: str, port: int) -> None:
        async with sem:
            if await _open(ip, port, timeout):
                hits.append(f"{ip}:{port}")

    tasks = [asyncio.create_task(one(ip, port)) for ip in hosts for port in ports]
    for start in range(0, len(tasks), 20000):
        await asyncio.gather(*tasks[start : start + 20000])
    return sorted(hits)


def live_hosts(nets: list[ipaddress.IPv4Network], timeout: float = 0.7) -> list[str]:
    """Hosts answering ICMP, probed in parallel.

    Hosts that filter ping are simply absent here; the callers treat a miss as "not found
    yet" rather than "offline", because a sleeping radio looks identical.
    """
    targets = [str(host) for net in nets for host in net.hosts()]
    if not targets:
        return []
    wait = max(1, int(round(timeout)))
    processes = [
        (
            address,
            subprocess.Popen(
                ["ping", "-c", "1", "-W", str(wait), address],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            ),
        )
        for address in targets
    ]
    answer = []
    for address, process in processes:
        try:
            if process.wait(timeout=timeout + 2.0) == 0:
                answer.append(address)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()
    return answer


def mdns_services(timeout: float = 3.0) -> list[str]:
    """Ask mDNS for adb TLS services, returning both service names and resolved addresses."""
    query = b""
    for label in "_adb-tls-connect._tcp.local".split("."):
        query += bytes([len(label)]) + label.encode()
    query += b"\x00" + struct.pack(">HH", 12, 1)
    packet = struct.pack(">HHHHHH", 0, 0, 1, 0, 0, 0) + query
    found: list[str] = []
    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.settimeout(timeout)
        sock.sendto(packet, ("224.0.0.251", 5353))
        deadline = time.time() + timeout
        while time.time() < deadline:
            try:
                data, addr = sock.recvfrom(9000)
            except socket.timeout:
                break
            text = re.findall(rb"[\x20-\x7e]{6,}", data)
            for run in text:
                name = run.decode()
                if "_adb-tls-connect._tcp" in name:
                    found.append(name)
    except OSError:
        pass
    finally:
        try:
            sock.close()
        except (OSError, NameError):
            pass
    return sorted(set(found))


def remember(serial: str) -> None:
    try:
        STATE.write_text(json.dumps({"serial": serial, "saved": int(time.time())}, indent=2) + "\n")
    except OSError:
        pass


def recalled() -> str | None:
    try:
        return str(json.loads(STATE.read_text())["serial"])
    except (OSError, ValueError, KeyError):
        return None


def ip_of(serial: str) -> str | None:
    match = re.match(r"^(\d+\.\d+\.\d+\.\d+):(\d+)$", serial)
    return match[1] if match else None


def run(verbose: bool = True) -> str | None:
    def say(message: str) -> None:
        if verbose:
            print(f"adb-wireless: {message}", file=sys.stderr)

    existing = connected_serials()
    if existing:
        serial = min(existing, key=lambda s: (0 if "_adb-tls" in s else 1 if ":" in s else 2, s))
        say(f"already connected: {serial}")
        remember(serial)
        return serial

    nets = local_networks()
    previous = recalled()
    remembered_ip = ip_of(previous or "")
    candidates: list[str] = []

    # 2. the pinned port on the address that worked last time
    if remembered_ip:
        candidates.append(f"{remembered_ip}:{PINNED_PORT}")

    say(f"scanning {', '.join(str(n) for n in nets) or 'no local network'}")
    hosts = live_hosts(nets)

    for candidate in dict.fromkeys(candidates):
        if connect(candidate, tries=2, delay=1.0):
            say(f"connected on the remembered address {candidate}")
            remember(candidate)
            return candidate

    # 3. pinned port everywhere that answers
    say(f"trying port {PINNED_PORT} on {len(hosts)} host(s)")
    hits = asyncio.run(_sweep(hosts, range(PINNED_PORT, PINNED_PORT + 1), 0.8))
    for hit in hits:
        if connect(hit, tries=2, delay=1.0):
            say(f"connected on {hit}")
            remember(hit)
            return hit

    # 4. mDNS, when the network lets the query through
    for name in mdns_services():
        if connect(name, tries=1):
            say(f"connected via mDNS {name}")
            remember(name)
            return name

    # 5. the wireless-debugging range, one host at a time. A reboot hands out a new port, so
    # the remembered address is tried alone first: same answer, a tenth of the sockets.
    for sole in [remembered_ip] if remembered_ip in hosts else []:
        say(f"scanning {len(DEBUG_PORT_RANGE)} ports on the remembered host {sole}")
        for hit in asyncio.run(_sweep([sole], DEBUG_PORT_RANGE, 0.9)):
            if connect(hit, tries=2, delay=1.0):
                say(f"connected on {hit}")
                remember(hit)
                return hit

    # 6. every live host, last resort
    gateway = default_gateway()
    if gateway:
        hosts = sorted(set(hosts) | {gateway})
    say(f"scanning {len(DEBUG_PORT_RANGE)} ports on {len(hosts)} host(s); this takes a minute")
    for attempt in range(SCAN_TRIES):
        hits = asyncio.run(_sweep(hosts, DEBUG_PORT_RANGE, 0.9))
        for hit in hits:
            if connect(hit, tries=2, delay=1.0):
                say(f"connected on {hit}")
                remember(hit)
                return hit
        if hits:
            # Ports answered but the handshake did not: the radio is probably asleep, and
            # waking it needs a moment rather than another sweep.
            time.sleep(5)
        else:
            say(f"no wireless-debugging port answered (attempt {attempt + 1} of {SCAN_TRIES})")
            time.sleep(3)

    say("device not found; connect USB and run `adb tcpip 5555`")
    return None


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--quiet", action="store_true", help="print only the serial")
    parser.add_argument("--forget", action="store_true", help="drop the remembered address")
    args = parser.parse_args()

    if args.forget:
        try:
            STATE.unlink()
        except OSError:
            pass

    serial = run(verbose=not args.quiet)
    if serial is None:
        return 2
    print(serial)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
