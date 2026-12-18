#!/usr/bin/env python3
"""Live end-to-end smoke test for the Catch Telegram Relay Worker (stdlib-only).

Runs 5 checks:
  1. GET /health
  2. POST /tg-webhook with bogus secret -> 401
  3. Live pairing flow (init -> poll PENDING -> webhook/manual /start -> poll PAIRED -> replay 410)
  4. POST /api/deliver-upload (cache miss .m4a + minimal JPEG multipart -> DELIVERED + file_id)
  5. POST /api/deliver-check (cache hit -> DELIVERED with cache_hit == true)
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
import secrets
import struct
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Any


# Valid 1x1 baseline JPEG (red/neutral pixel, 160 bytes)
MINIMAL_JPEG_BYTES = bytes.fromhex(
    "ffd8ffe000104a46494600010100000100010000"
    "ffdb004300080606070605080707070909080a0c"
    "140d0c0b0b0c1912130f141d1a1f1e1d1a1c1c20"
    "242e2720222c231c1c2837292c30313434341f27"
    "393d38323c2e333432ffc0000b08000100010101"
    "1100ffc4001f0000010501010101010100000000"
    "000000000102030405060708090a0bffda000801"
    "0100003f00bf00ffd9"
)


def _mp4_box(tag: bytes, payload: bytes) -> bytes:
    return struct.pack(">I", len(payload) + 8) + tag + payload


def _mp4_full_box(tag: bytes, version: int, flags: int, payload: bytes) -> bytes:
    return _mp4_box(tag, struct.pack(">I", (version << 24) | (flags & 0xFFFFFF)) + payload)


def build_minimal_m4a() -> bytes:
    """Build a minimal valid ISO BMFF .m4a (AAC-LC 44.1kHz mono, 1 silent frame)."""
    sample_rate = 44100
    duration_samples = 1024
    # Silent AAC-LC raw frame (21 bytes)
    aac_frame = bytes.fromhex("211004608c1c000000000000000000000000000000")

    ftyp = _mp4_box(b"ftyp", b"M4A \x00\x00\x00\x00M4A mp42isom")

    mvhd = _mp4_full_box(
        b"mvhd",
        0,
        0,
        struct.pack(">IIII", 0, 0, sample_rate, duration_samples)
        + struct.pack(">II", 0x00010000, 0x0100 << 16)
        + b"\x00" * 8
        + struct.pack(">9I", 0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000)
        + b"\x00" * 24
        + struct.pack(">I", 2),
    )

    tkhd = _mp4_full_box(
        b"tkhd",
        0,
        7,
        struct.pack(">IIIII", 0, 0, 1, 0, duration_samples)
        + b"\x00" * 8
        + struct.pack(">HHHH", 0, 0, 0x0100, 0)
        + struct.pack(">9I", 0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000)
        + struct.pack(">II", 0, 0),
    )

    mdhd = _mp4_full_box(
        b"mdhd",
        0,
        0,
        struct.pack(">IIIIHH", 0, 0, sample_rate, duration_samples, 0x55C4, 0),
    )
    hdlr = _mp4_full_box(b"hdlr", 0, 0, b"\x00\x00\x00\x00soun" + b"\x00" * 12 + b"SoundHandler\x00")
    smhd = _mp4_full_box(b"smhd", 0, 0, b"\x00\x00\x00\x00")
    dref = _mp4_full_box(b"dref", 0, 0, struct.pack(">I", 1) + _mp4_full_box(b"url ", 0, 1, b""))
    dinf = _mp4_box(b"dinf", dref)

    # Elementary stream descriptor for AAC-LC (AudioSpecificConfig: 0x12 0x08 -> 44.1kHz mono)
    asc = bytes([0x12, 0x08])
    dec_specific = bytes([0x05, len(asc)]) + asc
    dec_config = bytes([0x04, 13 + len(dec_specific), 0x40, 0x15, 0x00, 0x00, 0x00, 0x00, 0x00, 0xFA, 0x00, 0x00, 0x00, 0xFA, 0x00]) + dec_specific
    sl_config = bytes([0x06, 0x01, 0x02])
    es_payload = bytes([0x03, 3 + len(dec_config) + len(sl_config), 0x00, 0x01, 0x00]) + dec_config + sl_config
    esds = _mp4_full_box(b"esds", 0, 0, es_payload)

    mp4a = _mp4_box(
        b"mp4a",
        b"\x00" * 6
        + struct.pack(">H", 1)
        + b"\x00" * 8
        + struct.pack(">HH", 1, 16)
        + b"\x00" * 4
        + struct.pack(">I", sample_rate << 16)
        + esds,
    )
    stsd = _mp4_full_box(b"stsd", 0, 0, struct.pack(">I", 1) + mp4a)
    stts = _mp4_full_box(b"stts", 0, 0, struct.pack(">III", 1, 1, duration_samples))
    stsc = _mp4_full_box(b"stsc", 0, 0, struct.pack(">IIII", 1, 1, 1, 1))
    stsz = _mp4_full_box(b"stsz", 0, 0, struct.pack(">III", 0, 1, len(aac_frame)))

    def make_moov(chunk_offset: int) -> bytes:
        stco = _mp4_full_box(b"stco", 0, 0, struct.pack(">II", 1, chunk_offset))
        stbl = _mp4_box(b"stbl", stsd + stts + stsc + stsz + stco)
        minf = _mp4_box(b"minf", smhd + dinf + stbl)
        mdia = _mp4_box(b"mdia", mdhd + hdlr + minf)
        trak = _mp4_box(b"trak", tkhd + mdia)
        return _mp4_box(b"moov", mvhd + trak)

    placeholder_moov = make_moov(0)
    real_offset = len(ftyp) + len(placeholder_moov) + 8
    moov = make_moov(real_offset)
    mdat = _mp4_box(b"mdat", aac_frame)
    return ftyp + moov + mdat


def _http_call(
    method: str,
    url: str,
    headers: dict[str, str] | None = None,
    body: bytes | None = None,
    timeout: float = 30.0,
) -> tuple[int, dict[str, str], dict[str, Any] | str]:
    req = urllib.request.Request(url, data=body, method=method)
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            resp_headers = {k.lower(): v for k, v in resp.headers.items()}
            try:
                return resp.status, resp_headers, json.loads(raw)
            except json.JSONDecodeError:
                return resp.status, resp_headers, raw
    except urllib.error.HTTPError as err:
        raw = err.read().decode("utf-8", errors="replace")
        resp_headers = {k.lower(): v for k, v in err.headers.items()}
        try:
            return err.code, resp_headers, json.loads(raw)
        except json.JSONDecodeError:
            return err.code, resp_headers, raw


def _build_multipart(audio_bytes: bytes, thumb_bytes: bytes) -> tuple[str, bytes]:
    boundary = f"----CatchSmokeBoundary{uuid.uuid4().hex}"
    parts: list[bytes] = []

    def add_file(field: str, filename: str, content_type: str, data: bytes) -> None:
        parts.append(f"--{boundary}\r\n".encode("ascii"))
        parts.append(
            f'Content-Disposition: form-data; name="{field}"; filename="{filename}"\r\n'.encode("ascii")
        )
        parts.append(f"Content-Type: {content_type}\r\n\r\n".encode("ascii"))
        parts.append(data)
        parts.append(b"\r\n")

    add_file("audio", "smoke_test.m4a", "audio/mp4", audio_bytes)
    add_file("thumb", "cover.jpg", "image/jpeg", thumb_bytes)
    parts.append(f"--{boundary}--\r\n".encode("ascii"))
    return f"multipart/form-data; boundary={boundary}", b"".join(parts)


def run_smoke(args: argparse.Namespace) -> dict[str, Any]:
    base_url = args.base_url.rstrip("/")
    results: dict[str, Any] = {
        "base_url": base_url,
        "checks": {},
        "all_passed": False,
    }

    # Check 1: GET /health
    st, _, body = _http_call("GET", f"{base_url}/health")
    assert st == 200 and isinstance(body, dict) and body.get("ok") is True and body.get("d1") == "ok", f"/health failed: {st} {body}"
    results["checks"]["health"] = {"status": st, "ok": body.get("ok"), "d1": body.get("d1")}

    # Check 2: Bogus webhook secret -> 401
    st, _, body = _http_call(
        "POST",
        f"{base_url}/tg-webhook",
        headers={
            "Content-Type": "application/json",
            "X-Telegram-Bot-Api-Secret-Token": "invalid-secret-for-smoke-test",
        },
        body=json.dumps({"update_id": 1}).encode("utf-8"),
    )
    assert st == 401, f"Expected 401 for bogus webhook secret, got {st}: {body}"
    results["checks"]["bogus_webhook_rejected"] = {"status": st}

    # Check 3: Live pairing flow + 410 replay reject
    nonce_bytes = secrets.token_bytes(24)
    nonce = base64.urlsafe_b64encode(nonce_bytes).decode("ascii").rstrip("=")
    poll_secret = base64.urlsafe_b64encode(secrets.token_bytes(32)).decode("ascii").rstrip("=")
    nonce_hash = hashlib.sha256(nonce.encode("utf-8")).hexdigest()
    poll_secret_hash = hashlib.sha256(poll_secret.encode("utf-8")).hexdigest()

    st, _, body = _http_call(
        "POST",
        f"{base_url}/api/pair/init",
        headers={"Content-Type": "application/json"},
        body=json.dumps({"nonce_hash": nonce_hash, "poll_secret_hash": poll_secret_hash}).encode("utf-8"),
    )
    assert st == 201 and isinstance(body, dict) and body.get("ok") is True, f"pair/init failed: {st} {body}"

    poll_qs = urllib.parse.urlencode({"nonce": nonce, "secret": poll_secret})
    poll_url = f"{base_url}/api/pair/poll?{poll_qs}"

    st, _, body = _http_call("GET", poll_url)
    assert st == 202 and isinstance(body, dict) and body.get("status") == "PENDING", f"Expected 202 PENDING, got {st} {body}"

    if args.webhook_secret and args.chat_id is not None:
        update_payload = {
            "update_id": int(time.time()),
            "message": {
                "message_id": 1,
                "chat": {"id": args.chat_id, "type": "private"},
                "from": {"id": args.chat_id, "is_bot": False, "first_name": "SmokeTest"},
                "text": f"/start pair_{nonce}",
            },
        }
        st_wh, _, body_wh = _http_call(
            "POST",
            f"{base_url}/tg-webhook",
            headers={
                "Content-Type": "application/json",
                "X-Telegram-Bot-Api-Secret-Token": args.webhook_secret,
            },
            body=json.dumps(update_payload).encode("utf-8"),
        )
        assert st_wh == 200, f"Simulated /tg-webhook /start failed: {st_wh} {body_wh}"
        st, _, body = _http_call("GET", poll_url)
    else:
        bot_name = args.bot_username.lstrip("@")
        print(
            f"Open https://t.me/{bot_name}?start=pair_{nonce} and tap Start within {args.pair_timeout_sec}s...",
            file=sys.stderr,
        )
        deadline = time.time() + args.pair_timeout_sec
        while time.time() < deadline:
            st, _, body = _http_call("GET", poll_url)
            if st == 200:
                break
            if st != 202:
                raise AssertionError(f"Unexpected poll status {st}: {body}")
            time.sleep(2.0)

    assert st == 200 and isinstance(body, dict) and body.get("status") == "PAIRED", f"Pairing did not complete: {st} {body}"
    device_token = body.get("device_token")
    assert isinstance(device_token, str) and len(device_token) >= 16, "Missing device_token"

    # Replay poll must be rejected with 410
    st_replay, _, body_replay = _http_call("GET", poll_url)
    assert st_replay == 410, f"Expected 410 on poll replay, got {st_replay} {body_replay}"
    results["checks"]["pairing_and_replay_reject"] = {
        "init_status": 201,
        "pending_status": 202,
        "paired_status": 200,
        "replay_status": st_replay,
        "device_token_redacted": True,
    }

    # Check 4: Cache-miss multipart upload (.m4a + JPEG)
    audio_bytes = Path(args.audio_file).read_bytes() if args.audio_file else build_minimal_m4a()
    unique_suffix = secrets.token_hex(8)
    track_key = hashlib.sha256(f"smoke_artist|smoke_track_{unique_suffix}|".encode("utf-8")).hexdigest()
    idem_upload = f"smoke:{unique_suffix}:upload"
    content_type, multipart_body = _build_multipart(audio_bytes, MINIMAL_JPEG_BYTES)

    st, _, body = _http_call(
        "POST",
        f"{base_url}/api/deliver-upload",
        headers={
            "Authorization": f"Bearer {device_token}",
            "Content-Type": content_type,
            "X-Track-Key": track_key,
            "X-Idempotency-Key": idem_upload,
            "X-Track-Title": urllib.parse.quote("Smoke Test Track"),
            "X-Track-Performer": urllib.parse.quote("Catch Smoke"),
            "X-Track-Duration": "1",
            "X-Has-Thumbnail": "true",
        },
        body=multipart_body,
    )
    assert st == 200 and isinstance(body, dict) and body.get("status") == "DELIVERED", f"deliver-upload failed: {st} {body}"
    assert body.get("cache_hit") is False, f"Expected cache_hit=false on first upload: {body}"
    assert body.get("file_id"), f"Missing file_id in deliver-upload response: {body}"
    results["checks"]["deliver_upload_miss"] = {
        "status": st,
        "cache_hit": body.get("cache_hit"),
        "message_id": body.get("message_id"),
        "has_file_id": bool(body.get("file_id")),
    }

    # Check 5: Cache-hit deliver-check
    idem_check = f"smoke:{unique_suffix}:check"
    st, _, body = _http_call(
        "POST",
        f"{base_url}/api/deliver-check",
        headers={
            "Authorization": f"Bearer {device_token}",
            "Content-Type": "application/json",
        },
        body=json.dumps({
            "track_key": track_key,
            "idempotency_key": idem_check,
            "title": "Smoke Test Track",
            "performer": "Catch Smoke",
            "duration_sec": 1,
        }).encode("utf-8"),
    )
    assert st == 200 and isinstance(body, dict) and body.get("status") == "DELIVERED", f"deliver-check failed: {st} {body}"
    assert body.get("cache_hit") is True, f"Expected cache_hit=true on second check: {body}"
    results["checks"]["deliver_check_hit"] = {
        "status": st,
        "cache_hit": body.get("cache_hit"),
        "message_id": body.get("message_id"),
    }

    results["all_passed"] = True
    return results


def main() -> int:
    parser = argparse.ArgumentParser(description="Live smoke test for Catch Telegram Relay Worker.")
    parser.add_argument("--base-url", required=True, help="Worker base URL (custom domain)")
    parser.add_argument("--bot-username", default="CatchMusicBot", help="Bot username for interactive pairing prompt")
    parser.add_argument("--webhook-secret", default=os.environ.get("CATCH_WEBHOOK_SECRET", ""), help="Optional webhook secret (or CATCH_WEBHOOK_SECRET env) for non-interactive /tg-webhook simulation")
    parser.add_argument("--chat-id", type=int, default=None, help="Optional Telegram chat_id for non-interactive /tg-webhook simulation")
    parser.add_argument("--audio-file", default="", help="Optional path to a real .m4a file")
    parser.add_argument("--pair-timeout-sec", type=int, default=90, help="Interactive pairing wait timeout")
    args = parser.parse_args()

    try:
        summary = run_smoke(args)
        print(json.dumps(summary, indent=2))
        return 0
    except Exception as exc:
        print(json.dumps({"all_passed": False, "error": str(exc)}, indent=2))
        return 1


if __name__ == "__main__":
    sys.exit(main())
