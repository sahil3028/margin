"""Paragraph and sentence aware semantic chunking with page metadata."""

from __future__ import annotations

import re
from dataclasses import dataclass

from app.ingestion.parsers import ParsedPage

PARAGRAPH_RE = re.compile(r"\n\s*\n+")
SENTENCE_RE = re.compile(r"(?<=[.!?])\s+(?=[A-Z0-9\"'“‘(])")
WORD_RE = re.compile(r"\S+")
TOKEN_RE = re.compile(r"\w+|[^\w\s]", re.UNICODE)


@dataclass(frozen=True, slots=True)
class DocumentChunk:
    chunk_index: int
    page_number: int | None
    content: str
    token_count: int


def chunk_pages(
    pages: list[ParsedPage], target_chars: int = 1400, overlap_chars: int = 200
) -> list[DocumentChunk]:
    if target_chars < 1 or overlap_chars < 0 or overlap_chars >= target_chars:
        raise ValueError("Chunk target must be positive and overlap smaller than target")
    chunks: list[DocumentChunk] = []
    for page in pages:
        for text in _chunk_page(page.text, target_chars, overlap_chars):
            content = text.strip()
            if content:
                chunks.append(
                    DocumentChunk(
                        chunk_index=len(chunks),
                        page_number=page.page_number,
                        content=content,
                        token_count=len(TOKEN_RE.findall(content)),
                    )
                )
    return chunks


def _chunk_page(text: str, target_chars: int, overlap_chars: int) -> list[str]:
    normalized = text.replace("\r\n", "\n").replace("\r", "\n").strip()
    if not normalized:
        return []
    units: list[str] = []
    for paragraph in PARAGRAPH_RE.split(normalized):
        clean = paragraph.strip()
        if not clean:
            continue
        sentences = SENTENCE_RE.split(clean)
        for sentence in sentences:
            sentence = sentence.strip()
            if sentence:
                units.extend(_split_long_unit(sentence, target_chars))

    output: list[str] = []
    current = ""
    for unit in units:
        candidate = f"{current}\n\n{unit}" if current else unit
        if len(candidate) <= target_chars:
            current = candidate
            continue
        if current:
            output.append(current)
        overlap = _tail_at_word_boundary(current, overlap_chars) if current else ""
        combined = f"{overlap}\n\n{unit}" if overlap else unit
        pieces = _split_long_unit(combined, target_chars)
        output.extend(pieces[:-1])
        current = pieces[-1]
    if current:
        output.append(current)
    return output


def _split_long_unit(text: str, maximum: int) -> list[str]:
    if len(text) <= maximum:
        return [text]
    words = WORD_RE.findall(text)
    pieces: list[str] = []
    current = ""
    for word in words:
        if len(word) > maximum:
            if current:
                pieces.append(current)
                current = ""
            # Only an unbroken token can reach this path; splitting it is unavoidable.
            pieces.extend(word[index : index + maximum] for index in range(0, len(word), maximum))
            continue
        candidate = f"{current} {word}" if current else word
        if len(candidate) <= maximum:
            current = candidate
        else:
            pieces.append(current)
            current = word
    if current:
        pieces.append(current)
    return pieces


def _tail_at_word_boundary(text: str, maximum: int) -> str:
    if not text or maximum <= 0:
        return ""
    tail = text[-maximum:]
    first_space = tail.find(" ")
    if first_space >= 0:
        tail = tail[first_space + 1 :]
    return tail.strip()

