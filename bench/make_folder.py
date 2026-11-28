"""Build the fixed 10,000-entry production-folder fixture (page 11): footage, proxies,
empty folders, metadata and a closed library package. Deterministic sizes, random content."""
import os
import sys

root = sys.argv[1]
entries = 1  # the root itself


def write(path, size):
    global entries
    with open(path, "wb") as f:
        while size > 0:
            n = min(size, 1 << 20)
            f.write(os.urandom(n))
            size -= n
    entries += 1


def mkdir(path):
    global entries
    os.makedirs(path)
    entries += 1


mkdir(os.path.join(root, "Footage"))
for i in range(24):
    write(os.path.join(root, "Footage", f"A{i:03d}_C001.mov"), 40 << 20)
mkdir(os.path.join(root, "Proxies"))
for i in range(240):
    write(os.path.join(root, "Proxies", f"A{i:03d}_proxy.mov"), 2 << 20)
for d in range(50):
    mkdir(os.path.join(root, "Empty", f"bin{d:02d}") if d else os.path.join(root, "Empty"))
lib = os.path.join(root, "Edit.fcpbundle")
mkdir(lib)
for d in range(20):
    mkdir(os.path.join(lib, f"Event {d}"))
    for f in range(19):
        write(os.path.join(lib, f"Event {d}", f"CurrentVersion{f}.flexolibrary"), 8 << 10)
meta = os.path.join(root, "Metadata")
mkdir(meta)
d = 0
while entries < 10_000:
    folder = os.path.join(meta, f"day{d:02d}")
    mkdir(folder)
    write(os.path.join(folder, ".DS_Store"), 6 << 10)
    for f in range(300):
        if entries >= 10_000:
            break
        write(os.path.join(folder, f"clip{f:04d}.xml"), 1024 + (f * 37) % (15 << 10))
    d += 1
print(f"{entries} entries")
