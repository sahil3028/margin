"use client";

import Link from "next/link";
import { useEffect } from "react";
import { useRouter } from "next/navigation";
import { ArrowRight, LockKeyhole, MessageSquareText, Sparkles } from "lucide-react";
import { useAuth } from "@/components/auth-provider";
import { Button, Skeleton, Wordmark } from "@/components/ui";

export default function LandingPage() {
  const { user, isLoading } = useAuth();
  const router = useRouter();
  useEffect(() => { if (!isLoading && user) router.replace("/repos"); }, [isLoading, user, router]);

  if (isLoading || user) return <main className="min-h-screen bg-paper px-5 py-8 sm:px-8"><div className="mx-auto max-w-6xl"><Wordmark /><div className="mt-24 grid gap-10 lg:grid-cols-2"><Skeleton className="h-72 rounded-2xl" /><Skeleton className="h-72 rounded-2xl" /></div></div></main>;
  return <main className="min-h-screen overflow-hidden bg-paper">
    <nav className="mx-auto flex h-[76px] max-w-6xl items-center justify-between px-5 sm:px-8"><Link href="/"><Wordmark /></Link><div className="flex items-center gap-2"><Link href="/login" className="px-3 py-2 text-sm font-medium text-muted hover:text-ink">Log in</Link><Link href="/register"><Button className="min-h-9 px-3.5">Create account <ArrowRight size={15} /></Button></Link></div></nav>
    <section className="mx-auto grid max-w-6xl items-center gap-14 px-5 pb-20 pt-12 sm:px-8 sm:pb-28 sm:pt-20 lg:grid-cols-[1.05fr_.95fr]">
      <div className="max-w-xl">
        <div className="mb-6 inline-flex items-center gap-2 rounded-full border border-[#d8ddd5] bg-[#eef1eb] px-3 py-1.5 text-xs font-semibold tracking-wide text-accent"><span className="size-1.5 rounded-full bg-accent" /> PRIVATE REVIEW SPACES</div>
        <h1 className="text-5xl font-semibold leading-[1.05] tracking-[-0.06em] text-ink sm:text-6xl">Good work grows<br />with <span className="font-serif font-normal italic text-accent">good feedback.</span></h1>
        <p className="mt-6 max-w-lg text-base leading-7 text-muted sm:text-lg sm:leading-8">A focused home for mentors and learners to share work, keep sensitive guidance private, and move each submission forward.</p>
        <div className="mt-8 flex flex-wrap items-center gap-3"><Link href={user ? "/repos" : "/register"}><Button className="min-h-12 px-5">Start a private space <ArrowRight size={16} /></Button></Link><Link href="/login" className="px-3 py-3 text-sm font-semibold text-ink hover:text-accent">Sign in</Link></div>
        <div className="mt-12 flex flex-wrap gap-x-6 gap-y-3 border-t border-line pt-5 text-xs text-muted"><span className="inline-flex items-center gap-2"><LockKeyhole size={14} /> Private by default</span><span className="inline-flex items-center gap-2"><MessageSquareText size={14} /> One-to-one reviews</span><span className="inline-flex items-center gap-2"><Sparkles size={14} /> Mentor-controlled AI</span></div>
      </div>
      <div className="relative mx-auto w-full max-w-[500px]">
        <div className="absolute -right-5 -top-8 size-40 rounded-full bg-[#e4e9df] blur-3xl" />
        <div className="relative rotate-[1deg] rounded-2xl border border-[#dfddd5] bg-surface p-5 shadow-[0_28px_80px_-40px_rgba(37,45,37,.35)] sm:p-7">
          <div className="flex items-start justify-between border-b border-line pb-4"><div><p className="font-mono text-[10px] uppercase tracking-[.18em] text-muted">SPACE / FIELD-NOTES</p><h2 className="mt-2 text-lg font-semibold">Field notes &amp; methods</h2></div><span className="rounded-md border border-emerald-200 bg-emerald-50 px-2 py-1 font-mono text-[10px] text-emerald-800">REVIEWER</span></div>
          <div className="space-y-4 py-5"><div className="h-2 w-24 rounded bg-[#e7e4db]" /><div className="space-y-2"><div className="h-2 w-full rounded bg-[#efede6]" /><div className="h-2 w-[92%] rounded bg-[#efede6]" /><div className="h-2 w-[76%] rounded bg-[#efede6]" /></div><div className="rounded-xl border border-[#e6e3dc] bg-[#faf9f5] p-4"><div className="flex items-center gap-2"><span className="size-2 rounded-full bg-[#71927b]" /><p className="text-xs font-semibold">Private mentor note</p><span className="ml-auto font-mono text-[9px] text-muted">HIDDEN FROM STUDENTS</span></div><div className="mt-3 h-2 w-[86%] rounded bg-[#e7e4db]" /><div className="mt-2 h-2 w-[66%] rounded bg-[#e7e4db]" /></div><div className="flex items-center gap-3 rounded-xl border border-line bg-white px-4 py-3"><span className="grid size-8 place-items-center rounded-full bg-[#e9efe9] text-xs font-semibold text-accent">AL</span><div className="min-w-0 flex-1"><p className="text-xs font-semibold">Avery Lewis</p><p className="mt-1 truncate text-[11px] text-muted">I revised the analysis based on your notes.</p></div><span className="font-mono text-[9px] text-muted">2H AGO</span></div></div>
          <div className="flex items-center justify-between rounded-lg bg-[#f3f2ec] px-3.5 py-3 text-xs"><span className="text-muted">Student AI mode</span><span className="font-mono font-semibold text-accent">SOCRATIC_HINTS</span></div>
        </div>
        <p className="mt-5 text-center font-mono text-[10px] uppercase tracking-[.2em] text-muted">A quieter place to do meaningful work</p>
      </div>
    </section>
  </main>;
}
