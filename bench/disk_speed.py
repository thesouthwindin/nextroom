"""Sustained uncached sequential write and read on a volume, in decimal MB/s (page 11 calibration).
Usage: disk_speed.py DIRECTORY GIB"""
import fcntl
import os
import sys
import time

F_NOCACHE = 48
path = os.path.join(sys.argv[1], ".nextroom-disk-speed")
size = int(sys.argv[2]) << 30
block = os.urandom(8 << 20)

fd = os.open(path, os.O_CREAT | os.O_WRONLY | os.O_TRUNC)
fcntl.fcntl(fd, F_NOCACHE, 1)
start = time.time()
for _ in range(size // len(block)):
    os.write(fd, block)
os.fsync(fd)
write = size / (time.time() - start) / 1e6
os.close(fd)

fd = os.open(path, os.O_RDONLY)
fcntl.fcntl(fd, F_NOCACHE, 1)
start = time.time()
while os.read(fd, len(block)):
    pass
read = size / (time.time() - start) / 1e6
os.close(fd)
os.remove(path)
print(f"write {write:.0f} MB/s, read {read:.0f} MB/s")
