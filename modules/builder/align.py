#!/usr/bin/env python3
"""
align.py - 4-byte APK ZipAlign utility.
Uses system zipalign if available; otherwise falls back to pure Python 4-byte ZIP alignment.

`.so` entries are always aligned to a 16 KiB (16384 byte) page, because Android 15+
devices may use 16 KiB pages and an uncompressed `lib/**/*.so` mapped from a 4 KiB
aligned offset faults at load time. The 16 KiB alignment is *proven* on the output
(the entry data offsets are re-read from the written archive); if it cannot be
proven, alignment fails closed instead of shipping a silently misaligned APK.
"""
import sys
import os
import shutil
import struct
import subprocess
import zipfile

# Android 15+ 16 KiB page size. Uncompressed .so entries must start on a multiple
# of this offset so the loader can mmap them directly.
SO_ALIGNMENT = 16384


def align_with_binary(in_apk, out_apk, alignment=4):
    """Align via the system zipalign, requesting 16 KiB pages for .so entries."""
    if not shutil.which("zipalign"):
        return False
    # `-p` page-aligns uncompressed .so entries; `-P 16384` selects the 16 KiB page
    # size (zipalign defaults to 4096, which is not enough for 16 KiB-page devices).
    # Older zipalign builds lack -P, so fall back to plain -p and let
    # verify_alignment() decide whether the result is actually usable.
    res = subprocess.run(
        ["zipalign", "-f", "-p", "-P", str(SO_ALIGNMENT), str(alignment), in_apk, out_apk],
        capture_output=True,
    )
    if res.returncode != 0:
        res = subprocess.run(["zipalign", "-f", "-p", str(alignment), in_apk, out_apk], capture_output=True)
    return res.returncode == 0


def verify_alignment(apk_path, alignment=4):
    """Prove the alignment of every stored (uncompressed) entry in apk_path.

    Returns (ok, problems) where problems lists human-readable violations.
    `.so` entries must start on a SO_ALIGNMENT boundary; every other stored entry
    on `alignment`. Compressed entries are not mmapped and are skipped.
    """
    problems = []
    try:
        with zipfile.ZipFile(apk_path, "r") as zin, open(apk_path, "rb") as fin:
            for info in zin.infolist():
                if info.compress_type != 0:
                    continue
                fin.seek(info.header_offset)
                hdr = fin.read(30)
                if len(hdr) < 30:
                    problems.append(f"{info.filename}: truncated local header")
                    continue
                sig, _ver, _flag, _method, _t, _d, _crc, _cs, _us, nlen, elen = struct.unpack(
                    "<IHHHHHIIIHH", hdr
                )
                if sig != 0x04034b50:
                    problems.append(f"{info.filename}: invalid local header signature {sig:#x}")
                    continue
                data_offset = info.header_offset + 30 + nlen + elen
                required = SO_ALIGNMENT if info.filename.endswith(".so") else alignment
                if data_offset % required != 0:
                    problems.append(
                        f"{info.filename}: data offset {data_offset} not aligned to {required} bytes"
                    )
    except (zipfile.BadZipFile, OSError) as exc:
        problems.append(f"cannot inspect {apk_path}: {exc}")
    return (not problems), problems


def dostime(dt):
    year, month, day, hour, minute, second = dt
    dosdate = max(0, min(65535, ((year - 1980) << 9) | (month << 5) | day))
    dostime_val = max(0, min(65535, (hour << 11) | (minute << 5) | (second // 2)))
    return dostime_val, dosdate


def align_with_python(in_apk, out_apk, alignment=4):
    """
    Pure Python 4-byte zip alignment according to Android ZIP alignment specification.
    Uncompressed entries (method == 0) are padded so their data starts on a multiple of alignment.
    Raw payload bytes are copied directly without decompressing, ensuring data integrity.
    """
    with zipfile.ZipFile(in_apk, "r") as zin, open(in_apk, "rb") as fin, open(out_apk, "wb") as fout:
        central_dirs = []

        for info in zin.infolist():
            # Seek to local file header
            fin.seek(info.header_offset)
            hdr = fin.read(30)
            if len(hdr) < 30:
                raise ValueError(f"Corrupt local header at offset {info.header_offset}")
            sig, ver, flag, method, time, date, crc, csize, usize, nlen, elen = struct.unpack("<IHHHHHIIIHH", hdr)
            if sig != 0x04034b50:
                raise ValueError(f"Invalid local header signature at offset {info.header_offset}: {sig:#x}")

            # Seek to start of raw payload
            fin.seek(info.header_offset + 30 + nlen + elen)

            # Android SO alignment: 16 KiB for .so (Android 15+ pages), 4 bytes for others
            entry_align = SO_ALIGNMENT if (info.filename.endswith(".so") and info.compress_type == 0) else alignment

            local_header_offset = fout.tell()
            filename_bytes = info.filename.encode("utf-8")
            extra = bytearray(info.extra or b"")

            if info.compress_type == 0:
                # Calculate where data would start: offset + fixed_header(30) + filename_len + extra_len
                current_data_pos = local_header_offset + 30 + len(filename_bytes) + len(extra)
                rem = current_data_pos % entry_align
                if rem != 0:
                    pad_len = entry_align - rem
                    if pad_len < 4:
                        pad_len += entry_align
                    # Android 0xd9d5 alignment header
                    pad_data = b"\xd5\xd9" + struct.pack("<H", pad_len - 4) + (b"\x00" * (pad_len - 4))
                    extra.extend(pad_data)

            mtime, mdate = dostime(info.date_time)
            # Clear bit 3 (Data Descriptor) since CRC and sizes are written directly in the Local File Header
            out_flag_bits = info.flag_bits & ~0x0008

            # Write Local File Header
            header = struct.pack(
                "<IHHHHHIIIHH",
                0x04034b50,                 # Local header signature
                info.extract_version,        # Version needed
                out_flag_bits,               # General purpose bit flag
                info.compress_type,          # Compression method
                mtime,                       # Mod time
                mdate,                       # Mod date
                info.CRC,                    # CRC-32
                info.compress_size,          # Compressed size
                info.file_size,              # Uncompressed size
                len(filename_bytes),         # Filename length
                len(extra)                   # Extra field length
            )
            fout.write(header)
            fout.write(filename_bytes)
            fout.write(extra)

            # Copy raw compressed/uncompressed payload in 64KB chunks.
            # Always use Central Directory info.compress_size (LFH csize is 0 when bit-3 Data Descriptor is set).
            bytes_left = info.compress_size
            while bytes_left > 0:
                chunk = fin.read(min(bytes_left, 65536))
                if not chunk:
                    raise IOError(f"Unexpected EOF while reading {info.filename}")
                fout.write(chunk)
                bytes_left -= len(chunk)

            # Record central directory entry info
            central_dirs.append((info, out_flag_bits, filename_bytes, bytes(extra), local_header_offset))

        # Central Directory
        cd_start = fout.tell()
        for info, out_flag_bits, filename_bytes, extra, local_header_offset in central_dirs:
            mtime, mdate = dostime(info.date_time)
            cd_header = struct.pack(
                "<IHHHHHHIIIHHHHHII",
                0x02014b50,                 # Central header signature
                info.create_version,         # Version made by
                info.extract_version,        # Version needed
                out_flag_bits,               # Flags
                info.compress_type,          # Compression
                mtime,
                mdate,
                info.CRC,
                info.compress_size,
                info.file_size,
                len(filename_bytes),
                len(extra),
                len(info.comment or b""),
                0,                           # Disk number start
                info.internal_attr,
                info.external_attr,
                local_header_offset          # Relative offset of local header
            )
            fout.write(cd_header)
            fout.write(filename_bytes)
            fout.write(extra)
            if info.comment:
                fout.write(info.comment)

        cd_size = fout.tell() - cd_start
        # End of Central Directory
        eocd = struct.pack(
            "<IHHHHIIH",
            0x06054b50,
            0,
            0,
            len(central_dirs),
            len(central_dirs),
            cd_size,
            cd_start,
            0
        )
        fout.write(eocd)

    ok, problems = verify_alignment(out_apk, alignment)
    if not ok:
        for problem in problems[:10]:
            print(f"[ERROR] {problem}", file=sys.stderr)
        return False
    return True


def main():
    if len(sys.argv) < 3:
        print(f"Usage: {sys.argv[0]} <in_apk> <out_apk> [alignment]", file=sys.stderr)
        sys.exit(1)

    in_apk = sys.argv[1]
    out_apk = sys.argv[2]
    alignment = int(sys.argv[3]) if len(sys.argv) > 3 else 4

    if not os.path.isfile(in_apk):
        print(f"Error: input file {in_apk} not found", file=sys.stderr)
        sys.exit(1)

    if align_with_binary(in_apk, out_apk, alignment):
        ok, problems = verify_alignment(out_apk, alignment)
        if ok:
            print(f"[OK] ZipAligned using binary: {out_apk}")
        else:
            # zipalign succeeded but did not produce 16 KiB .so pages (old build
            # without -P). Redo it with the pure Python aligner, which enforces it.
            print("[WARN] zipalign output failed alignment proof; re-aligning in Python:", file=sys.stderr)
            for problem in problems[:5]:
                print(f"[WARN]   {problem}", file=sys.stderr)
            if not align_with_python(in_apk, out_apk, alignment):
                print(f"[ERROR] Could not prove 16 KiB .so alignment for {out_apk}", file=sys.stderr)
                sys.exit(1)
            print(f"[OK] ZipAligned using Python aligner: {out_apk}")
    elif align_with_python(in_apk, out_apk, alignment):
        print(f"[OK] ZipAligned using Python aligner (zipalign unavailable): {out_apk}")
    else:
        print(f"[ERROR] ZipAlign failed for {out_apk} (alignment not proven)", file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
