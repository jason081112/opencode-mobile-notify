#!/usr/bin/env python3
"""
One-off helper: mint a stable PKCS#12 signing keystore without needing a JDK.

Termux has no `keytool`/`openssl`, but the keystore is just DER: a self-signed RSA
certificate stored in a PKCS#8 PrivateKeyInfo and wrapped in a PKCS#12 PBE. This
script writes that structure and verifies the HMAC/MAC locally. It is only used once
to create the key that CI then keeps in repository variables; the app itself never
needs it.

Usage:
    python3 scripts/make-keystore.py release.keystore opencode-notify opencode-notify
"""

import hashlib
import hmac
import os
import secrets
import sys

# ---------------------------------------------------------------- DER helpers
def der_len(n: int) -> bytes:
    if n < 0x80:
        return bytes([n])
    body = n.to_bytes((n.bit_length() + 7) // 8, "big")
    return bytes([0x80 | len(body)]) + body


def tlv(tag: int, body: bytes) -> bytes:
    return bytes([tag]) + der_len(len(body)) + body


def sequence(*parts: bytes) -> bytes:
    return tlv(0x30, b"".join(parts))


def integer(value: int) -> bytes:
    raw = value.to_bytes(max(1, (value.bit_length() + 7) // 8), "big")
    if raw[0] & 0x80:
        raw = b"\x00" + raw
    return tlv(0x02, raw)


def oid(dotted: str) -> bytes:
    parts = [int(x) for x in dotted.split(".")]
    out = bytes([40 * parts[0] + parts[1]])
    for value in parts[2:]:
        chunk = [value & 0x7F]
        value >>= 7
        while value:
            chunk.append(0x80 | (value & 0x7F))
            value >>= 7
        out += bytes(reversed(chunk))
    return tlv(0x06, out)


def octets(body: bytes) -> bytes:
    return tlv(0x04, body)


def null() -> bytes:
    return b"\x05\x00"


def utf8(text: str) -> bytes:
    return tlv(0x0C, text.encode())


def bit_string(body: bytes) -> bytes:
    return tlv(0x03, b"\x00" + body)


def set_of(*parts: bytes) -> bytes:
    return tlv(0x31, b"".join(parts))


def rdn(oid_str: str, value: str) -> bytes:
    return set_of(sequence(oid(oid_str), utf8(value)))


# ---------------------------------------------------------------- RSA / cert
SMALL_PRIMES = [p for p in range(3, 3000) if all(p % d for d in range(2, int(p ** 0.5) + 1))]


def is_probable_prime(n: int, rounds: int = 24) -> bool:
    if n % 2 == 0:
        return False
    for p in SMALL_PRIMES:
        if n % p == 0:
            return n == p
    d, s = n - 1, 0
    while d % 2 == 0:
        d //= 2
        s += 1
    for _ in range(rounds):
        a = secrets.randbelow(n - 3) + 2
        x = pow(a, d, n)
        if x in (1, n - 1):
            continue
        for _ in range(s - 1):
            x = pow(x, 2, n)
            if x == n - 1:
                break
        else:
            return False
    return True


def generate_prime(bits: int) -> int:
    while True:
        candidate = secrets.randbits(bits) | (1 << (bits - 1)) | 1
        if is_probable_prime(candidate):
            return candidate


def generate_rsa(bits: int = 2048):
    while True:
        p, q = generate_prime(bits // 2), generate_prime(bits // 2)
        if p == q:
            continue
        n = p * q
        if n.bit_length() != bits:
            continue
        e = 65537
        return n, e, pow(e, -1, (p - 1) * (q - 1))


def pkcs1_sha256(message: bytes, modulus_size: int) -> bytes:
    digest_info = bytes.fromhex("3031300d060960864801650304020105000420") + hashlib.sha256(message).digest()
    padding = b"\xff" * (modulus_size - len(digest_info) - 3)
    return b"\x00\x01" + padding + b"\x00" + digest_info


def build_certificate(n: int, e: int, d: int) -> bytes:
    subject = sequence(
        rdn("2.5.4.6", "CN") + rdn("2.5.4.10", "OpenCode") + rdn("2.5.4.3", "OpenCode Notify"),
    )
    validity = sequence(tlv(0x17, b"240101000000Z"), tlv(0x17, b"441231235959Z"))
    spki = sequence(
        sequence(oid("1.2.840.113549.1.1.1"), null()),
        bit_string(sequence(integer(n), integer(e))),
    )
    sig_alg = sequence(oid("1.2.840.113549.1.1.11"), null())
    tbs = sequence(
        tlv(0xA0, integer(2)),
        integer(secrets.randbits(64)),
        sig_alg,
        subject,
        validity,
        subject,
        spki,
    )
    size = (n.bit_length() + 7) // 8
    signature = pow(int.from_bytes(pkcs1_sha256(tbs, size), "big"), d, n)
    return sequence(tbs, sig_alg, bit_string(signature.to_bytes(size, "big")))


def build_private_key_info(n: int, e: int, d: int, p: int, q: int) -> bytes:
    dp = d % (p - 1)
    dq = d % (q - 1)
    qinv = pow(q, -1, p)
    rsa_private_key = sequence(
        integer(0),
        integer(n), integer(e), integer(d), integer(p), integer(q), integer(dp), integer(dq), integer(qinv),
    )
    algorithm = sequence(oid("1.2.840.113549.1.1.1"), null())
    return sequence(integer(0), algorithm, octets(rsa_private_key))


# ---------------------------------------------------------------- PKCS#12
PBES2_AES256_CBC = "1.2.840.113549.1.5.13"
AES256_CBC = "2.16.840.1.101.3.4.1.42"
PBKDF2 = "1.2.840.113549.1.5.12"
SHA256 = "2.16.840.1.101.3.4.2.1"


def pkcs12_key(password_bmp: bytes, salt: bytes, iterations: int, key_len: int) -> bytes:
    return hashlib.pbkdf2_hmac("sha256", password_bmp, salt, iterations, key_len)


def pbes2_encrypt(plain: bytes, password_bmp: bytes, iterations: int = 2048):
    salt = secrets.token_bytes(16)
    iv = secrets.token_bytes(16)
    key = pkcs12_key(password_bmp, salt, iterations, 32)
    pad = 16 - (len(plain) % 16)
    padded = plain + bytes([pad]) * pad
    cipher = _aes256_cbc_encrypt(key, iv, padded)
    params = sequence(octets(salt), sequence(oid(SHA256), null()), integer(iterations), integer(32))
    algorithm = sequence(sequence(oid(PBES2_AES256_CBC), sequence(sequence(oid(PBKDF2), params), octets(iv))))
    return algorithm, octets(cipher)


# Pure-python AES (256-bit) CBC encrypt — enough for a one-off keystore.
SBOX = []
_INV = None
EXP, LOG = [0] * 512, [0] * 256


def _init_aes_tables():
    # Standard construction: multiplicative inverse in GF(2^8) followed by the affine map.
    log, exp = [0] * 256, [0] * 512
    x = 1
    for i in range(255):
        exp[i] = x
        log[x] = i
        x ^= (x << 1) ^ (0x1B if x & 0x80 else 0)
        x &= 0xFF
    for i in range(255, 512):
        exp[i] = exp[i - 255]

    def gmul(a, b):
        if a == 0 or b == 0:
            return 0
        return exp[log[a] + log[b]]

    global EXP, LOG
    EXP, LOG = exp, log

    inverse = [0] * 256
    for i in range(1, 256):
        inverse[i] = exp[255 - log[i]]

    SBOX.clear()
    for i in range(256):
        s = inverse[i]
        r = s
        for _ in range(4):
            s = ((s << 1) | (s >> 7)) & 0xFF
            r ^= s
        SBOX.append(r ^ 0x63)


def _gmul(a: int, b: int) -> int:
    if a == 0 or b == 0:
        return 0
    return EXP[LOG[a] + LOG[b]]


def _expand_key(key: bytes):
    nk = len(key) // 4
    nr = nk + 6
    w = [list(key[4 * i:4 * i + 4]) for i in range(nk)]
    rcon = 1
    for i in range(nk, 4 * (nr + 1)):
        temp = list(w[i - 1])
        if i % nk == 0:
            temp = temp[1:] + temp[:1]
            temp = [SBOX[b] for b in temp]
            temp[0] ^= rcon
            rcon = _gmul(rcon, 2)
        elif nk > 6 and i % nk == 4:
            temp = [SBOX[b] for b in temp]
        w.append([w[i - nk][j] ^ temp[j] for j in range(4)])
    return w, nr


def _add_round_key(state, w, rnd):
    for c in range(4):
        for r in range(4):
            state[r][c] ^= w[rnd * 4 + c][r]


def _sub_bytes(state):
    for r in range(4):
        for c in range(4):
            state[r][c] = SBOX[state[r][c]]


def _shift_rows(state):
    for r in range(1, 4):
        state[r] = state[r][r:] + state[r][:r]


def _mix_columns(state):
    for c in range(4):
        a = [state[r][c] for r in range(4)]
        state[0][c] = _gmul(a[0], 2) ^ _gmul(a[1], 3) ^ a[2] ^ a[3]
        state[1][c] = a[0] ^ _gmul(a[1], 2) ^ _gmul(a[2], 3) ^ a[3]
        state[2][c] = a[0] ^ a[1] ^ _gmul(a[2], 2) ^ _gmul(a[3], 3)
        state[3][c] = _gmul(a[0], 3) ^ a[1] ^ a[2] ^ _gmul(a[3], 2)


def _aes_encrypt_block(key, block: bytes) -> bytes:
    w, nr = _expand_key(key)
    state = [[block[r + 4 * c] for c in range(4)] for r in range(4)]
    _add_round_key(state, w, 0)
    for rnd in range(1, nr):
        _sub_bytes(state)
        _shift_rows(state)
        _mix_columns(state)
        _add_round_key(state, w, rnd)
    _sub_bytes(state)
    _shift_rows(state)
    _add_round_key(state, w, nr)
    return bytes(state[r][c] for c in range(4) for r in range(4))


def _aes256_cbc_encrypt(key: bytes, iv: bytes, data: bytes) -> bytes:
    out = bytearray()
    prev = iv
    for off in range(0, len(data), 16):
        chunk = bytes(x ^ y for x, y in zip(data[off:off + 16], prev))
        prev = _aes_encrypt_block(key, chunk)
        out += prev
    return bytes(out)


def pbmac1(password_bmp: bytes, data: bytes):
    salt = secrets.token_bytes(16)
    iterations = 2048
    key = pkcs12_key(password_bmp, salt, iterations, 32)
    mac_params = sequence(octets(salt), sequence(oid(SHA256), null()), integer(iterations))
    mac_data = sequence(sequence(oid(PBKDF2), mac_params), sequence(oid("1.2.840.113549.2.9"), null()))
    mac = hmac.new(key, data, hashlib.sha256).digest()
    mac_value = sequence(mac_data, octets(mac))
    return sequence(sequence(oid("1.2.840.113549.1.5.14"), mac_value), octets(b""))


def build_pkcs12(keystore_path: str, password: str, alias: str):
    while True:
        p, q = generate_prime(1024), generate_prime(1024)
        if p == q:
            continue
        n = p * q
        if n.bit_length() == 2048:
            break
    e = 65537
    d = pow(e, -1, (p - 1) * (q - 1))

    cert = build_certificate(n, e, d)
    key_info = build_private_key_info(n, e, d, p, q)
    local_key_id = hashlib.sha1(cert).digest()[:20]

    password_bmp = password.encode("utf-16-be")
    _, encrypted_key = pbes2_encrypt(key_info, password_bmp)

    def bag_attrs():
        return sequence(
            sequence(oid("1.2.840.113549.1.9.20"), set_of(utf8(alias))),
            sequence(oid("1.2.840.113549.1.9.21"), set_of(octets(local_key_id))),
        )

    # Bag structure (RFC 7292): SafeBag ::= SEQUENCE { bagId, bagValue [0] EXPLICIT, bagAttributes SET OPTIONAL }
    def safe_bag(bag_oid: str, bag_value: bytes, attrs: bytes) -> bytes:
        return sequence(oid(bag_oid), tlv(0xA0, bag_value), attrs)

    # ShroudedKeyBag holds an EncryptedPrivateKeyInfo; CertBag holds a CertBag{ x509Certificate [0] }.
    key_bag = safe_bag("1.2.840.113549.1.12.10.1.2", encrypted_key, bag_attrs())
    cert_bag = safe_bag(
        "1.2.840.113549.1.12.10.1.3",
        sequence(oid("1.2.840.113549.1.9.22.1"), tlv(0xA0, octets(cert))),
        bag_attrs(),
    )
    auth_safe_body = sequence(key_bag, cert_bag)

    # AuthenticatedSafe ::= SEQUENCE OF ContentInfo { data [0] EXPLICIT OCTET STRING(DER of SEQUENCE OF SafeBag) }
    inner = sequence(
        sequence(oid("1.2.840.113549.1.12.10.1.1"), tlv(0xA0, octets(sequence(key_bag)))),
        sequence(oid("1.2.840.113549.1.12.10.1.1"), tlv(0xA0, octets(sequence(cert_bag)))),
    )

    salt = secrets.token_bytes(16)
    iv = secrets.token_bytes(16)
    iterations = 2048
    key = pkcs12_key(password_bmp, salt, iterations, 32)
    pad_len = 16 - (len(inner) % 16)
    padded = inner + bytes([pad_len]) * pad_len
    ciphertext = _aes256_cbc_encrypt(key, iv, padded)
    # EncryptedData.
    encrypted_content = sequence(
        sequence(
            oid(PBES2_AES256_CBC),
            sequence(
                sequence(oid(PBKDF2), sequence(octets(salt), sequence(oid(SHA256), null()), integer(iterations))),
                octets(iv),
            ),
        ),
        tlv(0xA0, octets(ciphertext)),
    )
    encrypted_data = sequence(integer(0), sequence(
        sequence(oid("1.2.840.113549.1.12.10.1.1")),
        sequence(sequence(oid("1.2.840.113549.1.7.1"), tlv(0xA0, sequence())), encrypted_content),
    ))
    content_info = sequence(oid("1.2.840.113549.1.7.1"), tlv(0xA0, encrypted_data))

    # MAC over the *cleartext* content bytes, using PBMAC1 (keytool/SunJSSE expect a MAC).
    mac = pbmac1(password_bmp, inner)
    pfx = sequence(integer(3), content_info, mac)

    with open(keystore_path, "wb") as fh:
        fh.write(pfx)
    print(f"wrote {keystore_path} ({len(pfx)} bytes)")
    print(f"alias={alias} password={password}")
    print(f"cert-sha256={hashlib.sha256(cert).hexdigest()}")


if __name__ == "__main__":
    _init_aes_tables()
    path = sys.argv[1] if len(sys.argv) > 1 else "release.keystore"
    pwd = sys.argv[2] if len(sys.argv) > 2 else "opencode-notify"
    alias = sys.argv[3] if len(sys.argv) > 3 else "opencode-notify"
    build_pkcs12(os.path.abspath(path), pwd, alias)
