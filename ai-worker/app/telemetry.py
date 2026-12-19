"""Optional OpenTelemetry setup and the worker's explicit tracer."""

from __future__ import annotations

from fastapi import FastAPI
from opentelemetry import trace
from opentelemetry.sdk.resources import Resource
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import BatchSpanProcessor

SERVICE_NAME = "margin-ai-worker"
_TRACER = trace.get_tracer(SERVICE_NAME)


def configure_telemetry(application: FastAPI, *, enabled: bool, endpoint: str) -> None:
    if not enabled:
        return

    provider = trace.get_tracer_provider()
    if not isinstance(provider, TracerProvider):
        provider = TracerProvider(resource=Resource.create({"service.name": SERVICE_NAME}))
        exporter_endpoint = f"{endpoint.rstrip('/')}/v1/traces"
        from opentelemetry.exporter.otlp.proto.http.trace_exporter import OTLPSpanExporter

        provider.add_span_processor(
            BatchSpanProcessor(OTLPSpanExporter(endpoint=exporter_endpoint, timeout=2))
        )
        trace.set_tracer_provider(provider)

    from opentelemetry.instrumentation.fastapi import FastAPIInstrumentor

    FastAPIInstrumentor.instrument_app(application, tracer_provider=provider)


def get_tracer() -> trace.Tracer:
    return _TRACER
