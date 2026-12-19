"use client";

import * as Tabs from "@radix-ui/react-tabs";
import Link from "next/link";
import { useRouter } from "next/navigation";
import { useCallback, useEffect, useMemo, useState, type FormEvent, type DragEvent } from "react";
import ReactMarkdown from "react-markdown";
import { AlertCircle, ArrowDownToLine, ArrowLeft, ArrowRight, BookOpenText, Check, ChevronRight, FileText, LoaderCircle, LockKeyhole, Plus, RefreshCw, Search, Trash2, UploadCloud, Users, X } from "lucide-react";
import { AppShell } from "@/components/app-shell";
import { Badge, Button, ConfirmDialog, Field, inputClass, Modal, Notice, Skeleton, textareaClass } from "@/components/ui";
import { apiFetch, ApiError, describeApiError, triggerBatchAiReview } from "@/lib/api";
import type { DocumentVisibility, IngestionStatus, PresignedUpload, RagSearchResponse, RepoDetail, RepoDocument, RepoMember, RepoRole, StudentAiMode, ThreadAiReview, ThreadResponse, ThreadStatus, ThreadSummary } from "@/lib/types";

const aiModes: { value: StudentAiMode; label: string; detail: string }[] = [
  { value: "OFF", label: "Off", detail: "Students cannot use the AI helper." },
  { value: "CONCEPTS_ONLY", label: "Concepts only", detail: "General explanations without repo materials." },
  { value: "SOCRATIC_HINTS", label: "Socratic hints", detail: "Hints using safe resources and approved rubric guidance." },
  { value: "FULL_REVIEW", label: "Full review", detail: "A fuller review using safe resources and rubric guidance." },
];
const visibilityOptions: { value: DocumentVisibility; label: string; note: string }[] = [
  { value: "STUDENT_SAFE", label: "Student safe", note: "Available to students as a learning resource." },
  { value: "RUBRIC", label: "Rubric", note: "Visible to mentors; selectively available to hints mode." },
  { value: "SOLUTION", label: "Solution", note: "Mentor-only. Database policy makes these chunks unreachable to students." },
];
const allowedMime = new Set(["application/pdf", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "text/plain", "text/markdown", "image/jpeg", "image/png"]);
const extensions: Record<string, string> = { pdf: "application/pdf", docx: "application/vnd.openxmlformats-officedocument.wordprocessingml.document", txt: "text/plain", md: "text/markdown", markdown: "text/markdown", jpg: "image/jpeg", jpeg: "image/jpeg", png: "image/png" };

function roleTone(role: RepoRole) { return role === "OWNER" ? "green" : role === "REVIEWER" ? "blue" : "neutral"; }
function roleBadge(role: RepoRole) { return <Badge tone={roleTone(role)} mono>{role}</Badge>; }
function visibilityTone(visibility: DocumentVisibility) { return visibility === "STUDENT_SAFE" ? "green" : visibility === "RUBRIC" ? "amber" : "rose"; }
function statusTone(status: IngestionStatus) { return status === "READY" ? "green" : status === "FAILED" ? "rose" : status === "UPLOADING" ? "neutral" : "amber"; }
function statusToneForThread(status: ThreadStatus) { return status === "APPROVED" ? "green" : status === "CHANGES_REQUESTED" ? "amber" : status === "CLOSED" ? "neutral" : "blue"; }
function humanSize(bytes: number) { return bytes < 1024 * 1024 ? `${(bytes / 1024).toFixed(0)} KB` : `${(bytes / (1024 * 1024)).toFixed(1)} MB`; }
function when(value: string) { return new Intl.DateTimeFormat(undefined, { dateStyle: "medium", timeStyle: "short" }).format(new Date(value)); }
function canReview(role: RepoRole) { return role === "OWNER" || role === "REVIEWER"; }

function AiReviewBadge({ review }: { review: ThreadAiReview | null }) {
  if (!review) return null;
  if (review.status === "QUEUED" || review.status === "RUNNING") {
    return <Badge tone="amber" mono><span className="inline-flex items-center gap-1"><LoaderCircle size={11} className="animate-spin" /> REVIEWING...</span></Badge>;
  }
  if (review.status === "FAILED") {
    return <Badge tone="neutral" mono><span title={review.errorMessage ?? "AI review failed."} className="inline-flex items-center gap-1"><AlertCircle size={11} /> AI ERROR</span></Badge>;
  }
  if (review.verdict === "CORRECT") return <Badge tone="green" mono><span className="inline-flex items-center gap-1"><Check size={11} /> CORRECT</span></Badge>;
  if (review.verdict === "WRONG") return <Badge tone="rose" mono><span className="inline-flex items-center gap-1"><X size={11} /> WRONG</span></Badge>;
  return <Badge mono>REVIEWED</Badge>;
}

function message(cause: unknown, fallback: string) {
  if (!(cause instanceof ApiError)) return fallback;
  if (cause.status === 409 && (cause.message.toLowerCase().includes("duplicate") || cause.message.toLowerCase().includes("already exists"))) return "Duplicate document already exists in this space.";
  return describeApiError(cause) || fallback;
}

export function RepositoryWorkspace({ repoId }: { repoId: string }) {
  const router = useRouter();
  const [repo, setRepo] = useState<RepoDetail | null>(null);
  const [loading, setLoading] = useState(true);
  const [notFound, setNotFound] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [tab, setTab] = useState("overview");
  const [editOpen, setEditOpen] = useState(false);
  const [deleteOpen, setDeleteOpen] = useState(false);
  const [saving, setSaving] = useState(false);
  const [editError, setEditError] = useState<string | null>(null);
  const [title, setTitle] = useState("");
  const [description, setDescription] = useState("");
  const [taskPrompt, setTaskPrompt] = useState("");
  const [constraintsMarkdown, setConstraintsMarkdown] = useState("");
  const [studentAiMode, setStudentAiMode] = useState<StudentAiMode>("CONCEPTS_ONLY");

  const loadRepo = useCallback(async () => {
    setError(null);
    try { setRepo(await apiFetch<RepoDetail>(`/api/v1/repos/${repoId}`)); setNotFound(false); }
    catch (cause) {
      if (cause instanceof ApiError && cause.status === 404) setNotFound(true);
      else setError(message(cause, "This space could not be loaded."));
    } finally { setLoading(false); }
  }, [repoId]);
  useEffect(() => { const timer = window.setTimeout(() => void loadRepo(), 0); return () => window.clearTimeout(timer); }, [loadRepo]);

  function openEdit() {
    if (!repo) return;
    setTitle(repo.title); setDescription(repo.description ?? ""); setTaskPrompt(repo.taskPrompt); setConstraintsMarkdown(repo.constraintsMarkdown ?? ""); setStudentAiMode(repo.studentAiMode); setEditError(null); setEditOpen(true);
  }
  async function updateRepo(event: FormEvent<HTMLFormElement>) {
    event.preventDefault(); if (!repo) return; setSaving(true); setEditError(null);
    try {
      const updated = await apiFetch<RepoDetail>(`/api/v1/repos/${repoId}`, { method: "PATCH", body: JSON.stringify({ title: title.trim(), description: description.trim() || null, taskPrompt: taskPrompt.trim(), constraintsMarkdown: constraintsMarkdown.trim() || null, studentAiMode }) });
      setRepo(updated); setEditOpen(false);
    } catch (cause) { setEditError(message(cause, "Settings could not be saved.")); }
    finally { setSaving(false); }
  }
  async function deleteRepo() {
    setSaving(true);
    try { await apiFetch<void>(`/api/v1/repos/${repoId}`, { method: "DELETE" }); router.replace("/repos"); }
    catch (cause) { setError(message(cause, "Space could not be deleted.")); setDeleteOpen(false); }
    finally { setSaving(false); }
  }

  if (loading) return <AppShell><div className="space-y-5"><Skeleton className="h-6 w-32" /><Skeleton className="h-12 w-2/3" /><Skeleton className="h-64 rounded-xl" /></div></AppShell>;
  if (notFound) return <AppShell><div className="mx-auto max-w-xl py-20 text-center"><div className="mx-auto grid size-12 place-items-center rounded-xl bg-[#ecebe5] text-muted"><LockKeyhole size={20} /></div><h1 className="mt-5 text-2xl font-semibold">Space not found or access denied</h1><p className="mt-2 text-sm text-muted">The space may have been removed, or your membership may have changed.</p><Link href="/repos"><Button variant="secondary" className="mt-5"><ArrowLeft size={15} /> Back to spaces</Button></Link></div></AppShell>;
  if (!repo) return <AppShell>{error ? <Notice>{error} <button className="ml-2 underline" onClick={() => void loadRepo()}>Try again</button></Notice> : null}</AppShell>;
  const mentor = canReview(repo.role);

  return <AppShell>
    <div className="mb-6 flex items-center gap-2 text-xs text-muted"><Link href="/repos" className="inline-flex items-center gap-1 hover:text-ink"><ArrowLeft size={13} /> Spaces</Link><ChevronRight size={13} /><span className="truncate font-mono">{repo.slug}</span></div>
    {error ? <div className="mb-5"><Notice>{error}</Notice></div> : null}
    <div className="flex flex-wrap items-start justify-between gap-5 border-b border-line pb-6">
      <div className="min-w-0"><div className="flex flex-wrap items-center gap-2"><Badge tone={roleTone(repo.role)} mono>{repo.role}</Badge><Badge><span className="font-mono">{repo.studentAiMode}</span></Badge></div><h1 className="mt-3 break-words text-3xl font-semibold tracking-[-.045em] sm:text-4xl">{repo.title}</h1><p className="mt-2 font-mono text-xs text-muted">/{repo.slug}</p>{repo.description ? <p className="mt-3 max-w-2xl text-sm leading-6 text-muted">{repo.description}</p> : null}</div>
      {mentor ? <Button variant="secondary" onClick={openEdit}>Edit settings</Button> : null}
    </div>

    <Tabs.Root value={tab} onValueChange={setTab} className="mt-6">
      <Tabs.List aria-label="Space sections" className="flex gap-1 overflow-x-auto border-b border-line">
        {[["overview", "Overview"], ["submissions", "Submissions"], ["knowledge", "Knowledge Base"], ...(mentor ? [["members", "Members"]] : [])].map(([value, label]) => <Tabs.Trigger key={value} value={value} className="shrink-0 border-b-2 border-transparent px-3 py-3 text-sm font-medium text-muted hover:text-ink data-[state=active]:border-accent data-[state=active]:text-accent">{label}</Tabs.Trigger>)}
      </Tabs.List>
      <Tabs.Content value="overview" className="pt-7 focus:outline-none"><Overview repo={repo} mentor={mentor} onEdit={openEdit} onDelete={() => setDeleteOpen(true)} deleting={saving} /></Tabs.Content>
      <Tabs.Content value="submissions" className="pt-7 focus:outline-none"><Submissions repo={repo} /></Tabs.Content>
      <Tabs.Content value="knowledge" className="pt-7 focus:outline-none"><KnowledgeBase repo={repo} active={tab === "knowledge"} /></Tabs.Content>
      {mentor ? <Tabs.Content value="members" className="pt-7 focus:outline-none"><Members repo={repo} /></Tabs.Content> : null}
    </Tabs.Root>

    <Modal open={editOpen} onOpenChange={setEditOpen} title="Edit space settings" description="Changes apply to everyone in this review space.">
      <form onSubmit={updateRepo} className="space-y-4">
        {editError ? <Notice>{editError}</Notice> : null}
        <Field id="edit-title" label="Space name"><input id="edit-title" required maxLength={200} className={inputClass} value={title} onChange={(event) => setTitle(event.target.value)} /></Field>
        <Field id="edit-description" label="Description"><textarea id="edit-description" maxLength={5000} className={`${textareaClass} min-h-20`} value={description} onChange={(event) => setDescription(event.target.value)} /></Field>
        <Field id="edit-prompt" label="Task prompt"><textarea id="edit-prompt" required maxLength={50000} className={textareaClass} value={taskPrompt} onChange={(event) => setTaskPrompt(event.target.value)} /></Field>
        <Field id="edit-constraints" label="Private mentor rubric & constraints"><textarea id="edit-constraints" maxLength={100000} className={textareaClass} value={constraintsMarkdown} onChange={(event) => setConstraintsMarkdown(event.target.value)} /></Field>
        <Field id="edit-mode" label="Student AI mode"><select id="edit-mode" className={inputClass} value={studentAiMode} onChange={(event) => setStudentAiMode(event.target.value as StudentAiMode)}>{aiModes.map((mode) => <option key={mode.value} value={mode.value}>{mode.value} — {mode.detail}</option>)}</select></Field>
        <div className="flex justify-end gap-2 border-t border-line pt-4"><Button type="button" variant="secondary" onClick={() => setEditOpen(false)}>Cancel</Button><Button type="submit" disabled={saving}>{saving ? "Saving…" : "Save changes"}</Button></div>
      </form>
    </Modal>
    <ConfirmDialog open={deleteOpen} onOpenChange={setDeleteOpen} title="Delete this space?" description="The space and its documents, memberships, and submissions will be permanently removed." confirmLabel="Delete space" busy={saving} onConfirm={() => void deleteRepo()} />
  </AppShell>;
}

function Overview({ repo, mentor, onEdit, onDelete, deleting }: { repo: RepoDetail; mentor: boolean; onEdit: () => void; onDelete: () => void; deleting: boolean }) {
  return <div className="grid gap-6 lg:grid-cols-[minmax(0,1fr)_300px]">
    <article className="min-w-0 rounded-xl border border-line bg-surface p-5 sm:p-8"><div className="flex items-center gap-2"><FileText size={16} className="text-accent" /><p className="font-mono text-[10px] uppercase tracking-[.17em] text-muted">THE WORK</p></div><div className="markdown-content mt-5"><ReactMarkdown>{repo.taskPrompt}</ReactMarkdown></div></article>
    <aside className="space-y-4">
      <div className="rounded-xl border border-line bg-surface p-5"><p className="text-sm font-semibold">Space details</p><div className="mt-4 space-y-3 text-sm"><div className="flex justify-between gap-3"><span className="text-muted">Role</span>{roleBadge(repo.role)}</div><div className="flex justify-between gap-3"><span className="text-muted">Student AI mode</span><Badge mono>{repo.studentAiMode}</Badge></div><div className="flex justify-between gap-3"><span className="text-muted">Created</span><span className="text-xs text-ink">{new Date(repo.createdAt).toLocaleDateString()}</span></div></div></div>
      {mentor ? <div className="rounded-xl border border-amber-200 bg-[#fffdf6] p-5"><div className="flex items-center gap-2"><LockKeyhole size={15} className="text-amber-800" /><Badge tone="amber">Private mentor rubric &amp; constraints</Badge></div><p className="mt-2 text-[11px] font-medium text-amber-900">Hidden from students</p><div className="markdown-content mt-3 text-sm">{repo.constraintsMarkdown ? <ReactMarkdown>{repo.constraintsMarkdown}</ReactMarkdown> : <p className="text-muted">No private rubric has been added yet.</p>}</div></div> : null}
      {mentor ? <div className="rounded-xl border border-line bg-surface p-5"><h3 className="text-sm font-semibold">Space settings</h3><p className="mt-1 text-xs leading-5 text-muted">Update the prompt, private rubric, or student AI access.</p><Button variant="secondary" className="mt-4 w-full" onClick={onEdit}>Edit settings</Button>{repo.role === "OWNER" ? <Button variant="danger" className="mt-2 w-full" disabled={deleting} onClick={onDelete}><Trash2 size={14} /> Delete space</Button> : null}</div> : null}
    </aside>
  </div>;
}

function Submissions({ repo }: { repo: RepoDetail }) {
  const [threads, setThreads] = useState<ThreadSummary[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [title, setTitle] = useState("My submission");
  const [initialMessage, setInitialMessage] = useState("");
  const [creating, setCreating] = useState(false);
  const [reviewSubmitting, setReviewSubmitting] = useState(false);
  const router = useRouter();
  const mentor = canReview(repo.role);
  const hasQueuedReviews = threads.some((thread) => thread.aiReview?.status === "QUEUED" || thread.aiReview?.status === "RUNNING");

  const loadThreads = useCallback(async () => {
    setError(null);
    try { setThreads(await apiFetch<ThreadSummary[]>(`/api/v1/repos/${repo.id}/threads`)); }
    catch (cause) { setError(message(cause, "Submissions could not be loaded.")); }
    finally { setLoading(false); }
  }, [repo.id]);
  useEffect(() => { const timer = window.setTimeout(() => void loadThreads(), 0); return () => window.clearTimeout(timer); }, [loadThreads]);
  useEffect(() => {
    if (!mentor || !hasQueuedReviews) return;
    const interval = window.setInterval(() => void loadThreads(), 2500);
    return () => window.clearInterval(interval);
  }, [hasQueuedReviews, loadThreads, mentor]);

  async function reviewAll() {
    if (reviewSubmitting || threads.length === 0) return;
    setReviewSubmitting(true); setError(null);
    try {
      const result = await triggerBatchAiReview(repo.id, { onlyOpen: true });
      await loadThreads();
      if (result.queuedCount === 0) setError("There are no open submissions with messages to review.");
    } catch (cause) { setError(message(cause, "AI review jobs could not be queued.")); }
    finally { setReviewSubmitting(false); }
  }

  async function startThread(event: FormEvent<HTMLFormElement>) {
    event.preventDefault(); setCreating(true); setError(null);
    try {
      const thread = await apiFetch<ThreadResponse>(`/api/v1/repos/${repo.id}/threads`, { method: "POST", headers: { "Idempotency-Key": crypto.randomUUID() }, body: JSON.stringify({ title: title.trim(), ...(initialMessage.trim() ? { initialMessage: initialMessage.trim() } : {}) }) });
      router.push(`/repos/${repo.id}/threads/${thread.id}`);
    } catch (cause) { setError(message(cause, "Your submission thread could not be started.")); }
    finally { setCreating(false); }
  }

  return <section><div className="flex flex-wrap items-end justify-between gap-3"><div><p className="font-mono text-[10px] uppercase tracking-[.18em] text-muted">PRIVATE CONVERSATIONS</p><h2 className="mt-2 text-2xl font-semibold tracking-[-.035em]">Submissions</h2><p className="mt-1 text-sm text-muted">One private thread for each student in this space.</p></div>{mentor ? <div className="flex items-center gap-2"><Badge>{threads.length} {threads.length === 1 ? "submission" : "submissions"}</Badge><Button variant="secondary" className="min-h-9" disabled={loading || reviewSubmitting || threads.length === 0} onClick={() => void reviewAll()}>{reviewSubmitting ? <LoaderCircle size={14} className="animate-spin" /> : <RefreshCw size={14} />}{reviewSubmitting ? "Queueing reviews…" : "AI Review All"}</Button></div> : null}</div>
    {error ? <div className="mt-5"><Notice>{error} <button className="ml-2 font-semibold underline" onClick={() => void loadThreads()}>Retry</button></Notice></div> : null}
    {loading ? <div className="mt-5 space-y-3">{[1, 2].map((item) => <Skeleton key={item} className="h-20 rounded-xl" />)}</div> : threads.length > 0 ? <div className="mt-5 overflow-hidden rounded-xl border border-line bg-surface">{threads.map((thread, index) => <Link key={thread.id} href={`/repos/${repo.id}/threads/${thread.id}`} className={`flex flex-wrap items-center gap-4 px-5 py-4 transition hover:bg-[#faf9f5] sm:px-6 ${index ? "border-t border-line" : ""}`}><div className="grid size-10 shrink-0 place-items-center rounded-full bg-[#e9efe9] text-xs font-semibold text-accent">{thread.studentDisplayName.split(/\s+/).map((part) => part[0]).slice(0, 2).join("").toUpperCase()}</div><div className="min-w-0 flex-1"><p className="truncate text-sm font-semibold">{thread.title}</p><p className="mt-1 truncate text-xs text-muted">{thread.studentDisplayName} · {thread.studentEmail}</p></div><div className="flex items-center gap-2 sm:gap-3"><Badge tone={statusToneForThread(thread.status)} mono>{thread.status}</Badge>{mentor ? <><AiReviewBadge review={thread.aiReview} />{thread.aiReview?.status === "READY" && thread.aiReview.isStale ? <Badge tone="amber">Outdated</Badge> : null}</> : null}<span className="hidden whitespace-nowrap text-xs text-muted sm:block">{thread.messageCount} messages</span><span className="hidden whitespace-nowrap text-xs text-muted md:block">{when(thread.lastMessageAt)}</span><ArrowRight size={15} className="text-muted" /></div></Link>)}</div> : repo.role !== "SUBMITTER" ? <div className="mt-5 rounded-xl border border-dashed border-[#d8d6cf] bg-[#faf9f5] px-5 py-12 text-center"><div className="mx-auto grid size-11 place-items-center rounded-xl bg-white text-muted"><Users size={19} /></div><h3 className="mt-3 font-semibold">No submissions yet</h3><p className="mt-1 text-sm text-muted">Student threads will appear here as private conversations.</p></div> : <div className="mt-5 rounded-xl border border-line bg-surface p-5 sm:p-7"><div className="flex items-start gap-3"><div className="grid size-10 shrink-0 place-items-center rounded-lg bg-[#e9efe9] text-accent"><FileText size={18} /></div><div><h3 className="font-semibold">Start your private submission thread</h3><p className="mt-1 text-sm leading-6 text-muted">Only you and this space’s mentors can read your thread.</p></div></div><form className="mt-5 space-y-4" onSubmit={startThread}><Field id="thread-title" label="Submission title"><input id="thread-title" required maxLength={200} className={inputClass} value={title} onChange={(event) => setTitle(event.target.value)} /></Field><Field id="initial-message" label="Opening note" hint="Optional. You can add context or a question for your mentor."><textarea id="initial-message" maxLength={20000} className={textareaClass} value={initialMessage} onChange={(event) => setInitialMessage(event.target.value)} /></Field><Button type="submit" disabled={creating}>{creating ? "Starting thread…" : "Start private thread"}<ArrowRight size={15} /></Button></form></div>}
    </section>;
}

function KnowledgeBase({ repo, active }: { repo: RepoDetail; active: boolean }) {
  const [documents, setDocuments] = useState<RepoDocument[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [visibility, setVisibility] = useState<DocumentVisibility>("STUDENT_SAFE");
  const [file, setFile] = useState<File | null>(null);
  const [dragging, setDragging] = useState(false);
  const [uploading, setUploading] = useState(false);
  const [uploadMessage, setUploadMessage] = useState<string | null>(null);
  const [deleteTarget, setDeleteTarget] = useState<RepoDocument | null>(null);
  const [deleting, setDeleting] = useState(false);
  const [searchQuery, setSearchQuery] = useState("");
  const [searchStrategy, setSearchStrategy] = useState<"hybrid" | "vector_only">("hybrid");
  const [searching, setSearching] = useState(false);
  const [searchError, setSearchError] = useState<string | null>(null);
  const [searchResult, setSearchResult] = useState<RagSearchResponse | null>(null);
  const mentor = canReview(repo.role);
  const canSearch = mentor || repo.studentAiMode !== "OFF";

  const loadDocuments = useCallback(async () => {
    setError(null);
    try { setDocuments(await apiFetch<RepoDocument[]>(`/api/v1/repos/${repo.id}/documents`)); }
    catch (cause) { setError(message(cause, "Documents could not be loaded.")); }
    finally { setLoading(false); }
  }, [repo.id]);
  useEffect(() => { if (!active) return; const timer = window.setTimeout(() => void loadDocuments(), 0); return () => window.clearTimeout(timer); }, [active, loadDocuments]);
  const processing = useMemo(() => documents.some((doc) => ["UPLOADING", "QUEUED", "INDEXING"].includes(doc.ingestionStatus)), [documents]);
  useEffect(() => {
    if (!active || !processing) return;
    const timer = window.setTimeout(() => void loadDocuments(), 2500);
    return () => window.clearTimeout(timer);
  }, [active, processing, loadDocuments, documents]);

  function selectFile(next: File | null) {
    setUploadMessage(null);
    if (!next) { setFile(null); return; }
    if (next.size > 25 * 1024 * 1024) { setFile(null); setUploadMessage("Files must be 25 MB or smaller."); return; }
    const extensionType = extensions[next.name.split(".").pop()?.toLowerCase() ?? ""];
    if (!extensionType || !allowedMime.has(extensionType)) { setFile(null); setUploadMessage("Choose a PDF, DOCX, TXT, Markdown, JPEG, or PNG file."); return; }
    setFile(next);
  }
  function handleDrop(event: DragEvent<HTMLLabelElement>) {
    event.preventDefault(); setDragging(false); selectFile(event.dataTransfer.files[0] ?? null);
  }
  async function uploadDocument(event: FormEvent<HTMLFormElement>) {
    event.preventDefault(); if (!file) return;
    setUploading(true); setError(null); setUploadMessage("Calculating file fingerprint…");
    try {
      const contentType = extensions[file.name.split(".").pop()?.toLowerCase() ?? ""];
      const digest = await crypto.subtle.digest("SHA-256", await file.arrayBuffer());
      const sha256Hex = Array.from(new Uint8Array(digest), (byte) => byte.toString(16).padStart(2, "0")).join("");
      const presigned = await apiFetch<PresignedUpload>(`/api/v1/repos/${repo.id}/documents/presign`, { method: "POST", body: JSON.stringify({ originalFilename: file.name, contentType, byteSize: file.size, sha256Hex, visibility }) });
      setUploadMessage("Uploading directly to private storage…");
      const uploadResponse = await fetch(presigned.uploadUrl, { method: "PUT", headers: presigned.requiredHeaders, body: file, credentials: "omit" });
      if (!uploadResponse.ok) throw new Error(`Storage upload failed (${uploadResponse.status}).`);
      setUploadMessage("Verifying and preparing document…");
      await apiFetch<RepoDocument>(`/api/v1/repos/${repo.id}/documents/${presigned.documentId}/finalize`, { method: "POST" });
      setFile(null); setUploadMessage(`Uploaded · SHA-256 ${sha256Hex.slice(0, 12)}…`); await loadDocuments();
    } catch (cause) {
      setUploadMessage(null); setError(message(cause, cause instanceof Error ? cause.message : "The upload could not be completed."));
    } finally { setUploading(false); }
  }
  async function download(doc: RepoDocument) {
    try {
      const result = await apiFetch<{ downloadUrl: string; expiresInSeconds: number }>(`/api/v1/repos/${repo.id}/documents/${doc.id}/download-url`);
      const anchor = document.createElement("a"); anchor.href = result.downloadUrl; anchor.target = "_blank"; anchor.rel = "noreferrer"; anchor.download = doc.originalFilename; anchor.click();
    } catch (cause) { setError(message(cause, "Download could not be started.")); }
  }
  async function removeDocument() {
    if (!deleteTarget) return; setDeleting(true);
    try { await apiFetch<void>(`/api/v1/repos/${repo.id}/documents/${deleteTarget.id}`, { method: "DELETE" }); setDeleteTarget(null); await loadDocuments(); }
    catch (cause) { setError(message(cause, "Document could not be deleted.")); }
    finally { setDeleting(false); }
  }
  async function searchKnowledge(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!searchQuery.trim() || searching) return;
    setSearching(true); setSearchError(null);
    try {
      const result = await apiFetch<RagSearchResponse>(`/api/v1/repos/${repo.id}/rag/search`, {
        method: "POST",
        body: JSON.stringify({ query: searchQuery.trim(), searchStrategy, topK: 6 }),
      });
      setSearchResult(result);
    } catch (cause) { setSearchError(message(cause, "Knowledge search could not be completed.")); }
    finally { setSearching(false); }
  }

  return <section>
    <div className="flex flex-wrap items-end justify-between gap-3"><div><p className="font-mono text-[10px] uppercase tracking-[.18em] text-muted">REFERENCE MATERIALS</p><h2 className="mt-2 text-2xl font-semibold tracking-[-.035em]">Knowledge base</h2><p className="mt-1 text-sm text-muted">Documents provide context for mentor review and student learning.</p></div><Button variant="secondary" onClick={() => void loadDocuments()} disabled={loading}><RefreshCw size={14} className={processing ? "animate-spin" : ""} /> Refresh</Button></div>
    {error ? <div className="mt-5"><Notice>{error}</Notice></div> : null}
    {uploadMessage ? <div className="mt-5"><Notice tone="info">{uploadMessage}</Notice></div> : null}
    {mentor ? <form onSubmit={uploadDocument} className="mt-5 rounded-xl border border-line bg-surface p-5 sm:p-6">
      <div className="flex items-start gap-3"><div className="grid size-10 shrink-0 place-items-center rounded-lg bg-[#e9efe9] text-accent"><UploadCloud size={19} /></div><div><h3 className="font-semibold">Add knowledge document</h3><p className="mt-1 text-sm leading-5 text-muted">Choose visibility carefully. Student isolation is enforced by PostgreSQL RLS.</p></div></div>
      <label onDragOver={(event) => { event.preventDefault(); setDragging(true); }} onDragLeave={() => setDragging(false)} onDrop={handleDrop} className={`mt-5 flex cursor-pointer flex-col items-center justify-center rounded-lg border border-dashed px-4 py-7 text-center transition ${dragging ? "border-accent bg-[#eef3ee]" : "border-[#d5d3cc] bg-[#faf9f5] hover:border-[#a7b9aa]"}`}>
        <input className="sr-only" type="file" accept=".pdf,.docx,.txt,.md,.markdown,.jpg,.jpeg,.png" onChange={(event) => selectFile(event.target.files?.[0] ?? null)} />
        <UploadCloud size={22} className="text-accent" /><span className="mt-2 text-sm font-semibold">{file ? file.name : "Choose a file or drag it here"}</span><span className="mt-1 text-xs text-muted">PDF, DOCX, TXT, Markdown, JPEG, PNG · up to 25 MB</span>
      </label>
      {file ? <p className="mt-2 font-mono text-[10px] text-muted">{humanSize(file.size)} · {file.type || "type inferred from extension"}</p> : null}
      <div className="mt-4 grid gap-4 sm:grid-cols-[minmax(0,1fr)_auto] sm:items-end"><Field id="visibility" label="Visibility"><select id="visibility" className={inputClass} value={visibility} onChange={(event) => setVisibility(event.target.value as DocumentVisibility)}>{visibilityOptions.map((option) => <option key={option.value} value={option.value}>{option.label}</option>)}</select></Field><Button type="submit" disabled={!file || uploading}><Plus size={14} />{uploading ? "Uploading…" : "Upload document"}</Button></div>
      <p className={`mt-2 text-xs leading-5 ${visibility === "SOLUTION" ? "text-rose-800" : visibility === "RUBRIC" ? "text-amber-800" : "text-muted"}`}>{visibilityOptions.find((option) => option.value === visibility)?.note}</p>
    </form> : <div className="mt-5 flex items-start gap-3 rounded-xl border border-[#e9e2d4] bg-[#fbf8ef] p-4"><LockKeyhole size={16} className="mt-0.5 shrink-0 text-amber-800" /><p className="text-sm leading-6 text-amber-950">Documents marked <span className="font-mono">STUDENT_SAFE</span> are shared as learning resources. Rubric and solution materials remain protected by database-level access policies.</p></div>}

    {canSearch ? <details className="mt-5 rounded-xl border border-line bg-surface group">
      <summary className="flex cursor-pointer list-none items-center gap-3 px-5 py-4 [&::-webkit-details-marker]:hidden"><div className="grid size-9 place-items-center rounded-lg bg-[#e9efe9] text-accent"><Search size={16} /></div><div className="min-w-0 flex-1"><p className="text-sm font-semibold">Test Knowledge Search</p><p className="mt-0.5 text-xs text-muted">Compare hybrid RRF and vector-only results under your repository access.</p></div><Badge mono>{mentor ? "MENTOR" : "STUDENT"}</Badge></summary>
      <div className="border-t border-line px-5 py-4">
        {searchError ? <div className="mb-3"><Notice>{searchError}</Notice></div> : null}
        <form className="grid gap-3 sm:grid-cols-[minmax(0,1fr)_160px_auto] sm:items-end" onSubmit={searchKnowledge}><Field id="rag-query" label="Search query"><textarea id="rag-query" className={`${textareaClass} min-h-20`} required maxLength={2000} placeholder="Ask about a concept, citation, date, or source…" value={searchQuery} onChange={(event) => setSearchQuery(event.target.value)} /></Field><Field id="rag-strategy" label="Search strategy"><select id="rag-strategy" className={inputClass} value={searchStrategy} onChange={(event) => setSearchStrategy(event.target.value as "hybrid" | "vector_only")}><option value="hybrid">Hybrid RRF</option><option value="vector_only">Vector only</option></select></Field><Button type="submit" className="sm:mb-0.5" disabled={!searchQuery.trim() || searching}>{searching ? <RefreshCw size={14} className="animate-spin" /> : <Search size={14} />}{searching ? "Searching…" : "Search"}</Button></form>
        {searchResult ? <div className="mt-4 space-y-3"><div className="flex flex-wrap items-center gap-2 border-b border-line pb-3"><Badge tone="blue">{searchResult.strategy === "hybrid" ? "Hybrid RRF" : "Vector only"}</Badge><span className="text-xs text-muted">{searchResult.chunks.length} passages</span><span className="font-mono text-[10px] text-muted">{searchResult.latencyMs.toFixed(1)} ms</span></div>{searchResult.chunks.length === 0 ? <p className="py-3 text-sm text-muted">No passages matched this query at your access level.</p> : searchResult.chunks.map((chunk) => <article key={chunk.id} className="rounded-lg border border-line bg-[#faf9f5] p-3.5"><div className="flex flex-wrap items-center gap-2"><BookOpenText size={13} className="text-accent" /><p className="min-w-0 flex-1 truncate text-xs font-semibold" title={chunk.sourceFilename}>{chunk.sourceFilename}</p><Badge tone={visibilityTone(chunk.visibility)} mono>{chunk.visibility}</Badge><Badge>Score {chunk.score.toFixed(3)}</Badge>{chunk.pageNumber != null ? <Badge>Page {chunk.pageNumber}</Badge> : null}</div><p className="mt-2 line-clamp-4 whitespace-pre-wrap text-xs leading-5 text-muted">{chunk.content}</p></article>)}</div> : null}
        {!mentor ? <p className="mt-3 text-[10px] leading-5 text-muted">Student search is constrained by repository policy. Hidden solution passages are filtered by PostgreSQL and the API.</p> : null}
      </div>
    </details> : null}

    <div className="mt-6 overflow-hidden rounded-xl border border-line bg-surface">
      <div className="flex items-center justify-between border-b border-line px-5 py-3"><p className="text-sm font-semibold">Space documents</p><span className="font-mono text-[10px] text-muted">{documents.length} TOTAL</span></div>
      {loading ? <div className="space-y-3 p-5">{[1, 2, 3].map((item) => <Skeleton key={item} className="h-14" />)}</div> : documents.length === 0 ? <div className="px-5 py-12 text-center"><FileText className="mx-auto text-[#aaa99f]" size={22} /><p className="mt-3 text-sm font-semibold">No documents yet</p><p className="mt-1 text-xs text-muted">{mentor ? "Upload a reference document to get started." : "Mentor-approved learning materials will appear here."}</p></div> : <div className="divide-y divide-line">
        {documents.map((doc) => <div key={doc.id} className="flex flex-col gap-3 px-4 py-4 sm:flex-row sm:items-center sm:px-5"><div className="grid size-9 shrink-0 place-items-center rounded-lg bg-[#f2f1eb] text-muted"><FileText size={16} /></div><div className="min-w-0 flex-1"><div className="flex flex-wrap items-center gap-2"><p className="max-w-full truncate text-sm font-semibold">{doc.originalFilename}</p><Badge tone={visibilityTone(doc.visibility)} mono>{doc.visibility === "SOLUTION" ? <span className="inline-flex items-center gap-1"><LockKeyhole size={10} />SOLUTION</span> : doc.visibility}</Badge></div><div className="mt-1 flex flex-wrap items-center gap-x-2 gap-y-1 text-[11px] text-muted"><span title={doc.contentType}><Badge>{doc.contentType}</Badge></span><span>·</span><span>{humanSize(doc.byteSize)}</span><span>·</span><span className="font-mono">SHA {doc.sha256Hex.slice(0, 12)}…</span>{doc.pageCount != null ? <><span>·</span><span>{doc.pageCount} pages</span></> : null}</div></div><div className="flex items-center gap-2 pl-12 sm:pl-0"><Badge tone={statusTone(doc.ingestionStatus)} mono><span className="inline-flex items-center gap-1.5">{["QUEUED", "INDEXING", "UPLOADING"].includes(doc.ingestionStatus) ? <RefreshCw size={10} className="animate-spin" /> : null}{doc.ingestionStatus}</span></Badge>{doc.ingestionStatus === "FAILED" ? <span title="Document processing failed. Check the worker status and upload a supported file." className="max-w-24 truncate text-[10px] text-rose-700">Needs attention</span> : null}<Button variant="quiet" className="min-h-8 px-2" aria-label={`Download ${doc.originalFilename}`} title="Download" onClick={() => void download(doc)} disabled={doc.ingestionStatus !== "READY"}><ArrowDownToLine size={15} /></Button>{mentor ? <Button variant="quiet" className="min-h-8 px-2 text-rose-700 hover:text-rose-800" aria-label={`Delete ${doc.originalFilename}`} title="Delete" onClick={() => setDeleteTarget(doc)}><Trash2 size={15} /></Button> : null}</div></div>)}
      </div>}
      {processing ? <div className="flex items-center gap-2 border-t border-line bg-[#fbfaf6] px-5 py-3 text-xs text-muted"><span className="size-1.5 animate-pulse rounded-full bg-amber-600" />Ingestion is running. Status refreshes automatically every 2.5 seconds.</div> : null}
    </div>
    <ConfirmDialog open={Boolean(deleteTarget)} onOpenChange={(open) => { if (!open) setDeleteTarget(null); }} title="Delete this document?" description={`“${deleteTarget?.originalFilename ?? "This document"}” and its indexed chunks will be removed.`} confirmLabel="Delete document" busy={deleting} onConfirm={() => void removeDocument()} />
  </section>;
}

function Members({ repo }: { repo: RepoDetail }) {
  const [members, setMembers] = useState<RepoMember[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [email, setEmail] = useState("");
  const [role, setRole] = useState<"REVIEWER" | "SUBMITTER">("SUBMITTER");
  const [saving, setSaving] = useState(false);
  const [removeTarget, setRemoveTarget] = useState<RepoMember | null>(null);
  const [removing, setRemoving] = useState(false);
  const owner = repo.role === "OWNER";
  const loadMembers = useCallback(async () => {
    setError(null);
    try { setMembers(await apiFetch<RepoMember[]>(`/api/v1/repos/${repo.id}/members`)); }
    catch (cause) { setError(message(cause, "Members could not be loaded.")); }
    finally { setLoading(false); }
  }, [repo.id]);
  useEffect(() => { const timer = window.setTimeout(() => void loadMembers(), 0); return () => window.clearTimeout(timer); }, [loadMembers]);

  async function addMember(event: FormEvent<HTMLFormElement>) {
    event.preventDefault(); setSaving(true); setError(null);
    try { const added = await apiFetch<RepoMember>(`/api/v1/repos/${repo.id}/members`, { method: "POST", body: JSON.stringify({ email: email.trim(), role }) }); setMembers((current) => [...current.filter((member) => member.userId !== added.userId), added].sort((a, b) => a.joinedAt.localeCompare(b.joinedAt))); setEmail(""); }
    catch (cause) { setError(message(cause, "Member could not be added.")); }
    finally { setSaving(false); }
  }
  async function removeMember() {
    if (!removeTarget) return; setRemoving(true);
    try { await apiFetch<void>(`/api/v1/repos/${repo.id}/members/${removeTarget.userId}`, { method: "DELETE" }); setRemoveTarget(null); await loadMembers(); }
    catch (cause) { setError(message(cause, "Member could not be removed.")); }
    finally { setRemoving(false); }
  }

  return <section><div className="flex flex-wrap items-end justify-between gap-3"><div><p className="font-mono text-[10px] uppercase tracking-[.18em] text-muted">PEOPLE &amp; ACCESS</p><h2 className="mt-2 text-2xl font-semibold tracking-[-.035em]">Members</h2><p className="mt-1 text-sm text-muted">Access is scoped to this space and enforced by the API.</p></div><Badge><Users size={12} className="mr-1" />{members.length} members</Badge></div>
    {error ? <div className="mt-5"><Notice>{error}</Notice></div> : null}
    <form onSubmit={addMember} className="mt-5 grid gap-3 rounded-xl border border-line bg-surface p-4 sm:grid-cols-[minmax(0,1fr)_190px_auto] sm:items-end sm:p-5"><Field id="member-email" label="Invite by email"><input id="member-email" type="email" required maxLength={320} className={inputClass} placeholder="person@example.com" value={email} onChange={(event) => setEmail(event.target.value)} /></Field><Field id="member-role" label="Space role"><select id="member-role" className={inputClass} value={role} onChange={(event) => setRole(event.target.value as "REVIEWER" | "SUBMITTER")}><option value="SUBMITTER">SUBMITTER</option>{owner ? <option value="REVIEWER">REVIEWER</option> : null}</select></Field><Button type="submit" disabled={saving}>{saving ? "Adding…" : "Add member"}<Plus size={14} /></Button><p className="text-[11px] leading-5 text-muted sm:col-span-3">{owner ? "Owners can add reviewers and submitters." : "Reviewers can add submitters. Only an owner can grant reviewer access."}</p></form>
    <div className="mt-5 overflow-hidden rounded-xl border border-line bg-surface">{loading ? <div className="space-y-3 p-5">{[1, 2, 3].map((item) => <Skeleton key={item} className="h-12" />)}</div> : members.map((member, index) => <div key={member.userId} className={`flex flex-wrap items-center gap-3 px-4 py-4 sm:px-5 ${index ? "border-t border-line" : ""}`}><div className="grid size-9 shrink-0 place-items-center rounded-full bg-[#f0efe9] text-xs font-semibold text-[#676860]">{member.displayName.trim().split(/\s+/).map((part) => part[0]).slice(0, 2).join("").toUpperCase()}</div><div className="min-w-0 flex-1"><p className="truncate text-sm font-semibold">{member.displayName}</p><p className="truncate text-xs text-muted">{member.email}</p></div>{roleBadge(member.role)}<span className="hidden text-[11px] text-muted sm:block">Joined {new Date(member.joinedAt).toLocaleDateString()}</span><Button variant="quiet" className="min-h-8 px-2 text-rose-700 hover:text-rose-800" aria-label={`Remove ${member.displayName}`} title={member.role === "OWNER" ? "The owner cannot be removed" : "Remove member"} disabled={member.role === "OWNER" || (!owner && member.role !== "SUBMITTER")} onClick={() => setRemoveTarget(member)}><Trash2 size={15} /></Button></div>)}{!loading && members.length === 0 ? <p className="p-8 text-center text-sm text-muted">No members found.</p> : null}</div>
    <ConfirmDialog open={Boolean(removeTarget)} onOpenChange={(open) => { if (!open) setRemoveTarget(null); }} title="Remove this member?" description={`Remove ${removeTarget?.displayName ?? "this person"} from the space? They will lose access immediately.`} confirmLabel="Remove member" busy={removing} onConfirm={() => void removeMember()} />
    </section>;
}
