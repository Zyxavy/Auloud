# Auloud Scribe: turns ebooks into multi-voice audiobooks (PC tool).
# Copyright (C) 2026 Zyxavy
#
# This program is free software: you can redistribute it and/or modify
# it under the terms of the GNU Affero General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
#
# This program is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
# GNU Affero General Public License for more details.
#
# You should have received a copy of the GNU Affero General Public License
# along with this program.  If not, see <https://www.gnu.org/licenses/>.

"""Inspect the Scribe Ogg Opus profile one page at a time."""

from pathlib import Path
from struct import Struct

_PAGE = Struct("<4sBBqIIIB")
# RFC 6716 section 3.1, SILK, hybrid and CELT configurations for 20 ms.
_FRAME_20_MS = {1, 5, 9, 13, 15, 19, 23, 27, 31}


def inspect_opus(path: Path) -> tuple[int, int]:
    """Return playable milliseconds and the number of single-frame audio packets."""
    sequence = packets = pre_skip = 0
    serial = None
    with path.open("rb") as src:
        while True:
            header = src.read(_PAGE.size)
            if len(header) != _PAGE.size:
                raise ValueError("missing or truncated Ogg page")
            magic, version, flags, granule, stream, number, _, count = _PAGE.unpack(header)
            if serial is None:
                serial = stream
            if magic != b"OggS" or version or number != sequence or stream != serial:
                raise ValueError("expected one continuous Ogg stream")
            lengths = src.read(count)
            payload = src.read(sum(lengths))
            if not count or len(lengths) != count or len(payload) != sum(lengths):
                raise ValueError("empty or truncated Ogg page")
            if sequence == 0:
                if (
                    flags != 2
                    or granule
                    or lengths != bytes([19])
                    or not payload.startswith(b"OpusHead\x01\x01")
                    or payload[18] != 0
                ):
                    raise ValueError("expected mono OpusHead")
                pre_skip = int.from_bytes(payload[10:12], "little")
            elif sequence == 1:
                if flags or granule or not payload.startswith(b"OpusTags"):
                    raise ValueError("invalid OpusTags")
            else:
                # 32,000 bits/s * 20 ms / 8 = 80 bytes. Each packet fits
                # in a single Ogg segment, with no page continuation.
                if flags not in (0, 4) or lengths != bytes([80]) * count:
                    raise ValueError("expected 32 kbps CBR Opus packets")
                for offset in range(0, len(payload), 80):
                    toc = payload[offset]
                    code = toc & 3
                    # Code 3 permits a single frame with CBR padding.
                    single = code == 0 or (code == 3 and payload[offset + 1] & 63 == 1)
                    if toc >> 3 not in _FRAME_20_MS or toc & 4 or not single:
                        raise ValueError("expected single mono 20 ms Opus frames")
                packets += count
                samples = packets * 960
                if flags == 4:
                    if not samples - 960 < granule <= samples or granule <= pre_skip:
                        raise ValueError("invalid final Opus granule")
                    if src.read(1):
                        raise ValueError("trailing data after Ogg stream")
                    return round((granule - pre_skip) / 48), packets
                if granule != samples:
                    raise ValueError("invalid Opus granule")
            sequence += 1
