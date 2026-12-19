"use client";

import { useEffect, useRef, useState, type FormEvent } from "react";
import ReactMarkdown from "react-markdown";
import { Activity, BookOpenText, CircleAlert, Copy, Lightbulb, LoaderCircle, ShieldCheck, Square, TriangleAlert } from "lucide-react";
import { Badge, Button, Notice, textareaClass } from "@/components/ui";
import { ApiError } from "@/lib/api";
import { streamAuthenticatedSse } from "@/lib/sse";
import type { AiResponseHeaders, AiSource, AiVerdict, RepoDetail, ThreadResponse } from "@/lib/types";

const mentorPrompts = [
  "Review latest submission against rubric",
  "Check factual accuracy & citations",
  "Draft constructive feedback",
];

function policyDescription(mode: RepoDetail["studentAiMode"]) {
  switch (mode) {
    case "OFF": return "The mentor has disabled the AI assistant for this space.";
    case "CONCEPTS_ONLY": return "General explanations grounded in student-safe references.";
    case "SOCRATIC_HINTS": return "Question-led hints using student-safe sources and approved rubric guidance.";
    case "FULL_REVIEW": return "More direct feedback using student-safe sources and approved rubric guidance.";
  }
}

function SourceList({ sources, student }: { sources: AiSource[]; student: boolean }) {
  return <section aria-label={student ? "Study sources" : "Retrieved sources"} className="rounded-lg border border-line bg-white p-3">
    <div className="mb-2 flex items-center gap-2"><BookOpenText size={14} className="text-accent" /><h3 className="text-xs font-semibold">{student ? "Study sources" : "Retrieved sources"}</h3><span className="ml-auto font-mono text-[10px] text-muted">{sources.length}</span></div>
    {sources.length === 0 ? <p className="text-[11px] text-muted">No source passages were retrieved for this prompt.</p> : <ul className="space-y-2">{sources.map((source) => <li key={source.chunkId} className="flex min-w-0 items-start gap-2 rounded-md bg-[#faf9f5] px-2.5 py-2"><span className="mt-0.5 size-1.5 shrink-0 rounded-full bg-accent" /><div className="min-w-0 flex-1"><p className="truncate text-[11px] font-medium" title={source.filename}>{source.filename}</p><p className="mt-1 flex flex-wrap gap-1.5"><Badge tone={source.visibility === "STUDENT_SAFE" ? "green" : source.visibility === "RUBRIC" ? "amber" : "rose"} mono>{source.visibility}</Badge>{source.pageNumber != null ? <Badge>Page {source.pageNumber}</Badge> : null}</p></div></li>)}</ul>}
  </section>;
}

function VerdictCard({ verdict }: { verdict: AiVerdict }) {
  const tone = verdict.overallStatus === "APPROVED" ? "green" : verdict.overallStatus === "NEEDS_REVIEW" ? "amber" : "neutral";
  return <section className="rounded-lg border border-amber-200 bg-[#fffdf6] p-3.5"><div className="flex items-center justify-between gap-2"><h3 className="text-xs font-semibold">Structured rubric verdict</h3><Badge tone={tone} mono>{verdict.overallStatus}</Badge></div><div className="mt-3 space-y-2">{verdict.criteria.map((criterion, index) => <article key={`${criterion.criterion}-${index}`} className="rounded-md border border-amber-100 bg-white p-3"><div className="flex flex-wrap items-center justify-between gap-2"><p className="text-xs font-semibold">{criterion.criterion}</p><Badge tone={criterion.verdict.toLowerCase().includes("confirm") || criterion.verdict.toLowerCase().includes("review") ? "amber" : "neutral"}>{criterion.verdict}</Badge></div><p className="mt-2 text-[11px] leading-5 text-muted">{criterion.suggestion}</p>{criterion.evidence.length > 0 ? <ul className="mt-2 space-y-1">{criterion.evidence.map((item) => <li key={item.chunkId} className="border-l-2 border-amber-200 pl-2 text-[10px] leading-4 text-muted"><span className="font-mono">{item.visibility}</span> · {item.excerpt}</li>)}</ul> : null}</article>)}</div></section>;
}

export function AiPanel({ repo, thread, mentor, disabled, onInsertReply, onRefreshMessages }: {
  repo: RepoDetail;
  thread: ThreadResponse;
  mentor: boolean;
  disabled: boolean;
  onInsertReply: (text: string) => void;
  onRefreshMessages: () => Promise<unknown>;
}) {
  const [prompt, setPrompt] = useState("");
  const [includeImages, setIncludeImages] = useState(true);
  const [saveDraft, setSaveDraft] = useState(false);
  const [persistReply, setPersistReply] = useState(false);
  const [streaming, setStreaming] = useState(false);
  const [text, setText] = useState("");
  const [sources, setSources] = useState<AiSource[]>([]);
  const [verdict, setVerdict] = useState<AiVerdict | null>(null);
  const [streamError, setStreamError] = useState<string | null>(null);
  const [streamFailureStatus, setStreamFailureStatus] = useState<number | null>(null);
  const [apiError, setApiError] = useState<ApiError | null>(null);
  const [remaining, setRemaining] = useState<number | null>(null);
  const [limit, setLimit] = useState<number | null>(null);
  const [traceId, setTraceId] = useState<string | null>(null);
  const [retryAt, setRetryAt] = useState<number | null>(null);
  const [retrySeconds, setRetrySeconds] = useState(0);
  const controllerRef = useRef<AbortController | null>(null);
  const cooldown = retrySeconds > 0;
  const studentAiOff = !mentor && repo.studentAiMode === "OFF";

  useEffect(() => {
    if (retryAt === null) return;
    const tick = () => {
      const next = Math.max(0, Math.ceil((retryAt - Date.now()) / 1000));
      setRetrySeconds(next);
      if (next === 0) setRetryAt(null);
    };
    tick();
    const interval = window.setInterval(tick, 250);
    return () => window.clearInterval(interval);
  }, [retryAt]);

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const question = prompt.trim();
    if (!question || streaming || cooldown || studentAiOff || disabled) return;
    const persist = mentor ? saveDraft : persistReply;
    const path = mentor
      ? `/api/v1/threads/${thread.id}/ai/mentor-review/stream`
      : `/api/v1/threads/${thread.id}/ai/student-helper/stream`;
    const body = mentor ? { prompt: question, includeImages, saveDraft } : { question, persistReply };
    const controller = new AbortController();
    controllerRef.current = controller;
    setStreaming(true); setText(""); setSources([]); setVerdict(null); setStreamError(null); setStreamFailureStatus(null); setApiError(null);
    try {
      await streamAuthenticatedSse(path, body, {
        onHeaders: (headers: AiResponseHeaders) => { setRemaining(headers.rateLimitRemaining); setLimit(headers.rateLimitLimit); setTraceId(headers.traceId); },
        onSources: (payload) => setSources(payload.sources),
        onToken: (payload) => setText((current) => current + payload.text),
        onVerdict: (payload) => setVerdict(payload.verdict),
        onError: (payload) => { setStreamFailureStatus(payload.status ?? null); setStreamError(payload.message ?? payload.detail ?? "The AI response could not be completed."); },
        onDone: (payload) => {
          if (!payload.ok) setStreamError((current) => current ?? "The response could not be completed or saved.");
          if (payload.ok && persist) void onRefreshMessages().catch(() => setStreamError("The saved response could not be refreshed in the thread."));
        },
      }, controller.signal);
    } catch (cause) {
      if (cause instanceof ApiError) {
        setApiError(cause);
        if (cause.rateLimitRemaining !== null) setRemaining(cause.rateLimitRemaining);
        if (cause.rateLimitLimit !== null) setLimit(cause.rateLimitLimit);
        if (cause.traceId) setTraceId(cause.traceId);
        if (cause.status === 429 && cause.retryAfterSeconds !== null) {
          setRetrySeconds(cause.retryAfterSeconds);
          setRetryAt(Date.now() + cause.retryAfterSeconds * 1000);
        }
      } else if (!(cause instanceof Error && cause.name === "AbortError")) {
        setStreamError(cause instanceof Error ? cause.message : "The AI stream could not be reached.");
      }
    } finally {
      if (controllerRef.current === controller) controllerRef.current = null;
      setStreaming(false);
    }
  }

  function stop() {
    controllerRef.current?.abort();
    controllerRef.current = null;
    setStreaming(false);
  }

  function applyQuickPrompt(value: string) {
    setPrompt(value);
  }

  return <section className="overflow-hidden rounded-xl border border-line bg-surface">
    <div className="border-b border-line bg-[#faf9f5] px-4 py-4 sm:px-5"><div className="flex items-start justify-between gap-2"><div><div className="flex flex-wrap items-center gap-2"><span className={`grid size-8 place-items-center rounded-lg ${mentor ? "bg-[#e9efe9] text-accent" : "bg-indigo-50 text-indigo-800"}`}>{mentor ? <Activity size={16} /> : <Lightbulb size={16} />}</span><h2 className="text-sm font-semibold">{mentor ? "Mentor Copilot" : "Student Helper"}</h2></div><p className="mt-2 text-[11px] leading-5 text-muted">{mentor ? "Full rubric & solution access · private to reviewers" : policyDescription(repo.studentAiMode)}</p></div><Badge tone={mentor ? "amber" : repo.studentAiMode === "OFF" ? "neutral" : "blue"} mono>{mentor ? "MENTOR" : repo.studentAiMode}</Badge></div>
      {remaining !== null ? <div className="mt-3 flex items-center gap-2 text-[10px] text-muted"><span>AI rate limit</span><span className="font-mono font-semibold text-ink">{remaining}{limit === null ? "" : ` / ${limit} remaining`}</span></div> : null}
    </div>

    <div className="space-y-3 p-3.5 sm:p-4">
      {disabled ? <Notice tone="info"><span className="font-semibold">This thread is closed.</span> Reopen it to continue a review or ask the assistant.</Notice> : null}
      {!mentor && studentAiOff ? <Notice tone="info"><span className="font-semibold">The mentor has disabled the AI assistant for this space.</span> The submission thread remains available for manual feedback.</Notice> : null}
      {apiError?.status === 429 ? <Notice tone="info"><span className="font-semibold">AI request limit reached.</span> {retrySeconds > 0 ? `Try again in ${retrySeconds}s.` : "You can try again now."}</Notice> : null}
      {apiError?.status === 503 || streamFailureStatus === 503 ? <div className="rounded-lg border border-rose-200 bg-rose-50 p-3.5 text-sm text-rose-950"><div className="flex items-start gap-2"><TriangleAlert size={16} className="mt-0.5 shrink-0" /><div><p className="font-semibold">AI assistant is temporarily unavailable.</p><p className="mt-1 text-xs leading-5">The AI circuit breaker is open. Core submission chat, uploads, and manual reviews continue working normally.</p>{apiError?.traceId || traceId ? <p className="mt-2 font-mono text-[10px]">Trace ID: {apiError?.traceId ?? traceId}</p> : null}</div></div></div> : null}
      {apiError && apiError.status !== 429 && apiError.status !== 503 ? <Notice>{apiError.title}: {apiError.message}{apiError.traceId ? <span className="ml-2 font-mono text-[10px]">Trace {apiError.traceId}</span> : null}</Notice> : null}
      {streamError ? <Notice>{streamError}</Notice> : null}

      {mentor ? <div className="flex flex-wrap gap-1.5">{mentorPrompts.map((item) => <button key={item} type="button" onClick={() => applyQuickPrompt(item)} className="rounded-full border border-line bg-white px-2.5 py-1.5 text-[10px] font-medium text-muted transition hover:border-[#b5c7b9] hover:text-accent">{item}</button>)}</div> : <div className="flex items-start gap-2 rounded-lg border border-indigo-100 bg-indigo-50/60 p-3 text-[11px] leading-5 text-indigo-950"><ShieldCheck size={14} className="mt-0.5 shrink-0" /><p>Student sources are filtered by repository membership and database visibility policies.</p></div>}

      {sources.length > 0 || streaming ? <SourceList sources={sources} student={!mentor} /> : null}
      {text || streaming ? <section className="rounded-lg border border-line bg-white p-3.5"><div className="mb-2 flex items-center justify-between"><h3 className="text-xs font-semibold">{mentor ? "Review response" : "Guidance"}</h3>{streaming ? <span className="inline-flex items-center gap-1.5 text-[10px] text-accent"><LoaderCircle className="animate-spin" size={12} />Streaming</span> : null}</div><div className="markdown-content min-h-10 text-sm"><ReactMarkdown>{text || "Thinking through the retrieved context…"}</ReactMarkdown></div></section> : null}
      {verdict ? <VerdictCard verdict={verdict} /> : null}
      {mentor && text ? <Button type="button" variant="secondary" className="w-full" onClick={() => onInsertReply(text)}><Copy size={14} /> Insert into Reply Composer</Button> : null}

      {studentAiOff ? null : <form className="space-y-3 border-t border-line pt-3" onSubmit={submit}>
        <label htmlFor="ai-prompt" className="block text-xs font-semibold">{mentor ? "Review prompt" : "Ask a question"}</label>
        <textarea id="ai-prompt" className={`${textareaClass} min-h-24 bg-white text-xs`} maxLength={4000} placeholder={mentor ? "What should the copilot review?" : "What would you like a hint about?"} value={prompt} disabled={streaming || disabled} onChange={(event) => setPrompt(event.target.value)} />
        {mentor ? <div className="space-y-2"><label className="flex items-center gap-2 text-[11px] text-muted"><input type="checkbox" className="accent-[#1e4538]" checked={includeImages} onChange={(event) => setIncludeImages(event.target.checked)} /> Include student images</label><label className="flex items-center gap-2 text-[11px] text-muted"><input type="checkbox" className="accent-[#1e4538]" checked={saveDraft} onChange={(event) => setSaveDraft(event.target.checked)} /> Save as private draft in thread</label></div> : <label className="flex items-center gap-2 text-[11px] text-muted"><input type="checkbox" className="accent-[#1e4538]" checked={persistReply} onChange={(event) => setPersistReply(event.target.checked)} /> Save Q&amp;A to thread</label>}
        {streaming ? <Button type="button" variant="secondary" className="w-full" onClick={stop}><Square size={13} fill="currentColor" /> Stop</Button> : <Button type="submit" className="w-full" disabled={!prompt.trim() || cooldown || disabled}><Lightbulb size={14} />{cooldown ? `Try again in ${retrySeconds}s` : mentor ? "Start mentor review" : "Ask Margin"}</Button>}
        <p className="text-center text-[10px] text-muted">{mentor ? "Review suggestions are private until you send them." : "The assistant cannot access hidden solution materials."}</p>
      </form>}
      {mentor && verdict ? <div className="border-t border-line pt-3"><button type="button" className="flex items-center gap-1.5 text-[10px] text-muted hover:text-ink" onClick={() => void navigator.clipboard?.writeText(JSON.stringify(verdict, null, 2))}><Copy size={11} /> Copy verdict JSON</button></div> : null}
      {apiError?.status === 503 || streamFailureStatus === 503 ? <p className="flex items-center gap-1.5 border-t border-line pt-3 text-[10px] text-muted"><CircleAlert size={12} />Your thread and file actions are still available.</p> : null}
    </div>
  </section>;
}
