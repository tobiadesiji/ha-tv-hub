"""Interop vectors for Noise_KKpsk2_25519_ChaChaPoly_SHA256, server = initiator, client = responder."""
import hashlib, json
from noise.connection import NoiseConnection, Keypair

def b(n, start):  # deterministic 32-byte keys
    return bytes((start + i) & 0xFF for i in range(n))

server_priv, client_priv = b(32, 0x10), b(32, 0x40)
server_eph, client_eph = b(32, 0x70), b(32, 0xA0)
psk = hashlib.sha256(b"sendspin-sentinel-psk-v1").digest()
prologue = b'{"type":"client/init"}{"type":"server/init"}'

from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey
from cryptography.hazmat.primitives import serialization
def pub(p):
    return X25519PrivateKey.from_private_bytes(p).public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)

name = b"Noise_KKpsk2_25519_ChaChaPoly_SHA256"
i = NoiseConnection.from_name(name); r = NoiseConnection.from_name(name)
i.set_as_initiator(); r.set_as_responder()
for c, s, rs, e in ((i, server_priv, pub(client_priv), server_eph), (r, client_priv, pub(server_priv), client_eph)):
    c.set_keypair_from_private_bytes(Keypair.STATIC, s)
    c.set_keypair_from_public_bytes(Keypair.REMOTE_STATIC, rs)
    c.set_keypair_from_private_bytes(Keypair.EPHEMERAL, e)
    c.set_prologue(prologue)
    c.set_psks(psk=psk)
i.start_handshake(); r.start_handshake()
p1 = b'{"psk_id":"GFsV9tLaSQm9HcFWpKsgYQOr7wFTvNUtkmFwuVz3zoo","psk_category":"sn"}'
m1 = i.write_message(p1)
assert r.read_message(m1) == p1
m2 = r.write_message(b"{}")
assert i.read_message(m2) == b"{}"
ct1 = i.encrypt(b"\x00{\"type\":\"server/hello\"}")
ct2 = r.encrypt(b"\x00{\"type\":\"client/hello\"}")
print(json.dumps({
  "server_priv": server_priv.hex(), "client_priv": client_priv.hex(), "client_eph": client_eph.hex(),
  "server_pub": pub(server_priv).hex(), "psk": psk.hex(), "prologue": prologue.hex(),
  "msg1": bytes(m1).hex(), "payload1": p1.hex(), "msg2": bytes(m2).hex(),
  "hash": i.get_handshake_hash().hex(), "ct1": bytes(ct1).hex(), "ct2": bytes(ct2).hex(),
}, indent=1))
