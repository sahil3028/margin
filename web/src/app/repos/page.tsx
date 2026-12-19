"use client";

import Link from "next/link";
import { useCallback, useEffect, useState, type FormEvent } from "react";
import { useRouter } from "next/navigation";
import { ArrowRight, BookOpen, FolderPlus, Plus, Search, Sparkles } from "lucide-react";
import { AppShell } from "@/components/app-shell";
import { useAuth } from "@/components/auth-provider";
import { Badge, Button, Field, inputClass, Modal, Notice, Skeleton, textareaClass } from "@/components/ui";
import { apiFetch, ApiError, describeApiError } from "@/lib/api";
import type { RepoRole, RepoSummary, StudentAiMode } from "@/lib/types";

const modeLabels: Record<StudentAiMode, string> = {
  OFF: "AI off",
  CONCEPTS_ONLY: "Concepts only",
  SOCRATIC_HINTS: "Socratic hints",
  FULL_REVIEW: "Full review",
};
const modeDescriptions: Record<StudentAiMode, string> = {
  OFF: "Students cannot use the AI helper.",
  CONCEPTS_ONLY: "Students get general explanations, without repo materials.",
  SOCRATIC_HINTS: "Students get hints grounded in safe resources and approved rubric guidance.",
  FULL_REVIEW: "Students can receive a fuller review grounded in safe resources and rubric guidance.",
};

function slugFromTitle(value: string) {
  return value.toLowerCase().trim().replace(/[^a-z0-9]+/g, "-").replace(/^-|-$/g, "").slice(0, 64);
}

function RoleBadge({ role }: { role: RepoRole }) {
  return <Badge tone={role === "OWNER" ? "green" : role === "REVIEWER" ? "blue" : "neutral"} mono>{role}</Badge>;
}

export default function RepositoriesPage() {
  const { isLoading, user } = useAuth();
  const router = useRouter();
  const [repos, setRepos] = useState<RepoSummary[]>([]);
  const [loadingRepos, setLoadingRepos] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [open, setOpen] = useState(false);
  const [saving, setSaving] = useState(false);
  const [formError, setFormError] = useState<string | null>(null);
  const [title, setTitle] = useState("");
  const [slug, setSlug] = useState("");
  const [slugEdited, setSlugEdited] = useState(false);
  const [description, setDescription] = useState("");
  const [taskPrompt, setTaskPrompt] = useState("");
  const [constraintsMarkdown, setConstraintsMarkdown] = useState("");
  const [studentAiMode, setStudentAiMode] = useState<StudentAiMode>("CONCEPTS_ONLY");

  const loadRepos = useCallback(async () => {
    setError(null);
    try { setRepos(await apiFetch<RepoSummary[]>("/api/v1/repos")); }
    catch (cause) { setError(cause instanceof ApiError ? cause.message : "Spaces could not be loaded."); }
    finally { setLoadingRepos(false); }
  }, []);
  useEffect(() => { if (isLoading || !user) return; const timer = window.setTimeout(() => void loadRepos(), 0); return () => window.clearTimeout(timer); }, [isLoading, user, loadRepos]);
  useEffect(() => { if (!isLoading && !user) router.replace("/login"); }, [isLoading, user, router]);

  async function createRepo(event: FormEvent<HTMLFormElement>) {
    event.preventDefault(); setSaving(true); setFormError(null);
    try {
      const created = await apiFetch<RepoSummary>("/api/v1/repos", {
        method: "POST",
        body: JSON.stringify({ slug: slug.trim(), title: title.trim(), description: description.trim() || null, taskPrompt: taskPrompt.trim(), constraintsMarkdown: constraintsMarkdown.trim() || null, studentAiMode }),
      });
      setOpen(false);
      router.push(`/repos/${created.id}`);
    } catch (cause) {
      setFormError(cause instanceof ApiError ? describeApiError(cause) : "The space could not be created.");
    } finally { setSaving(false); }
  }

  return <AppShell>
    <div className="flex flex-wrap items-end justify-between gap-5">
      <div><p className="font-mono text-[10px] uppercase tracking-[.2em] text-muted">YOUR WORKSPACE</p><h1 className="mt-2 text-3xl font-semibold tracking-[-.045em] sm:text-4xl">Spaces</h1><p className="mt-2 text-sm text-muted">Private places for work, context, and thoughtful review.</p></div>
      <Modal open={open} onOpenChange={setOpen} title="Create a space" description="Give your work a clear home. You can invite reviewers and students next." trigger={<Button><Plus size={16} /> New space</Button>}>
        <form onSubmit={createRepo} className="space-y-4">
          {formError ? <Notice>{formError}</Notice> : null}
          <Field id="space-title" label="Space name"><input id="space-title" required maxLength={200} className={inputClass} placeholder="e.g. Field notes & methods" value={title} onChange={(event) => { const value = event.target.value; setTitle(value); if (!slugEdited) setSlug(slugFromTitle(value)); }} /></Field>
          <Field id="space-slug" label="URL slug" hint="3–64 lowercase letters, numbers, and single hyphens."><div className="flex items-center rounded-lg border border-line bg-white focus-within:ring-2 focus-within:ring-[#d9e7dd]"><span className="pl-3 text-xs text-muted">/</span><input id="space-slug" required minLength={3} maxLength={64} pattern="[a-z0-9]+(?:-[a-z0-9]+)*" className="w-full bg-transparent px-2 py-2.5 font-mono text-sm outline-none" value={slug} onChange={(event) => { setSlug(event.target.value); setSlugEdited(true); }} /></div></Field>
          <Field id="space-description" label="Description"><textarea id="space-description" maxLength={5000} className={`${textareaClass} min-h-20`} placeholder="A short note about this space" value={description} onChange={(event) => setDescription(event.target.value)} /></Field>
          <Field id="task-prompt" label="Task prompt" hint="Markdown is supported."><textarea id="task-prompt" required maxLength={50000} className={textareaClass} placeholder="What should learners work on?" value={taskPrompt} onChange={(event) => setTaskPrompt(event.target.value)} /></Field>
          <Field id="constraints" label="Private mentor rubric & constraints" hint="Only owners and reviewers can read this. Students cannot access hidden rubric or solution chunks."><textarea id="constraints" maxLength={100000} className={textareaClass} placeholder="What should reviewers look for?" value={constraintsMarkdown} onChange={(event) => setConstraintsMarkdown(event.target.value)} /></Field>
          <Field id="ai-mode" label="Student AI mode"><select id="ai-mode" className={inputClass} value={studentAiMode} onChange={(event) => setStudentAiMode(event.target.value as StudentAiMode)}>{Object.entries(modeLabels).map(([value, label]) => <option value={value} key={value}>{label} — {modeDescriptions[value as StudentAiMode]}</option>)}</select></Field>
          <div className="flex justify-end gap-2 border-t border-line pt-4"><Button variant="secondary" type="button" onClick={() => setOpen(false)}>Cancel</Button><Button type="submit" disabled={saving || slug.length < 3 || !taskPrompt.trim()}>{saving ? "Creating…" : "Create space"}</Button></div>
        </form>
      </Modal>
    </div>

    <div className="mt-9 flex items-center justify-between border-b border-line pb-3"><div className="flex items-center gap-2 text-sm font-semibold"><BookOpen size={16} /> Your spaces <span className="rounded-md bg-[#eae8e1] px-1.5 py-0.5 font-mono text-[10px] text-muted">{repos.length}</span></div><div className="hidden items-center gap-2 text-xs text-muted sm:flex"><Search size={14} /> Personal and shared spaces</div></div>
    {error ? <div className="mt-6"><Notice>{error} <button onClick={() => void loadRepos()} className="ml-2 font-semibold underline">Try again</button></Notice></div> : null}
    {loadingRepos ? <div className="mt-5 grid gap-3 md:grid-cols-2">{Array.from({ length: 4 }, (_, index) => <Skeleton key={index} className="h-44 rounded-xl" />)}</div> : repos.length === 0 ? <div className="mt-6 rounded-2xl border border-dashed border-[#d8d6cf] bg-[#faf9f5] px-6 py-14 text-center"><div className="mx-auto grid size-12 place-items-center rounded-xl bg-[#e9efe9] text-accent"><FolderPlus size={21} /></div><h2 className="mt-4 text-lg font-semibold">Your first space starts here</h2><p className="mx-auto mt-2 max-w-sm text-sm leading-6 text-muted">Create a private space for a project, course, or anything you want thoughtful feedback on.</p><Button className="mt-5" onClick={() => setOpen(true)}><Plus size={15} /> Create a space</Button></div> : <div className="mt-5 grid gap-3 md:grid-cols-2">
      {repos.map((repo) => <Link key={repo.id} href={`/repos/${repo.id}`} className="group rounded-xl border border-line bg-surface p-5 transition hover:-translate-y-0.5 hover:border-[#c8d2c9] hover:shadow-[0_12px_35px_-30px_rgba(20,50,35,.5)] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#94b7a4] sm:p-6"><div className="flex items-start justify-between gap-3"><div className="min-w-0"><p className="font-mono text-[10px] uppercase tracking-[.14em] text-muted">/{repo.slug}</p><h2 className="mt-2 truncate text-lg font-semibold tracking-[-.025em] group-hover:text-accent">{repo.title}</h2></div><ArrowRight size={17} className="mt-1 shrink-0 text-muted transition group-hover:translate-x-0.5 group-hover:text-accent" /></div><p className="mt-3 line-clamp-2 min-h-10 text-sm leading-5 text-muted">{repo.description || "A private space for shared work and review."}</p><div className="mt-5 flex flex-wrap items-center gap-2 border-t border-line pt-4"><RoleBadge role={repo.role} /><Badge tone="neutral"><Sparkles size={11} className="mr-1" />{modeLabels[repo.studentAiMode]}</Badge></div></Link>)}
    </div>}
    <p className="mt-9 text-center font-mono text-[10px] uppercase tracking-[.16em] text-[#a09f98]">Private work, shared with care</p>
  </AppShell>;
}
