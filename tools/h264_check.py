"""Inspect an H.264 Annex-B stream: NAL units, SPS resolution, key frames.

Pure Python, no ffmpeg and no codec libraries. Used to answer one question: is the video
the phone sends a real H.264 stream with a valid header, or just bytes?

Usage:
    python h264_check.py capture.h264
"""
from __future__ import annotations

import sys

NAL_NAMES = {
    1: "non-IDR slice (P/B frame)",
    2: "slice data partition A",
    3: "slice data partition B",
    4: "slice data partition C",
    5: "IDR slice (key frame)",
    6: "SEI",
    7: "SPS (sequence header)",
    8: "PPS (picture header)",
    9: "access unit delimiter",
    10: "end of sequence",
    11: "end of stream",
    12: "filler",
}


class BitReader:
    """Reads bits MSB-first and decodes Exp-Golomb, as H.264 SPS requires."""

    def __init__(self, data: bytes) -> None:
        self.data = data
        self.pos = 0  # bit position

    def bit(self) -> int:
        byte_index = self.pos >> 3
        if byte_index >= len(self.data):
            raise EOFError("ran out of bits")
        shift = 7 - (self.pos & 7)
        self.pos += 1
        return (self.data[byte_index] >> shift) & 1

    def bits(self, count: int) -> int:
        value = 0
        for _ in range(count):
            value = (value << 1) | self.bit()
        return value

    def ue(self) -> int:
        """Unsigned Exp-Golomb."""
        zeros = 0
        while self.bit() == 0:
            zeros += 1
            if zeros > 32:
                raise ValueError("invalid Exp-Golomb prefix")
        if zeros == 0:
            return 0
        return (1 << zeros) - 1 + self.bits(zeros)

    def se(self) -> int:
        """Signed Exp-Golomb."""
        value = self.ue()
        return (value + 1) // 2 if value % 2 else -(value // 2)


def split_nals(data: bytes) -> list[tuple[int, bytes]]:
    """Splits an Annex-B stream into (nal_type, payload) pairs."""
    starts = []
    i = 0
    n = len(data)
    while i < n - 3:
        if data[i] == 0 and data[i + 1] == 0 and data[i + 2] == 1:
            starts.append((i, 3))
            i += 3
        elif i < n - 4 and data[i] == 0 and data[i + 1] == 0 and data[i + 2] == 0 and data[i + 3] == 1:
            starts.append((i, 4))
            i += 4
        else:
            i += 1

    nals = []
    for index, (offset, prefix) in enumerate(starts):
        body_start = offset + prefix
        body_end = starts[index + 1][0] if index + 1 < len(starts) else n
        if body_start >= body_end:
            continue
        header = data[body_start]
        nal_type = header & 0x1F
        nals.append((nal_type, data[body_start + 1:body_end]))
    return nals


def remove_emulation_prevention(payload: bytes) -> bytes:
    """Strips 0x03 from 00 00 03 sequences, as SPS/PPS parsing requires."""
    out = bytearray()
    zeros = 0
    for byte in payload:
        if zeros >= 2 and byte == 0x03:
            zeros = 0
            continue
        out.append(byte)
        zeros = zeros + 1 if byte == 0 else 0
    return bytes(out)


def parse_sps(payload: bytes) -> dict:
    """Decodes the fields that identify the stream: profile, level, resolution."""
    rbsp = remove_emulation_prevention(payload)
    reader = BitReader(rbsp)

    profile_idc = reader.bits(8)
    constraint_flags = reader.bits(8)
    level_idc = reader.bits(8)
    sps_id = reader.ue()

    chroma_format_idc = 1
    separate_colour_plane = 0
    if profile_idc in (100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135):
        chroma_format_idc = reader.ue()
        if chroma_format_idc == 3:
            separate_colour_plane = reader.bit()
        reader.ue()  # bit_depth_luma_minus8
        reader.ue()  # bit_depth_chroma_minus8
        reader.bit()  # qpprime_y_zero_transform_bypass_flag
        if reader.bit():  # seq_scaling_matrix_present_flag
            count = 8 if chroma_format_idc != 3 else 12
            for _ in range(count):
                if reader.bit():  # seq_scaling_list_present_flag
                    size = 16 if _ < 6 else 64
                    last = 8
                    next_scale = 8
                    for _ in range(size):
                        if next_scale != 0:
                            delta = reader.se()
                            next_scale = (last + delta + 256) % 256
                        last = next_scale if next_scale != 0 else last

    log2_max_frame_num = reader.ue() + 4
    poc_type = reader.ue()
    if poc_type == 0:
        reader.ue()  # log2_max_pic_order_cnt_lsb_minus4
    elif poc_type == 1:
        reader.bit()
        reader.se()
        reader.se()
        for _ in range(reader.ue()):
            reader.se()

    reader.ue()  # max_num_ref_frames
    reader.bit()  # gaps_in_frame_num_value_allowed_flag

    width_mbs = reader.ue() + 1
    height_map_units = reader.ue() + 1
    frame_mbs_only = reader.bit()
    if not frame_mbs_only:
        reader.bit()  # mb_adaptive_frame_field_flag
    reader.bit()  # direct_8x8_inference_flag

    crop_left = crop_right = crop_top = crop_bottom = 0
    if reader.bit():  # frame_cropping_flag
        crop_left = reader.ue()
        crop_right = reader.ue()
        crop_top = reader.ue()
        crop_bottom = reader.ue()

    if separate_colour_plane:
        chroma_array_type = 0
    else:
        chroma_array_type = chroma_format_idc

    sub_width_c = 1 if chroma_array_type in (1, 2) else 0
    sub_height_c = 2 if chroma_array_type == 1 else 1 if chroma_array_type == 2 else 0

    width = width_mbs * 16
    height = (2 - frame_mbs_only) * height_map_units * 16
    crop_unit_x = 1 if chroma_array_type == 0 else sub_width_c
    crop_unit_y = (2 - frame_mbs_only) * (1 if chroma_array_type == 0 else sub_height_c)

    width -= (crop_left + crop_right) * crop_unit_x
    height -= (crop_top + crop_bottom) * crop_unit_y

    return {
        "profile_idc": profile_idc,
        "profile_name": PROFILE_NAMES.get(profile_idc, f"profile {profile_idc}"),
        "level_idc": level_idc,
        "level": f"{level_idc // 10}.{level_idc % 10}",
        "sps_id": sps_id,
        "chroma_format_idc": chroma_format_idc,
        "log2_max_frame_num": log2_max_frame_num,
        "width": width,
        "height": height,
    }


PROFILE_NAMES = {
    66: "Baseline",
    77: "Main",
    88: "Extended",
    100: "High",
    110: "High 10",
    122: "High 4:2:2",
    244: "High 4:4:4",
}


def analyse(path: str) -> int:
    with open(path, "rb") as fh:
        data = fh.read()

    if not data:
        print("File is empty: the phone sent no video.")
        return 1

    # Detect the container shape before claiming anything about the stream.
    if data[:4] == b"\x00\x00\x00\x01" or data[:3] == b"\x00\x00\x01":
        print("Container: Annex-B (start codes) - this is a standard .h264 stream.")
    else:
        print("Container: NOT Annex-B. First bytes: " + data[:8].hex())
        print("The phone likely sends AVCC length-prefixed NAL units.")
        print("This file may not open directly in a player.")
        return 2

    nals = split_nals(data)
    print(f"NAL units: {len(nals)}")
    print(f"Total bytes: {len(data):,}")

    counts: dict[int, int] = {}
    for nal_type, _ in nals:
        counts[nal_type] = counts.get(nal_type, 0) + 1

    print("\nBy type:")
    for nal_type in sorted(counts):
        name = NAL_NAMES.get(nal_type, f"type {nal_type}")
        print(f"  {name}: {counts[nal_type]}")

    sps_found = None
    for nal_type, payload in nals:
        if nal_type == 7:
            try:
                sps_found = parse_sps(payload)
            except Exception as error:  # noqa: BLE001
                print(f"\nSPS found but could not be decoded: {error}")
            break

    if sps_found:
        print("\nSequence header (SPS) decoded:")
        for key, value in sps_found.items():
            print(f"  {key}: {value}")
    else:
        print("\nNo SPS in this file. A stream without SPS cannot be decoded by a player.")
        print("If video was recorded from the start of a connection, SPS should be present;")
        print("its absence means the encoder config frame never reached the head unit.")

    idr = counts.get(5, 0)
    slices = counts.get(1, 0)
    print("\nVerdict:")
    if sps_found and idr > 0:
        print(f"  VALID H.264. {sps_found['width']}x{sps_found['height']}, "
              f"{sps_found['profile_name']} profile, level {sps_found['level']}.")
        print(f"  Key frames: {idr}, predicted frames: {slices}.")
        print("  The phone is sending a real picture, not noise.")
    elif sps_found and idr == 0:
        print("  Stream header is valid but no key frame was captured.")
        print("  Likely the recording started mid-stream; reconnect and record again.")
    else:
        print("  NOT a decodable H.264 stream.")
    return 0


def main() -> int:
    if len(sys.argv) < 2:
        print(__doc__)
        return 64
    return analyse(sys.argv[1])


if __name__ == "__main__":
    sys.exit(main())
