"""Certificado TLS del PC y verificación de las firmas del móvil."""

import base64
import binascii
import datetime
import hashlib
import os
import secrets
from pathlib import Path

from cryptography import x509
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID


def ensure_tls_identity(state_dir: Path, common_name: str) -> tuple[Path, Path, str]:
    """Crea (una vez) la clave y el certificado autofirmado. Devuelve rutas y huella SHA-256."""
    key_path = state_dir / "tls.key"
    cert_path = state_dir / "tls.crt"
    if not (key_path.exists() and cert_path.exists()):
        key = ec.generate_private_key(ec.SECP256R1())
        name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, common_name[:64])])
        now = datetime.datetime.now(datetime.timezone.utc)
        cert = (
            x509.CertificateBuilder()
            .subject_name(name)
            .issuer_name(name)
            .public_key(key.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(now - datetime.timedelta(days=1))
            .not_valid_after(now + datetime.timedelta(days=365 * 30))
            .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
            .sign(key, hashes.SHA256())
        )
        old = os.umask(0o077)
        try:
            key_path.write_bytes(key.private_bytes(
                serialization.Encoding.PEM,
                serialization.PrivateFormat.PKCS8,
                serialization.NoEncryption(),
            ))
            cert_path.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
        finally:
            os.umask(old)
    cert = x509.load_pem_x509_certificate(cert_path.read_bytes())
    fingerprint = hashlib.sha256(cert.public_bytes(serialization.Encoding.DER)).hexdigest()
    return cert_path, key_path, fingerprint


def b64decode(value: str) -> bytes:
    if not isinstance(value, str):
        raise ValueError("no es texto")
    value = value.strip()
    value += "=" * (-len(value) % 4)
    try:
        return base64.b64decode(value, validate=True)
    except binascii.Error:
        return base64.urlsafe_b64decode(value)


def load_public_key(spki_b64: str) -> ec.EllipticCurvePublicKey:
    key = serialization.load_der_public_key(b64decode(spki_b64))
    if not isinstance(key, ec.EllipticCurvePublicKey) or not isinstance(key.curve, ec.SECP256R1):
        raise ValueError("solo se aceptan claves EC P-256")
    return key


def verify(spki_b64: str, message: bytes, signature_b64: str) -> bool:
    try:
        key = load_public_key(spki_b64)
        key.verify(b64decode(signature_b64), message, ec.ECDSA(hashes.SHA256()))
        return True
    except (InvalidSignature, ValueError, TypeError):
        return False


def nonce() -> str:
    return base64.b64encode(secrets.token_bytes(32)).decode()


def auth_message(server_id: str, device_id: str, nonce_b64: str) -> bytes:
    return f"sysbridge-auth-v1\n{server_id}\n{device_id}\n{nonce_b64}".encode()


def unlock_message(server_id: str, device_id: str, request_id: str, nonce_b64: str, user: str) -> bytes:
    return f"sysbridge-unlock-v1\n{server_id}\n{device_id}\n{request_id}\n{nonce_b64}\n{user}".encode()
