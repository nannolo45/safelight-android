import sys, struct, numpy as np
def tri(lut, n, p):
    f = np.clip(p, 0, 1) * (n - 1); i = np.minimum(f.astype(int), n - 2); d = f - i
    L = lut.reshape(n, n, n, 3)  # [b][g][r]
    out = 0
    for dz in (0, 1):
        for dy in (0, 1):
            for dx in (0, 1):
                w = (d[:, 0] if dx else 1 - d[:, 0]) * (d[:, 1] if dy else 1 - d[:, 1]) * (d[:, 2] if dz else 1 - d[:, 2])
                out = out + w[:, None] * L[i[:, 2] + dz, i[:, 1] + dy, i[:, 0] + dx]
    return out
def load4(p):
    b = open(p, "rb").read(); assert b[:4] == b"SFL4"; n = struct.unpack("<i", b[4:8])[0]; m = n ** 3 * 3
    a = np.frombuffer(b[40:], "<u2").astype(float) / 65535
    return n, a[:m].reshape(-1, 3), a[m:].reshape(-1, 3)
def loadcube(p):
    a = np.array([l.split() for l in open(p) if l[:1] in "0123456789" and len(l.split()) == 3], float); return round(len(a) ** (1 / 3)), a
