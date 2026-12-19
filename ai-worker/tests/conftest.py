"""Keep unit tests independent from a local OpenTelemetry collector."""

from __future__ import annotations

import os

os.environ.setdefault("OTEL_ENABLED", "false")
