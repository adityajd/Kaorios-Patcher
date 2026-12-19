#!/usr/bin/env python3
"""Upload a single artifact file to Telegram via the Bot API (sendDocument).

Pure Python 3 standard library implementation designed for CI release delivery.
By default sends strictly the file with no caption or extra fields.
"""

from __future__ import annotations

import argparse
import http.client
import json
import os
from pathlib import Path
import re
import ssl
import sys
import time
import uuid

MAX_TELEGRAM_FILE_BYTES = 50 * 1024 * 1024
CHUNK_SIZE = 256 * 1024
MAX_ATTEMPTS = 3
MAX_RETRY_AFTER_SECONDS = 60
TELEGRAM_API_HOST = "api.telegram.org"


def scrub_token(message: str, token: str) -> str:
    """Remove any accidental occurrence of the bot token from error output."""
    if not token:
        return message
    return message.replace(token, "***")


def sanitize_filename(name: str) -> str:
    """Strip directory prefixes, CR/LF, quotes, and control chars from an upload name."""
    leaf = name.replace("\\", "/").rsplit("/", 1)[-1]
    cleaned = re.sub(r'[\x00-\x1f\x7f"\\]', "", leaf).strip()
    if not cleaned or cleaned in {".", ".."}:
        raise ValueError(f"Invalid upload filename: {name!r}")
    return cleaned


def content_type_for_filename(filename: str) -> str:
    if filename.lower().endswith(".apk"):
        return "application/vnd.android.package-archive"
    return "application/octet-stream"


def validate_file(path: Path) -> int:
    """Return file size in bytes after enforcing existence, non-empty, and 50 MiB limit."""
    if not path.is_file():
        raise FileNotFoundError(f"File not found: {path}")
    size = path.stat().st_size
    if size <= 0:
        raise ValueError(f"File is empty: {path}")
    if size > MAX_TELEGRAM_FILE_BYTES:
        raise ValueError(
            f"File exceeds Telegram Bot API 50 MiB limit ({size} > {MAX_TELEGRAM_FILE_BYTES}): {path}"
        )
    return size


def build_multipart_envelope(
    *,
    chat_id: str,
    upload_name: str,
    boundary: str,
    thread_id: str | None = None,
    caption: str | None = None,
) -> tuple[bytes, bytes]:
    """Build multipart/form-data prefix and suffix bytes surrounding the raw file body."""
    parts: list[bytes] = []

    def add_text_field(field_name: str, value: str) -> None:
        parts.append(
            (
                f"--{boundary}\r\n"
                f'Content-Disposition: form-data; name="{field_name}"\r\n'
                f"\r\n"
                f"{value}\r\n"
            ).encode("utf-8")
        )

    add_text_field("chat_id", chat_id)
    if thread_id:
        add_text_field("message_thread_id", thread_id)
    if caption:
        add_text_field("caption", caption)

    mime = content_type_for_filename(upload_name)
    parts.append(
        (
            f"--{boundary}\r\n"
            f'Content-Disposition: form-data; name="document"; filename="{upload_name}"\r\n'
            f"Content-Type: {mime}\r\n"
            f"\r\n"
        ).encode("utf-8")
    )

    prefix = b"".join(parts)
    suffix = f"\r\n--{boundary}--\r\n".encode("utf-8")
    return prefix, suffix


def _extract_retry_after(body_text: str) -> int | None:
    try:
        payload = json.loads(body_text)
    except (ValueError, TypeError):
        return None
    if not isinstance(payload, dict):
        return None
    params = payload.get("parameters")
    if isinstance(params, dict):
        retry_after = params.get("retry_after")
        if isinstance(retry_after, (int, float)) and retry_after > 0:
            return min(int(retry_after), MAX_RETRY_AFTER_SECONDS)
    return None


def send_document(
    *,
    token: str,
    chat_id: str,
    file_path: Path,
    upload_name: str,
    thread_id: str | None = None,
    caption: str | None = None,
    timeout: int = 180,
) -> dict:
    """Stream a single document to api.telegram.org/bot<token>/sendDocument with retries."""
    file_size = validate_file(file_path)
    safe_name = sanitize_filename(upload_name)
    boundary = f"kaorios-{uuid.uuid4().hex}"
    prefix, suffix = build_multipart_envelope(
        chat_id=chat_id,
        upload_name=safe_name,
        boundary=boundary,
        thread_id=thread_id,
        caption=caption,
    )
    content_length = len(prefix) + file_size + len(suffix)
    request_path = f"/bot{token}/sendDocument"
    headers = {
        "Content-Type": f"multipart/form-data; boundary={boundary}",
        "Content-Length": str(content_length),
        "User-Agent": "KaoriosCI-TelegramUploader/1.0",
    }

    last_error = "unknown error"
    ssl_ctx = ssl.create_default_context()

    for attempt in range(1, MAX_ATTEMPTS + 1):
        conn: http.client.HTTPSConnection | None = None
        try:
            conn = http.client.HTTPSConnection(
                TELEGRAM_API_HOST, port=443, timeout=timeout, context=ssl_ctx
            )
            conn.putrequest("POST", request_path)
            for k, v in headers.items():
                conn.putheader(k, v)
            conn.endheaders()

            conn.send(prefix)
            with file_path.open("rb") as fp:
                while True:
                    chunk = fp.read(CHUNK_SIZE)
                    if not chunk:
                        break
                    conn.send(chunk)
            conn.send(suffix)

            resp = conn.getresponse()
            status = resp.status
            raw_body = resp.read().decode("utf-8", errors="replace")
        except (OSError, http.client.HTTPException) as exc:
            last_error = scrub_token(f"network error ({type(exc).__name__}): {exc}", token)
            if attempt < MAX_ATTEMPTS:
                time.sleep(min(2 * attempt, 10))
                continue
            raise RuntimeError(last_error) from None
        finally:
            if conn is not None:
                conn.close()

        if status == 429:
            retry_after = _extract_retry_after(raw_body) or (2 * attempt)
            last_error = scrub_token(f"Telegram HTTP 429: {raw_body[:300]}", token)
            if attempt < MAX_ATTEMPTS:
                time.sleep(min(retry_after, MAX_RETRY_AFTER_SECONDS))
                continue
            raise RuntimeError(last_error)

        if status >= 500:
            last_error = scrub_token(f"Telegram HTTP {status}: {raw_body[:300]}", token)
            if attempt < MAX_ATTEMPTS:
                time.sleep(min(2 * attempt, 10))
                continue
            raise RuntimeError(last_error)

        try:
            data = json.loads(raw_body)
        except ValueError:
            raise RuntimeError(
                scrub_token(f"Telegram HTTP {status} returned non-JSON: {raw_body[:300]}", token)
            ) from None

        if status != 200 or not isinstance(data, dict) or data.get("ok") is not True:
            desc = data.get("description", raw_body[:300]) if isinstance(data, dict) else raw_body[:300]
            raise RuntimeError(scrub_token(f"Telegram API error (HTTP {status}): {desc}", token))

        return data

    raise RuntimeError(last_error)


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Upload a single file to Telegram via Bot API.")
    parser.add_argument("--file", required=True, help="Path to the file to upload.")
    parser.add_argument("--filename", default=None, help="Override uploaded filename.")
    parser.add_argument("--caption", default=None, help="Optional caption (omitted by default).")
    parser.add_argument("--token", default=None, help="Override TELEGRAM_BOT_TOKEN env var.")
    parser.add_argument("--chat-id", default=None, help="Override TELEGRAM_CHAT_ID env var.")
    parser.add_argument("--thread-id", default=None, help="Override TELEGRAM_THREAD_ID env var.")
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    token = (args.token if args.token is not None else os.environ.get("TELEGRAM_BOT_TOKEN", "")).strip()
    chat_id = (args.chat_id if args.chat_id is not None else os.environ.get("TELEGRAM_CHAT_ID", "")).strip()
    thread_id = (args.thread_id if args.thread_id is not None else os.environ.get("TELEGRAM_THREAD_ID", "")).strip() or None
    caption = args.caption if args.caption else None

    if not token or not chat_id:
        print("Telegram upload skipped: TELEGRAM_BOT_TOKEN or TELEGRAM_CHAT_ID not set.")
        return 0

    file_path = Path(args.file)
    try:
        file_size = validate_file(file_path)
        upload_name = sanitize_filename(args.filename if args.filename else file_path.name)
        resp = send_document(
            token=token,
            chat_id=chat_id,
            file_path=file_path,
            upload_name=upload_name,
            thread_id=thread_id,
            caption=caption,
        )
    except Exception as exc:
        print(f"Telegram upload failed: {scrub_token(str(exc), token)}", file=sys.stderr)
        return 1

    msg_id = None
    result = resp.get("result")
    if isinstance(result, dict):
        msg_id = result.get("message_id")
    print(f"Uploaded {upload_name} ({file_size} bytes) to Telegram (message_id={msg_id}).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
