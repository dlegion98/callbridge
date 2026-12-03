"""Settings, TLS certificate, access token and the pairing code shown to the Android app."""
from __future__ import annotations

import base64
import datetime as dt
import hashlib
import json
import os
import secrets
import socket
import ssl
import subprocess
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID

DATA = Path(os.environ.get("CALLBRIDGE_DATA", "/data"))
PORT = int(os.environ.get("CALLBRIDGE_PORT", "8765"))
RUN_DIR = Path(os.environ.get("CALLBRIDGE_RUN", "/run/callbridge"))
PAIR_FLAG = RUN_DIR / "pair-until"

CERT = DATA / "cert.pem"
KEY = DATA / "key.pem"
TOKEN = DATA / "token"


def ensure_identity() -> None:
    DATA.mkdir(parents=True, exist_ok=True)
    if not TOKEN.exists():
        TOKEN.write_text(secrets.token_urlsafe(32))
        TOKEN.chmod(0o600)
    if CERT.exists() and KEY.exists():
        return
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "callbridge")])
    now = dt.datetime.now(dt.timezone.utc)
    cert = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - dt.timedelta(days=1))
        .not_valid_after(now + dt.timedelta(days=365 * 20))
        .add_extension(x509.SubjectAlternativeName([x509.DNSName("callbridge")]), critical=False)
        .sign(key, hashes.SHA256())
    )
    KEY.write_bytes(
        key.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
    )
    KEY.chmod(0o600)
    CERT.write_bytes(cert.public_bytes(serialization.Encoding.PEM))


def token() -> str:
    return TOKEN.read_text().strip()


def fingerprint() -> str:
    cert = x509.load_pem_x509_certificate(CERT.read_bytes())
    return hashlib.sha256(cert.public_bytes(serialization.Encoding.DER)).hexdigest()


def ssl_context() -> ssl.SSLContext:
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(CERT, KEY)
    return ctx


def _lan_ip() -> str | None:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("192.0.2.1", 9))  # no packet is sent
            return s.getsockname()[0]
    except OSError:
        return None


def _tailscale_ips() -> list[str]:
    try:
        out = subprocess.run(["ip", "-4", "-o", "addr"], capture_output=True, text=True).stdout
    except OSError:
        return []
    ips = []
    for line in out.splitlines():
        parts = line.split()
        if "inet" in parts:
            ip = parts[parts.index("inet") + 1].split("/")[0]
            a, b = (int(x) for x in ip.split(".")[:2])
            if a == 100 and 64 <= b <= 127:  # Tailscale's CGNAT range
                ips.append(ip)
    return ips


def hosts() -> list[str]:
    env = os.environ.get("CALLBRIDGE_HOSTS", "").strip()
    if env:
        return [h.strip() for h in env.split(",") if h.strip()]
    found = []
    lan = _lan_ip()
    if lan:
        found.append(lan)
    for ip in _tailscale_ips():
        if ip not in found:
            found.append(ip)
    return found


def pairing_code() -> str:
    payload = {"v": 1, "hosts": hosts(), "port": PORT, "token": token(), "fp": fingerprint()}
    raw = json.dumps(payload, separators=(",", ":")).encode()
    return "callbridge:" + base64.urlsafe_b64encode(raw).decode().rstrip("=")


def print_pairing() -> None:
    code = pairing_code()
    print("\n=== CallBridge pairing code (paste into the app on your Fold) ===")
    print(code)
    try:
        import qrcode

        qr = qrcode.QRCode(border=1)
        qr.add_data(code)
        qr.print_ascii(invert=True)
    except Exception:
        pass
    print("Hosts in code:", ", ".join(hosts()) or "none found - set CALLBRIDGE_HOSTS")
    print("================================================================\n", flush=True)
