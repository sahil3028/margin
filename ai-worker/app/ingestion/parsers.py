"""Safe in-memory parsers for supported uploaded document types."""

from __future__ import annotations

import asyncio
import io
import re
import struct
from dataclasses import dataclass
from typing import Any, Protocol
from zipfile import BadZipFile, ZipFile

import pymupdf as fitz
from docx import Document

PDF = "application/pdf"
DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
TEXT_TYPES = {"text/plain", "text/markdown"}
IMAGE_TYPES = {"image/jpeg", "image/png"}


class PermanentIngestionError(ValueError):
    """A document is not parseable and should be sent directly to the DLQ."""


class ImageCaptioner(Protocol):
    async def describe_image(self, image_bytes: bytes, mime_type: str, filename: str) -> str: ...


@dataclass(frozen=True, slots=True)
class ParsedPage:
    page_number: int | None
    text: str


@dataclass(frozen=True, slots=True)
class ParsedDocument:
    pages: list[ParsedPage]
    page_count: int | None


async def parse_document(
    data: bytes,
    content_type: str,
    filename: str,
    *,
    mock_llm: bool,
    captioner: ImageCaptioner | None = None,
) -> ParsedDocument:
    if not data:
        raise PermanentIngestionError("The uploaded document is empty.")
    normalized_type = content_type.strip().lower()
    if normalized_type == PDF:
        return await asyncio.to_thread(_parse_pdf, data)
    if normalized_type == DOCX:
        return await asyncio.to_thread(_parse_docx, data)
    if normalized_type in TEXT_TYPES:
        return await asyncio.to_thread(_parse_text, data)
    if normalized_type in IMAGE_TYPES:
        width, height = await asyncio.to_thread(image_dimensions, data, normalized_type)
        if mock_llm:
            caption = f"Reference image: {filename} ({width} x {height} pixels)."
        elif captioner is not None:
            caption = await captioner.describe_image(data, normalized_type, filename)
        else:
            raise RuntimeError("Image transcription requires a configured Gemini image captioner")
        return ParsedDocument([ParsedPage(1, caption)], 1)
    raise PermanentIngestionError(f"Unsupported document content type: {normalized_type}")


def _parse_text(data: bytes) -> ParsedDocument:
    try:
        text = data.decode("utf-8-sig", errors="strict")
    except UnicodeDecodeError as exc:
        raise PermanentIngestionError("The text document is not valid UTF-8.") from exc
    if "\x00" in text:
        raise PermanentIngestionError("The text document contains NUL bytes.")
    return ParsedDocument([ParsedPage(None, text)], None)


def _parse_pdf(data: bytes) -> ParsedDocument:
    try:
        open_pdf: Any = fitz.open
        with open_pdf(stream=data, filetype="pdf") as pdf:
            if pdf.is_encrypted or pdf.needs_pass:
                raise PermanentIngestionError("Encrypted PDFs are not supported.")
            pages = [ParsedPage(index + 1, page.get_text("text")) for index, page in enumerate(pdf)]
            return ParsedDocument(pages, len(pages))
    except PermanentIngestionError:
        raise
    except Exception as exc:
        raise PermanentIngestionError("The PDF is unreadable or corrupt.") from exc


def _parse_docx(data: bytes) -> ParsedDocument:
    _validate_docx_archive(data)
    try:
        document = Document(io.BytesIO(data))
    except Exception as exc:
        raise PermanentIngestionError("The DOCX document is unreadable or corrupt.") from exc
    blocks: list[str] = [paragraph.text.strip() for paragraph in document.paragraphs if paragraph.text.strip()]
    for table in document.tables:
        for row in table.rows:
            cells = [re.sub(r"\s+", " ", cell.text).strip() for cell in row.cells]
            row_text = " | ".join(cell for cell in cells if cell)
            if row_text:
                blocks.append(row_text)
    return ParsedDocument([ParsedPage(None, "\n\n".join(blocks))], None)


def _validate_docx_archive(data: bytes) -> None:
    try:
        with ZipFile(io.BytesIO(data)) as archive:
            entries = archive.infolist()
            if len(entries) > 10_000 or sum(entry.file_size for entry in entries) > 100 * 1024 * 1024:
                raise PermanentIngestionError("The DOCX archive exceeds safe extraction limits.")
            names = {entry.filename for entry in entries}
            if "[Content_Types].xml" not in names or "word/document.xml" not in names:
                raise PermanentIngestionError("The ZIP archive is not a valid DOCX document.")
    except PermanentIngestionError:
        raise
    except (BadZipFile, OSError) as exc:
        raise PermanentIngestionError("The DOCX document is unreadable or corrupt.") from exc


def image_dimensions(data: bytes, content_type: str) -> tuple[int, int]:
    if content_type == "image/png":
        if len(data) < 24 or data[:8] != b"\x89PNG\r\n\x1a\n" or data[12:16] != b"IHDR":
            raise PermanentIngestionError("The PNG image is corrupt or unreadable.")
        width, height = struct.unpack(">II", data[16:24])
        return _valid_dimensions(width, height)
    if data[:3] != b"\xff\xd8\xff":
        raise PermanentIngestionError("The JPEG image is corrupt or unreadable.")
    offset = 2
    while offset + 4 <= len(data):
        if data[offset] != 0xFF:
            offset += 1
            continue
        marker = data[offset + 1]
        offset += 2
        if marker in {0xD8, 0xD9} or 0xD0 <= marker <= 0xD7:
            continue
        if offset + 2 > len(data):
            break
        segment_length = int.from_bytes(data[offset : offset + 2], "big")
        if segment_length < 2 or offset + segment_length > len(data):
            break
        if marker in {0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF}:
            if segment_length < 7:
                break
            height, width = struct.unpack(">HH", data[offset + 3 : offset + 7])
            return _valid_dimensions(width, height)
        offset += segment_length
    raise PermanentIngestionError("The JPEG image dimensions could not be read.")


def _valid_dimensions(width: int, height: int) -> tuple[int, int]:
    if width <= 0 or height <= 0 or width * height > 40_000_000:
        raise PermanentIngestionError("The image dimensions are outside the allowed range.")
    return width, height

