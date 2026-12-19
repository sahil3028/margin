import { createParser } from "eventsource-parser";
import {
  apiErrorFromResponse,
  expireAuthSession,
  getAccessToken,
  refreshAccessTokenForRetry,
  apiUrl,
} from "@/lib/api";
import type {
  AiDoneEvent,
  AiErrorEvent,
  AiResponseHeaders,
  AiSourcesEvent,
  AiTokenEvent,
  AiVerdictEvent,
} from "@/lib/types";

export interface AuthenticatedSseHandlers {
  onSources?: (payload: AiSourcesEvent) => void;
  onToken?: (payload: AiTokenEvent) => void;
  onVerdict?: (payload: AiVerdictEvent) => void;
  onDone?: (payload: AiDoneEvent) => void;
  onError?: (payload: AiErrorEvent) => void;
  onHeaders?: (headers: AiResponseHeaders) => void;
}

function responseHeaders(response: Response): AiResponseHeaders {
  const limit = response.headers.get("X-RateLimit-Limit");
  const remaining = response.headers.get("X-RateLimit-Remaining");
  return {
    rateLimitLimit: limit === null ? null : Number.isFinite(Number(limit)) ? Number(limit) : null,
    rateLimitRemaining: remaining === null ? null : Number.isFinite(Number(remaining)) ? Number(remaining) : null,
    traceId: response.headers.get("X-Trace-Id"),
  };
}

function isAbort(error: unknown): boolean {
  return error instanceof Error && error.name === "AbortError";
}

/** Posts an authenticated request and dispatches the API's named SSE frames. */
export async function streamAuthenticatedSse<TBody>(
  path: string,
  body: TBody,
  handlers: AuthenticatedSseHandlers,
  signal?: AbortSignal,
): Promise<void> {
  if (signal?.aborted) return;

  let token = getAccessToken();
  if (!token) {
    const session = await refreshAccessTokenForRetry();
    token = session?.accessToken ?? null;
    if (!token) {
      expireAuthSession();
      throw new Error("Your session has expired. Sign in again to continue.");
    }
  }

  const send = (accessToken: string) => fetch(apiUrl(path), {
    method: "POST",
    credentials: "include",
    signal,
    headers: {
      Authorization: `Bearer ${accessToken}`,
      "Content-Type": "application/json",
      Accept: "text/event-stream",
    },
    body: JSON.stringify(body),
  });

  let response: Response;
  try {
    response = await send(token);
  } catch (error) {
    if (isAbort(error) || signal?.aborted) return;
    throw error;
  }

  if (response.status === 401) {
    const session = await refreshAccessTokenForRetry();
    if (!session) {
      expireAuthSession();
      throw await apiErrorFromResponse(response);
    }
    try {
      response = await send(session.accessToken);
    } catch (error) {
      if (isAbort(error) || signal?.aborted) return;
      throw error;
    }
    if (response.status === 401) expireAuthSession();
  }
  if (!response.ok) throw await apiErrorFromResponse(response);
  handlers.onHeaders?.(responseHeaders(response));

  if (!response.body) throw new Error("The AI stream did not include a response body.");
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  const parser = createParser({
    onEvent(event) {
      if (!event.data) return;
      try {
        const data: unknown = JSON.parse(event.data);
        switch (event.event) {
          case "sources": handlers.onSources?.(data as AiSourcesEvent); break;
          case "token": handlers.onToken?.(data as AiTokenEvent); break;
          case "verdict": handlers.onVerdict?.(data as AiVerdictEvent); break;
          case "done": handlers.onDone?.(data as AiDoneEvent); break;
          case "error": handlers.onError?.(data as AiErrorEvent); break;
          default: break;
        }
      } catch {
        handlers.onError?.({ message: "The AI stream contained an unreadable event." });
      }
    },
  });
  const cancelReader = () => { void reader.cancel().catch(() => undefined); };
  signal?.addEventListener("abort", cancelReader, { once: true });
  try {
    while (!signal?.aborted) {
      const { done, value } = await reader.read();
      if (done) break;
      parser.feed(decoder.decode(value, { stream: true }));
    }
    if (!signal?.aborted) parser.feed(decoder.decode());
  } catch (error) {
    if (!isAbort(error) && !signal?.aborted) throw error;
  } finally {
    signal?.removeEventListener("abort", cancelReader);
    reader.releaseLock();
  }
}
