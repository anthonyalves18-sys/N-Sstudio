"""Reproduce the exact same Android signing certificate from a backed-up RSA key."""
import datetime
import hashlib
import pathlib
import sys

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa

root = pathlib.Path(sys.argv[1])
key = serialization.load_der_private_key((root / "key.der").read_bytes(), password=None)
if not isinstance(key, rsa.RSAPrivateKey) or key.key_size < 3072:
    raise ValueError("Expected a Studio RSA key")
# Never change these fields for existing installations. PKCS#1 v1.5 is deterministic.
name = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "NoS Studio")])
cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
        .public_key(key.public_key()).serial_number(1)
        .not_valid_before(datetime.datetime(2025, 1, 1))
        .not_valid_after(datetime.datetime(2125, 1, 1))
        .sign(key, hashes.SHA256()))
data = cert.public_bytes(serialization.Encoding.DER)
(root / "cert.der").write_bytes(data)
print(hashlib.sha256(data).hexdigest())
