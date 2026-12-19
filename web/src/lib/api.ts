import type { AuthResponse, ProblemDetail, QueuedAiReviewResponse } from "@/lib/types";

const apiBaseUrl = (process.env.NEXT_PUBLIC_API_BASE_URL ?? "").replace(/\/$/, "");
let accessToken: string | null = null;
let refreshInFlight: Promise<AuthResponse | null> | null = null;

export class ApiError extends Error {
  readonly status: number;
  readonly title: string;
  readonly fields: Record<string, string>;
  readonly retryAfterSeconds: number | null;
  readonly rateLimitLimit: number | null;
  readonly rateLimitRemaining: number | null;
  readonly traceId: string | null;

  constructor(status: number, problem: ProblemDetail, headers?: Headers) {
    super(problem.detail || problem.title || `Request failed (${status})`);
    this.name = "ApiError";
    this.status = status;
    this.title = problem.title || "Request failed";
    this.fields = problem.errors ?? {};
    this.retryAfterSeconds = parseRetryAfter(headers?.get("Retry-After") ?? null);
    this.rateLimitLimit = parseNumberHeader(headers?.get("X-RateLimit-Limit") ?? null);
    this.rateLimitRemaining = parseNumberHeader(headers?.get("X-RateLimit-Remaining") ?? null);
    this.traceId = headers?.get("X-Trace-Id") ?? null;
  }
}

function parseNumberHeader(value: string | null): number | null {
  if (value === null) return null;
  const parsed = Number(value);
  return Number.isFinite(parsed) ? parsed : null;
}

function parseRetryAfter(value: string | null): number | null {
  if (value === null) return null;
  const seconds = Number(value);
  if (Number.isFinite(seconds)) return Math.max(0, Math.ceil(seconds));
  const date = Date.parse(value);
  return Number.isNaN(date) ? null : Math.max(0, Math.ceil((date - Date.now()) / 1000));
}

export function describeApiError(error: ApiError): string {
  const fieldDetails = Object.entries(error.fields).map(([field, detail]) => `${field}: ${detail}`).join(" · ");
  const primary = error.message && error.message !== error.title ? `${error.title}: ${error.message}` : error.title;
  return fieldDetails ? `${primary} (${fieldDetails})` : primary;
}

export function setAccessToken(token: string | null): void {
  accessToken = token;
}

export function getAccessToken(): string | null {
  return accessToken;
}

function notifyAuthExpired(): void {
  accessToken = null;
  if (typeof window !== "undefined") {
    window.dispatchEvent(new Event("margin:auth-expired"));
  }
}

export async function apiErrorFromResponse(response: Response): Promise<ApiError> {
  let body: ProblemDetail = {};
  try {
    body = (await response.json()) as ProblemDetail;
  } catch {
    body = { title: response.statusText };
  }
  return new ApiError(response.status, body, response.headers);
}

async function refreshAccessToken(): Promise<AuthResponse | null> {
  if (!refreshInFlight) {
    refreshInFlight = (async () => {
      try {
        const response = await fetch(`${apiBaseUrl}/api/v1/auth/refresh`, {
          method: "POST",
          credentials: "include",
          headers: { Accept: "application/json" },
        });
        if (!response.ok) return null;
        const session = (await response.json()) as AuthResponse;
        accessToken = session.accessToken;
        return session;
      } catch {
        return null;
      } finally {
        refreshInFlight = null;
      }
    })();
  }
  return refreshInFlight;
}

export async function hydrateSession(): Promise<AuthResponse | null> {
  return refreshAccessToken();
}

export async function refreshAccessTokenForRetry(): Promise<AuthResponse | null> {
  return refreshAccessToken();
}

export function expireAuthSession(): void {
  notifyAuthExpired();
}

type ApiRequestInit = RequestInit & { authenticated?: boolean };

export async function apiFetch<T>(path: string, init: ApiRequestInit = {}): Promise<T> {
  const { authenticated = true, headers: inputHeaders, ...requestInit } = init;
  const headers = new Headers(inputHeaders);
  if (requestInit.body && !headers.has("Content-Type")) headers.set("Content-Type", "application/json");
  headers.set("Accept", "application/json, application/problem+json");
  if (authenticated && accessToken) headers.set("Authorization", `Bearer ${accessToken}`);

  const send = () => fetch(`${apiBaseUrl}${path}`, {
    ...requestInit,
    headers,
    credentials: "include",
  });

  let response = await send();
  if (response.status === 401 && authenticated && !path.startsWith("/api/v1/auth/")) {
    const session = await refreshAccessToken();
    if (session) {
      headers.set("Authorization", `Bearer ${session.accessToken}`);
      response = await send();
      if (response.status === 401) notifyAuthExpired();
    } else {
      notifyAuthExpired();
    }
  }
  if (!response.ok) throw await apiErrorFromResponse(response);
  if (response.status === 204) return undefined as T;
  return (await response.json()) as T;
}

export async function authenticate(path: "/api/v1/auth/login" | "/api/v1/auth/register", body: unknown): Promise<AuthResponse> {
  const response = await fetch(`${apiBaseUrl}${path}`, {
    method: "POST",
    credentials: "include",
    headers: { "Content-Type": "application/json", Accept: "application/json, application/problem+json" },
    body: JSON.stringify(body),
  });
  if (!response.ok) throw await apiErrorFromResponse(response);
  const session = (await response.json()) as AuthResponse;
  accessToken = session.accessToken;
  return session;
}

export async function logoutRequest(): Promise<void> {
  try {
    const response = await fetch(`${apiBaseUrl}/api/v1/auth/logout`, {
      method: "POST",
      credentials: "include",
    });
    if (!response.ok && response.status !== 401) throw await apiErrorFromResponse(response);
  } finally {
    accessToken = null;
  }
}

export function apiUrl(path: string): string {
  return `${apiBaseUrl}${path}`;
}

export function triggerBatchAiReview(
  repoId: string,
  payload?: { threadIds?: string[]; onlyOpen?: boolean },
): Promise<QueuedAiReviewResponse> {
  return apiFetch<QueuedAiReviewResponse>(`/api/v1/repos/${repoId}/threads/ai-review-all`, {
    method: "POST",
    headers: { "Idempotency-Key": crypto.randomUUID() },
    body: JSON.stringify(payload ?? {}),
  });
}

export function triggerThreadAiReview(threadId: string): Promise<QueuedAiReviewResponse> {
  return apiFetch<QueuedAiReviewResponse>(`/api/v1/threads/${threadId}/ai/review-triage`, {
    method: "POST",
    headers: { "Idempotency-Key": crypto.randomUUID() },
  });
}
