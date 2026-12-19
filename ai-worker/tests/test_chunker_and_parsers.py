from __future__ import annotations

import io

import pymupdf as fitz
import pytest
from app.ingestion.chunker import chunk_pages
from app.ingestion.parsers import ParsedPage, PermanentIngestionError, parse_document
from docx import Document


def _pdf_bytes(texts: list[str], *, password: str | None = None) -> bytes:
    document = fitz.open()
    for text in texts:
        page = document.new_page()
        page.insert_text((72, 72), text)
    options: dict[str, object] = {}
    if password:
        options.update(
            {
                "encryption": fitz.PDF_ENCRYPT_AES_256,
                "owner_pw": "owner-test",
                "user_pw": password,
            }
        )
    return document.tobytes(**options)


def _docx_bytes() -> bytes:
    document = Document()
    document.add_paragraph("Algebra is a way to describe relationships between quantities.")
    table = document.add_table(rows=1, cols=2)
    table.cell(0, 0).text = "Input"
    table.cell(0, 1).text = "Output"
    output = io.BytesIO()
    document.save(output)
    return output.getvalue()


@pytest.mark.asyncio
async def test_extracts_pdf_pages_docx_tables_and_utf8_text() -> None:
    pdf = await parse_document(
        _pdf_bytes(["First page: a vector has magnitude and direction.", "Second page: slope is rise over run."]),
        "application/pdf",
        "lesson.pdf",
        mock_llm=True,
    )
    assert pdf.page_count == 2
    assert [page.page_number for page in pdf.pages] == [1, 2]
    assert "magnitude and direction" in pdf.pages[0].text

    docx = await parse_document(
        _docx_bytes(),
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "lesson.docx",
        mock_llm=True,
    )
    assert docx.page_count is None
    assert "relationships between quantities" in docx.pages[0].text
    assert "Input | Output" in docx.pages[0].text

    text = await parse_document(
        b"# Notes\n\nA paragraph about fractions.",
        "text/markdown",
        "notes.md",
        mock_llm=True,
    )
    assert text.pages[0].page_number is None
    assert "fractions" in text.pages[0].text


@pytest.mark.asyncio
async def test_rejects_encrypted_or_corrupt_pdfs_and_invalid_utf8() -> None:
    with pytest.raises(PermanentIngestionError, match="Encrypted"):
        await parse_document(
            _pdf_bytes(["private"], password="secret"),
            "application/pdf",
            "encrypted.pdf",
            mock_llm=True,
        )
    with pytest.raises(PermanentIngestionError, match="unreadable"):
        await parse_document(b"%PDF-not-a-document", "application/pdf", "bad.pdf", mock_llm=True)
    with pytest.raises(PermanentIngestionError, match="UTF-8"):
        await parse_document(b"bad:\xff", "text/plain", "bad.txt", mock_llm=True)


def test_chunker_preserves_pages_and_overlaps_at_word_boundaries() -> None:
    words = [f"concept{number}" for number in range(90)]
    text = " ".join(words) + ". Second sentence explains why the concepts connect."
    chunks = chunk_pages([ParsedPage(7, text), ParsedPage(8, "A second page stays separate.")], 150, 30)

    assert len(chunks) >= 3
    assert all(len(chunk.content) <= 150 for chunk in chunks)
    assert [chunk.page_number for chunk in chunks if chunk.page_number == 8] == [8]
    first_words = chunks[0].content.split()
    second_words = chunks[1].content.split()
    assert set(first_words[-4:]).intersection(second_words[:6])
    assert all(chunk.token_count > 0 for chunk in chunks)


@pytest.mark.asyncio
async def test_mock_image_parser_returns_filename_and_dimensions() -> None:
    png_header = b"\x89PNG\r\n\x1a\n\x00\x00\x00\x0dIHDR\x00\x00\x00\x20\x00\x00\x00\x10"
    parsed = await parse_document(
        png_header,
        "image/png",
        "diagram.png",
        mock_llm=True,
    )
    assert parsed.page_count == 1
    assert parsed.pages[0].page_number == 1
    assert "diagram.png" in parsed.pages[0].text
    assert "32 x 16 pixels" in parsed.pages[0].text

