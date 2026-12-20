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
n, F, P = load4(sys.argv[1]); n1, S = loadcube(sys.argv[2])
rng = np.random.default_rng(1); x = rng.random((200000, 3))
# also natural-ish: near-neutral points
g = rng.random((100000, 1)); x = np.vstack([x, np.clip(g + rng.normal(0, .03, (100000, 3)), 0, 1)])
two = tri(P, n, tri(F, n, x)); one = tri(S, n1, x)
d = np.abs(two - one) * 255
print("levels diff: mean %.2f p99 %.2f max %.1f" % (d.mean(), np.percentile(d, 99), d.max()))
nn = x[200000:]; dn = d[200000:]; print("near-neutral: mean %.2f p99 %.2f max %.1f" % (dn.mean(), np.percentile(dn, 99), dn.max()))
