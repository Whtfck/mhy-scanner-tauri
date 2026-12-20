"""Generate a placeholder 1024x1024 PNG icon using only the stdlib."""
import struct
import zlib

SIZE = 1024
BG = (75, 120, 154)
FG = (255, 255, 255)

rows = []
for y in range(SIZE):
    row = bytearray()
    for x in range(SIZE):
        border = 192 <= x < 832 and 192 <= y < 832 and (x < 240 or x >= 784 or y < 240 or y >= 784)
        block = (320 <= x < 448 and 320 <= y < 448) or (576 <= x < 704 and 576 <= y < 704)
        row += bytes(FG if (border or block) else BG)
    rows.append(b"\x00" + bytes(row))
raw = b"".join(rows)

def chunk(tag, data):
    return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)

png = b"\x89PNG\r\n\x1a\n"
png += chunk(b"IHDR", struct.pack(">IIBBBBB", SIZE, SIZE, 8, 2, 0, 0, 0))
png += chunk(b"IDAT", zlib.compress(raw))
png += chunk(b"IEND", b"")
with open("app-icon.png", "wb") as f:
    f.write(png)
print("app-icon.png written")
