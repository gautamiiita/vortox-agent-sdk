"""Keeps a tool that takes an address from the chat away from internal systems.

Python loads this file by itself at start-up when its folder is on PYTHONPATH (see AddressGuard).
It checks the address each connection really goes to, so a redirect or a DNS name that changes
between the check and the call is refused as well.
"""
import ipaddress
import os
import socket
import sys


def _installs_packages():
    # pip and venv may use a package mirror inside the network; the chat has no say in that address.
    args = list(getattr(sys, "orig_argv", []))[1:]
    if not args:
        return False
    if args[0] == "-m":
        return len(args) > 1 and args[1] in ("pip", "venv", "ensurepip")
    return os.path.basename(args[0]).startswith(("pip", "__pip-runner__"))


def _install(allowed_raw):
    names, suffixes, networks = set(), [], []
    for entry in (e.strip().lower().rstrip(".") for e in allowed_raw.split(",")):
        if not entry:
            continue
        try:
            networks.append(ipaddress.ip_network(entry, strict=False))
        except ValueError:
            if entry.startswith("*."):
                suffixes.append(entry[1:])
            else:
                names.add(entry)
    resolved = set()  # addresses that an allowed name pointed to
    nat64 = ipaddress.ip_network("64:ff9b::/96")
    real_getaddrinfo = socket.getaddrinfo
    real_connect, real_connect_ex = socket.socket.connect, socket.socket.connect_ex

    def text(host):
        return host.decode("ascii", "replace") if isinstance(host, (bytes, bytearray)) else str(host)

    def name_allowed(host):
        host = text(host).lower().rstrip(".")
        return host in names or any(host.endswith(s) for s in suffixes)

    def plain(address):
        ip = ipaddress.ip_address(address.split("%")[0])
        if ip.version == 6:
            if ip.ipv4_mapped:
                return ip.ipv4_mapped
            if ip in nat64:
                return ipaddress.ip_address(int(ip) & 0xFFFFFFFF)
        return ip

    def check(address, shown):
        ip = plain(address)
        if ip in resolved or any(ip in n for n in networks):
            return
        tunnel = ip.version == 6 and (ip.sixtofour or ip.teredo)
        if not ip.is_global or ip.is_multicast or tunnel:
            raise PermissionError(
                "'%s' is an internal address, and tools may not call internal systems. "
                "An administrator can allow it with SIDECAR_TOOLS_ALLOWED_HOSTS." % shown)

    def getaddrinfo(host, *args, **kwargs):
        found = real_getaddrinfo(host, *args, **kwargs)
        if host is None:
            return found
        inet = [f for f in found if f[0] in (socket.AF_INET, socket.AF_INET6)]
        if name_allowed(host):
            resolved.update(plain(f[4][0]) for f in inet)
        else:
            for f in inet:
                check(f[4][0], text(host))
        return found

    def target(sock, address):
        if sock.family not in (socket.AF_INET, socket.AF_INET6):
            return address
        host = text(address[0])
        try:
            ipaddress.ip_address(host.split("%")[0])
        except ValueError:
            # A name: resolve it once, here, and connect to exactly what was checked.
            found = getaddrinfo(host, address[1], sock.family, sock.type)
            return found[0][4]
        check(host, host)
        return address

    def connect(self, address):
        return real_connect(self, target(self, address))

    def connect_ex(self, address):
        return real_connect_ex(self, target(self, address))

    socket.getaddrinfo = getaddrinfo
    socket.socket.connect = connect
    socket.socket.connect_ex = connect_ex


if "VORTOX_ALLOWED_HOSTS" in os.environ:
    if _installs_packages():
        os.environ.pop("VORTOX_ALLOWED_HOSTS")
    else:
        _install(os.environ["VORTOX_ALLOWED_HOSTS"])
