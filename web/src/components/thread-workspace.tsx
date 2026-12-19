"use client";

import Link from "next/link";
import { useCallback, useEffect, useRef, useState, type ChangeEvent, type FormEvent } from "react";
import ReactMarkdown from "react-markdown";
import { ArrowLeft, ArrowUp, Check, ChevronRight, CircleAlert, FilePlus2, LoaderCircle, LockKeyhole, MessageSquareText, Paperclip, RefreshCw, Send, Sparkles, Trash2 } from "lucide-react";
import { AiPanel } from "@/components/ai-panel";
import { AppShell } from "@/components/app-shell";
import { AttachmentPreview } from "@/components/attachment-preview";
import { useAuth } from "@/components/auth-provider";
import { Badge, Button, Notice, Skeleton, inputClass, textareaClass } from "@/components/ui";
import { apiFetch, ApiError, describeApiError, triggerThreadAiReview } from "@/lib/api";
import type { AttachmentPresignResponse, AttachmentResponse, MessagePage, MessageResponse, RepoDetail, ThreadAiReview, ThreadResponse, ThreadStatus } from "@/lib/types";

const threadStatuses: ThreadStatus[] = ["OPEN", "CHANGES_REQUESTED", "APPROVED", "CLOSED"];
const attachmentTypes: Record<string, string> = {
  jpg: "image/jpeg", jpeg: "image/jpeg", png: "image/png", webp: "image/webp", pdf: "application/pdf",
};
const attachmentTypeSet = new Set(Object.values(attachmentTypes));

type StagedAttachment = {
  clientId: string;
  attachmentId: string | null;
  originalFilename: string;
  contentType: string;
  byteSize: number;
  status: "UPLOADING" | "VERIFYING" | "READY" | "ERROR";
  error?: string;
};

function statusTone(status: ThreadStatus): "green" | "amber" | "neutral" | "blue" {
  if (status === "APPROVED") return "green";
  if (status === "CHANGES_REQUESTED") return "amber";
  if (status === "CLOSED") return "neutral";
  return "blue";
}

function timestamp(value: string) {
  return new Intl.DateTimeFormat(undefined, { dateStyle: "medium", timeStyle: "short" }).format(new Date(value));
}

function humanSize(bytes: number) {
  return bytes < 1024 * 1024 ? `${(bytes / 1024).toFixed(0)} KB` : `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

function errorMessage(cause: unknown, fallback: string) {
  return cause instanceof ApiError ? describeApiError(cause) : cause instanceof Error ? cause.message : fallback;
}

export function ThreadWorkspace({ repoId, threadId }: { repoId: string; threadId: string }) {
  const { user } = useAuth();
  const [thread, setThread] = useState<ThreadResponse | null>(null);
  const [repo, setRepo] = useState<RepoDetail | null>(null);
  const [messages, setMessages] = useState<MessageResponse[]>([]);
  const [nextCursor, setNextCursor] = useState<string | null>(null);
  const [hasMore, setHasMore] = useState(false);
  const [loading, setLoading] = useState(true);
  const [loadingOlder, setLoadingOlder] = useState(false);
  const [notFound, setNotFound] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [statusBusy, setStatusBusy] = useState(false);
  const [body, setBody] = useState("");
  const [preview, setPreview] = useState(false);
  const [staged, setStaged] = useState<StagedAttachment[]>([]);
  const [sending, setSending] = useState(false);
  const [reviewSubmitting, setReviewSubmitting] = useState(false);
  const [mobileAiOpen, setMobileAiOpen] = useState(false);
  const idempotencyRef = useRef<{ key: string; fingerprint: string } | null>(null);
  const timelineRef = useRef<HTMLDivElement>(null);
  const bottomRef = useRef<HTMLDivElement>(null);
  const composerRef = useRef<HTMLTextAreaElement>(null);
  const shouldPollReview = Boolean(
    repo && (repo.role === "OWNER" || repo.role === "REVIEWER")
      && (thread?.aiReview?.status === "QUEUED" || thread?.aiReview?.status === "RUNNING"),
  );

  const refreshMessages = useCallback(async () => {
    const page = await apiFetch<MessagePage>(`/api/v1/threads/${threadId}/messages?limit=30`);
    setMessages(page.items.slice().reverse());
    setNextCursor(page.nextCursor);
    setHasMore(page.hasMore);
    return page;
  }, [threadId]);

  const refreshThread = useCallback(async () => {
    const updated = await apiFetch<ThreadResponse>(`/api/v1/threads/${threadId}`);
    setThread(updated);
    return updated;
  }, [threadId]);

  const loadWorkspace = useCallback(async () => {
    setError(null);
    try {
      const [threadResponse, repoResponse, page] = await Promise.all([
        apiFetch<ThreadResponse>(`/api/v1/threads/${threadId}`),
        apiFetch<RepoDetail>(`/api/v1/repos/${repoId}`),
        apiFetch<MessagePage>(`/api/v1/threads/${threadId}/messages?limit=30`),
      ]);
      if (threadResponse.repoId !== repoId) { setNotFound(true); return; }
      setThread(threadResponse);
      setRepo(repoResponse);
      setMessages(page.items.slice().reverse());
      setNextCursor(page.nextCursor);
      setHasMore(page.hasMore);
      setNotFound(false);
      requestAnimationFrame(() => bottomRef.current?.scrollIntoView({ block: "end" }));
    } catch (cause) {
      if (cause instanceof ApiError && cause.status === 404) setNotFound(true);
      else setError(errorMessage(cause, "Submission could not be loaded."));
    } finally { setLoading(false); }
  }, [repoId, threadId]);

  useEffect(() => {
    const timer = window.setTimeout(() => void loadWorkspace(), 0);
    return () => window.clearTimeout(timer);
  }, [loadWorkspace]);

  useEffect(() => {
    if (!shouldPollReview) return;
    const interval = window.setInterval(() => {
      void refreshThread().catch((cause) => setError(errorMessage(cause, "AI review status could not be refreshed.")));
    }, 2500);
    return () => window.clearInterval(interval);
  }, [refreshThread, shouldPollReview]);

  async function queueReview() {
    if (reviewSubmitting) return;
    setReviewSubmitting(true); setError(null);
    try {
      await triggerThreadAiReview(threadId);
      await refreshThread();
    } catch (cause) { setError(errorMessage(cause, "The AI pre-review could not be queued.")); }
    finally { setReviewSubmitting(false); }
  }

  async function loadOlder() {
    if (!nextCursor || loadingOlder) return;
    const viewport = timelineRef.current;
    const oldHeight = viewport?.scrollHeight ?? 0;
    const oldTop = viewport?.scrollTop ?? 0;
    setLoadingOlder(true);
    try {
      const cursor = encodeURIComponent(nextCursor);
      const page = await apiFetch<MessagePage>(`/api/v1/threads/${threadId}/messages?cursor=${cursor}&limit=30`);
      const older = page.items.slice().reverse();
      setMessages((current) => {
        const seen = new Set(current.map((message) => message.id));
        return [...older.filter((message) => !seen.has(message.id)), ...current];
      });
      setNextCursor(page.nextCursor);
      setHasMore(page.hasMore);
      requestAnimationFrame(() => {
        if (viewport) viewport.scrollTop = oldTop + viewport.scrollHeight - oldHeight;
      });
    } catch (cause) { setError(errorMessage(cause, "Older messages could not be loaded.")); }
    finally { setLoadingOlder(false); }
  }

  async function changeStatus(event: ChangeEvent<HTMLSelectElement>) {
    if (!thread) return;
    const previous = thread.status;
    const status = event.target.value as ThreadStatus;
    setThread({ ...thread, status });
    setStatusBusy(true); setError(null);
    try {
      const updated = await apiFetch<ThreadResponse>(`/api/v1/threads/${threadId}`, { method: "PATCH", body: JSON.stringify({ status }) });
      setThread(updated);
    } catch (cause) {
      setThread((current) => current ? { ...current, status: previous } : current);
      setError(errorMessage(cause, "Thread status could not be changed."));
    } finally { setStatusBusy(false); }
  }

  async function uploadAttachment(file: File) {
    const extension = file.name.split(".").pop()?.toLowerCase() ?? "";
    const contentType = attachmentTypeSet.has(file.type) ? file.type : attachmentTypes[extension];
    if (file.size < 1 || file.size > 10 * 1024 * 1024) {
      setError("Attachments must be between 1 byte and 10 MB."); return;
    }
    if (!contentType || !attachmentTypeSet.has(contentType)) {
      setError("Attach a JPEG, PNG, WebP, or PDF file."); return;
    }
    const clientId = crypto.randomUUID();
    const initial: StagedAttachment = { clientId, attachmentId: null, originalFilename: file.name, contentType, byteSize: file.size, status: "UPLOADING" };
    setError(null);
    setStaged((current) => [...current, initial]);
    try {
      const presign = await apiFetch<AttachmentPresignResponse>(`/api/v1/threads/${threadId}/attachments/presign`, {
        method: "POST",
        body: JSON.stringify({ originalFilename: file.name, contentType, byteSize: file.size }),
      });
      setStaged((current) => current.map((item) => item.clientId === clientId ? { ...item, attachmentId: presign.attachmentId } : item));
      const upload = await fetch(presign.uploadUrl, {
        method: "PUT",
        headers: presign.requiredHeaders,
        body: file,
        credentials: "omit",
      });
      if (!upload.ok) throw new Error(`Object storage rejected the upload (${upload.status}).`);
      setStaged((current) => current.map((item) => item.clientId === clientId ? { ...item, status: "VERIFYING" } : item));
      const finalized = await apiFetch<AttachmentResponse>(`/api/v1/attachments/${presign.attachmentId}/finalize`, { method: "POST" });
      setStaged((current) => current.map((item) => item.clientId === clientId ? { ...item, attachmentId: finalized.id, byteSize: finalized.byteSize, status: "READY" } : item));
    } catch (cause) {
      setStaged((current) => current.map((item) => item.clientId === clientId ? { ...item, status: "ERROR", error: errorMessage(cause, "Attachment upload failed.") } : item));
    }
  }

  function chooseAttachments(event: ChangeEvent<HTMLInputElement>) {
    const files = Array.from(event.target.files ?? []);
    event.target.value = "";
    for (const file of files) void uploadAttachment(file);
  }

  async function sendMessage(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!thread || thread.status === "CLOSED" || !body.trim() || sending) return;
    if (staged.some((item) => item.status !== "READY" || !item.attachmentId)) {
      setError("Wait for each attachment to be ready, or remove the attachment that failed."); return;
    }
    const attachmentIds = staged.flatMap((item) => item.attachmentId ? [item.attachmentId] : []);
    const fingerprint = JSON.stringify({ body: body.trim(), attachmentIds });
    if (!idempotencyRef.current || idempotencyRef.current.fingerprint !== fingerprint) {
      idempotencyRef.current = { key: crypto.randomUUID(), fingerprint };
    }
    setSending(true); setError(null);
    try {
      const created = await apiFetch<MessageResponse>(`/api/v1/threads/${threadId}/messages`, {
        method: "POST",
        headers: { "Idempotency-Key": idempotencyRef.current.key },
        body: JSON.stringify({ body: body.trim(), attachmentIds }),
      });
      idempotencyRef.current = null;
      setMessages((current) => current.some((item) => item.id === created.id) ? current : [...current, created]);
      setBody(""); setStaged([]); setPreview(false);
      requestAnimationFrame(() => bottomRef.current?.scrollIntoView({ behavior: "smooth", block: "end" }));
    } catch (cause) { setError(errorMessage(cause, "Message could not be sent. Retry to safely replay the same request.")); }
    finally { setSending(false); }
  }

  function insertIntoComposer(text: string) {
    setBody((current) => current.trim() ? `${current.trim()}\n\n${text}` : text);
    requestAnimationFrame(() => composerRef.current?.focus());
  }

  if (loading) return <AppShell><div className="space-y-4"><Skeleton className="h-5 w-72" /><Skeleton className="h-16 rounded-xl" /><div className="grid gap-5 lg:grid-cols-[1.6fr_1fr]"><Skeleton className="h-[550px] rounded-xl" /><Skeleton className="h-[550px] rounded-xl" /></div></div></AppShell>;
  if (notFound) return <AppShell><div className="mx-auto max-w-xl py-20 text-center"><div className="mx-auto grid size-12 place-items-center rounded-xl bg-[#ecebe5] text-muted"><LockKeyhole size={20} /></div><h1 className="mt-5 text-2xl font-semibold">Submission not found</h1><p className="mt-2 text-sm text-muted">This submission is private or is no longer available.</p><Link href={`/repos/${repoId}`}><Button variant="secondary" className="mt-5"><ArrowLeft size={15} /> Back to space</Button></Link></div></AppShell>;
  if (!thread || !repo) return <AppShell><div className="mx-auto max-w-xl py-16"><Notice>{error ?? "Submission could not be loaded."} <button onClick={() => void loadWorkspace()} className="ml-2 font-semibold underline">Retry</button></Notice></div></AppShell>;

  const mentor = repo.role === "OWNER" || repo.role === "REVIEWER";
  const closed = thread.status === "CLOSED";

  return <AppShell current="Spaces">
    <div className="mb-5 flex flex-wrap items-center gap-2 text-xs text-muted"><Link href="/repos" className="hover:text-ink">Spaces</Link><ChevronRight size={13} /><Link href={`/repos/${repo.id}`} className="max-w-44 truncate hover:text-ink">{repo.title}</Link><ChevronRight size={13} /><span className="max-w-52 truncate font-medium text-ink">{thread.title}</span></div>
    {error ? <div className="mb-4"><Notice>{error}</Notice></div> : null}
    <section className="mb-5 rounded-xl border border-line bg-surface px-4 py-4 sm:px-5">
      <div className="flex flex-wrap items-center justify-between gap-4">
        <div className="min-w-0"><div className="flex flex-wrap items-center gap-2"><Badge tone={mentor ? "blue" : "green"} mono>{repo.role}</Badge><Badge mono>{repo.studentAiMode}</Badge><span className="text-xs text-muted">{thread.studentDisplayName} · {thread.studentEmail}</span></div><h1 className="mt-2 truncate text-2xl font-semibold tracking-[-.04em]">{thread.title}</h1></div>
        <div className="flex items-center gap-2"><Badge tone={statusTone(thread.status)} mono>{thread.status}</Badge>{mentor ? <label className="sr-only" htmlFor="thread-status">Change thread status</label> : null}{mentor ? <select id="thread-status" className={`${inputClass} min-h-9 w-auto py-2 text-xs`} value={thread.status} disabled={statusBusy} onChange={(event) => void changeStatus(event)}>{threadStatuses.map((status) => <option key={status} value={status}>{status.replaceAll("_", " ")}</option>)}</select> : null}</div>
      </div>
      {closed ? <div className="mt-4 flex items-start gap-2 rounded-lg border border-amber-200 bg-amber-50 px-3.5 py-3 text-sm text-amber-950"><LockKeyhole size={15} className="mt-0.5 shrink-0" /><p>This thread is closed. {mentor ? "Reopen it to continue the conversation or run an AI review." : "Your mentor can reopen it when more discussion is needed."}</p></div> : null}
    </section>

    <div className="mb-3 flex items-center justify-between lg:hidden"><div><p className="font-mono text-[10px] uppercase tracking-[.16em] text-muted">REPO-SCOPED AI</p></div><Button variant="secondary" className="min-h-9" aria-expanded={mobileAiOpen} onClick={() => setMobileAiOpen((open) => !open)}>{mobileAiOpen ? "Hide assistant" : "Open assistant"}</Button></div>
    <div className="grid items-start gap-5 lg:grid-cols-[minmax(0,1.62fr)_minmax(310px,1fr)]">
      <section className="order-last min-w-0 overflow-hidden rounded-xl border border-line bg-surface lg:order-none">
        {mentor ? <ThreadAiReviewCard review={thread.aiReview} submitting={reviewSubmitting} onRerun={() => void queueReview()} onInsert={() => insertIntoComposer(thread.aiReview?.shortNote ?? "")} /> : null}
        <div className="flex items-center justify-between border-b border-line px-4 py-3 sm:px-5"><div><p className="text-sm font-semibold">Submission &amp; review thread</p><p className="mt-0.5 text-[11px] text-muted">Private between this student and space reviewers</p></div><Badge>{messages.length} loaded</Badge></div>
        <div ref={timelineRef} className="max-h-[58vh] min-h-[320px] space-y-4 overflow-y-auto px-3 py-4 sm:px-5 sm:py-5">
          {hasMore ? <div className="flex justify-center"><Button variant="secondary" className="min-h-9 text-xs" disabled={loadingOlder} onClick={() => void loadOlder()}>{loadingOlder ? <LoaderCircle className="animate-spin" size={14} /> : <RefreshCw size={13} />}{loadingOlder ? "Loading older messages…" : "Load older messages"}</Button></div> : null}
          {messages.map((message) => <MessageCard key={message.id} message={message} currentUserId={user?.id ?? ""} onCopy={() => insertIntoComposer(message.body)} />)}
          {messages.length === 0 ? <div className="grid min-h-64 place-items-center text-center"><div><div className="mx-auto grid size-11 place-items-center rounded-xl bg-[#f2f1eb] text-muted"><MessageSquareText size={18} /></div><p className="mt-3 text-sm font-semibold">A private conversation begins here</p><p className="mt-1 text-xs text-muted">Share work or a question with the people in this space.</p></div></div> : null}
          <div ref={bottomRef} />
        </div>
        <form onSubmit={sendMessage} className="border-t border-line bg-[#fbfaf6] p-3 sm:p-4">
          {closed ? <p className="mb-3 rounded-lg bg-[#efeee8] px-3 py-2 text-xs text-muted">The thread is closed; replies are paused.</p> : null}
          {staged.length > 0 ? <div className="mb-3 space-y-2">{staged.map((attachment) => <div key={attachment.clientId} className="flex items-center gap-2 rounded-lg border border-line bg-white px-3 py-2"><FilePlus2 size={15} className="shrink-0 text-muted" /><div className="min-w-0 flex-1"><p className="truncate text-xs font-semibold">{attachment.originalFilename}</p><p className={`mt-0.5 text-[10px] ${attachment.status === "ERROR" ? "text-rose-700" : attachment.status === "READY" ? "text-emerald-800" : "text-muted"}`}>{attachment.status === "UPLOADING" ? "Uploading…" : attachment.status === "VERIFYING" ? "Verifying & stripping EXIF…" : attachment.status === "READY" ? "Ready to attach" : attachment.error ?? "Upload failed"}{attachment.status !== "ERROR" ? ` · ${humanSize(attachment.byteSize)}` : ""}</p></div>{attachment.status === "READY" ? <Check size={14} className="text-emerald-700" /> : null}<Button type="button" variant="quiet" className="min-h-8 px-2 text-rose-700" aria-label={`Remove ${attachment.originalFilename} from reply`} title="Remove from reply" onClick={() => setStaged((current) => current.filter((item) => item.clientId !== attachment.clientId))}><Trash2 size={14} /></Button></div>)}</div> : null}
          <div className="mb-2 flex items-center justify-between"><div className="flex items-center gap-1"><button type="button" aria-pressed={!preview} onClick={() => setPreview(false)} className={`rounded px-2.5 py-1.5 text-xs font-medium ${!preview ? "bg-white text-ink shadow-sm" : "text-muted hover:text-ink"}`}>Write</button><button type="button" aria-pressed={preview} onClick={() => setPreview(true)} className={`rounded px-2.5 py-1.5 text-xs font-medium ${preview ? "bg-white text-ink shadow-sm" : "text-muted hover:text-ink"}`}>Preview</button></div><label className={`inline-flex cursor-pointer items-center gap-1.5 rounded-md px-2.5 py-1.5 text-xs font-semibold text-muted hover:bg-white hover:text-ink ${closed ? "pointer-events-none opacity-50" : ""}`}><Paperclip size={14} /> Attach file<input type="file" className="sr-only" accept=".jpg,.jpeg,.png,.webp,.pdf,image/jpeg,image/png,image/webp,application/pdf" multiple disabled={closed} onChange={chooseAttachments} /></label></div>
          {preview ? <div className="markdown-content min-h-28 rounded-lg border border-line bg-white px-3.5 py-2.5 text-sm">{body.trim() ? <ReactMarkdown>{body}</ReactMarkdown> : <p className="text-muted">Your formatted message preview will appear here.</p>}</div> : <textarea ref={composerRef} className={`${textareaClass} min-h-28 border-[#dcd9d1] bg-white`} placeholder="Write a message in Markdown…" maxLength={20000} value={body} disabled={closed || sending} onChange={(event) => setBody(event.target.value)} />}
          <div className="mt-3 flex flex-wrap items-center justify-between gap-2"><p className="text-[10px] text-muted">Markdown supported · {body.length.toLocaleString()} / 20,000</p><Button type="submit" disabled={closed || sending || !body.trim() || staged.some((item) => item.status !== "READY")} className="min-h-9">{sending ? <LoaderCircle className="animate-spin" size={14} /> : <Send size={14} />}{sending ? "Sending…" : "Send reply"}<ArrowUp size={13} /></Button></div>
        </form>
      </section>

      <aside className={`${mobileAiOpen ? "order-first block" : "order-first hidden"} min-w-0 lg:order-none lg:block`}><AiPanel repo={repo} thread={thread} mentor={mentor} disabled={closed} onInsertReply={insertIntoComposer} onRefreshMessages={() => refreshMessages().then(() => requestAnimationFrame(() => bottomRef.current?.scrollIntoView({ behavior: "smooth", block: "end" })))} /></aside>
    </div>
  </AppShell>;
}

function ThreadAiReviewCard({ review, submitting, onRerun, onInsert }: {
  review: ThreadAiReview | null;
  submitting: boolean;
  onRerun: () => void;
  onInsert: () => void;
}) {
  if (!review) {
    return <div className="flex flex-wrap items-center justify-between gap-3 border-b border-line bg-[#fbfaf6] px-4 py-3.5 sm:px-5"><div className="flex items-center gap-2"><Sparkles size={15} className="text-accent" /><div><p className="text-xs font-semibold">Private AI pre-review</p><p className="mt-0.5 text-[10px] text-muted">Generate a quick rubric-grounded note for reviewers.</p></div></div><Button type="button" variant="secondary" className="min-h-8 text-[11px]" disabled={submitting} onClick={onRerun}>{submitting ? <LoaderCircle size={12} className="animate-spin" /> : <Sparkles size={12} />}{submitting ? "Queueing…" : "Generate Quick AI Review"}</Button></div>;
  }
  const active = review.status === "QUEUED" || review.status === "RUNNING";
  const tone = review.verdict === "CORRECT" ? "green" : review.verdict === "WRONG" ? "rose" : review.status === "FAILED" ? "neutral" : "amber";
  return <section className={`border-b px-4 py-4 sm:px-5 ${review.verdict === "CORRECT" ? "border-emerald-100 bg-[#f7faf7]" : review.verdict === "WRONG" ? "border-rose-100 bg-[#fff8f7]" : "border-line bg-[#fbfaf6]"}`} aria-label="Private AI pre-review note">
    <div className="flex flex-wrap items-start justify-between gap-3"><div className="min-w-0"><div className="flex flex-wrap items-center gap-2"><Sparkles size={15} className="text-accent" /><h2 className="text-sm font-semibold">AI Pre-Review Note</h2><Badge tone="amber">Private — Hidden from Student</Badge><Badge tone={tone} mono>{active ? <span className="inline-flex items-center gap-1"><LoaderCircle size={10} className="animate-spin" /> REVIEWING</span> : review.status === "FAILED" ? "AI ERROR" : review.verdict ?? review.status}</Badge></div><p className="mt-1 pl-6 text-[10px] text-muted">Updated {timestamp(review.updatedAt)}</p></div><Button type="button" variant="secondary" className="min-h-8 text-[11px]" disabled={submitting} onClick={onRerun}>{submitting ? <LoaderCircle size={12} className="animate-spin" /> : <RefreshCw size={12} />}{submitting ? "Queueing…" : "Re-run Review"}</Button></div>
    {review.isStale ? <p className="mt-3 flex items-center gap-1.5 rounded-md border border-amber-200 bg-amber-50 px-2.5 py-2 text-[11px] text-amber-950"><CircleAlert size={13} /> New student messages since review.</p> : null}
    {active ? <p className="mt-3 text-xs text-muted">The private note is being prepared from the task, rubric, and repository references.</p> : review.status === "FAILED" ? <p className="mt-3 text-xs text-rose-800">{review.errorMessage ?? "This pre-review could not be completed."}</p> : <p className="mt-3 whitespace-pre-wrap text-sm leading-6 text-ink">{review.shortNote ?? "No review note was returned."}</p>}
    {review.status === "READY" && review.sources.length > 0 ? <div className="mt-3 flex flex-wrap items-center gap-1.5"><span className="mr-1 text-[10px] font-medium text-muted">Cited sources</span>{review.sources.map((source, index) => <span key={`${source.filename}-${source.pageNumber}-${source.visibility}-${index}`} title={source.filename}><Badge mono><span className="max-w-44 truncate">{source.filename}</span>{source.pageNumber != null ? ` · p.${source.pageNumber}` : ""} · {source.visibility}</Badge></span>)}</div> : null}
    {review.status === "READY" && review.shortNote ? <Button type="button" variant="quiet" className="mt-3 min-h-8 px-2 text-[11px]" onClick={onInsert}>Insert into Reply</Button> : null}
  </section>;
}

function MessageCard({ message, currentUserId, onCopy }: { message: MessageResponse; currentUserId: string; onCopy: () => void }) {
  const own = message.senderId === currentUserId;
  const mentorDraft = message.senderType === "AI_MENTOR_DRAFT";
  const studentHelper = message.senderType === "AI_STUDENT_HELPER";
  const cardTone = mentorDraft ? "border-amber-200 bg-[#fffdf6]" : studentHelper ? "border-indigo-200 bg-[#f8f8ff]" : own ? "border-[#d9e7dd] bg-[#f7faf7]" : "border-line bg-white";
  return <article className={`rounded-xl border p-3.5 sm:p-4 ${cardTone}`}>
    <div className="flex flex-wrap items-center justify-between gap-2"><div className="flex min-w-0 items-center gap-2"><div className={`grid size-8 shrink-0 place-items-center rounded-full text-[10px] font-semibold ${mentorDraft ? "bg-amber-100 text-amber-900" : studentHelper ? "bg-indigo-100 text-indigo-900" : "bg-[#e9efe9] text-accent"}`}>{mentorDraft ? "AI" : studentHelper ? "MH" : (message.senderDisplayName?.split(/\s+/).map((part) => part[0]).slice(0, 2).join("").toUpperCase() || "U")}</div><div className="min-w-0"><p className="truncate text-xs font-semibold">{mentorDraft ? "Private AI Draft" : studentHelper ? "Margin Student Helper" : message.senderDisplayName || "Workspace member"}</p><p className="text-[10px] text-muted">{timestamp(message.createdAt)}</p></div></div><div className="flex flex-wrap items-center gap-2">{mentorDraft ? <Badge tone="amber">Private AI Draft — Hidden from Student</Badge> : studentHelper ? <Badge tone="blue">Margin Student Helper</Badge> : null}{mentorDraft ? <Button type="button" variant="quiet" className="min-h-7 px-2 text-[11px]" onClick={onCopy}>Copy to Reply</Button> : null}</div></div>
    <div className="markdown-content mt-3 break-words text-sm"><ReactMarkdown>{message.body}</ReactMarkdown></div>
    {message.attachments.length > 0 ? <div className="mt-3 grid gap-2 sm:grid-cols-2">{message.attachments.map((attachment) => <AttachmentPreview key={attachment.id} attachment={attachment} />)}</div> : null}
  </article>;
}
