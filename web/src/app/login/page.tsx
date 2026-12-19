"use client";

import Link from "next/link";
import { useRouter } from "next/navigation";
import { useEffect, useState, type FormEvent } from "react";
import { ArrowLeft, ArrowRight } from "lucide-react";
import { useAuth } from "@/components/auth-provider";
import { ApiError, describeApiError } from "@/lib/api";
import { Button, Field, inputClass, Notice, Skeleton, Wordmark } from "@/components/ui";

export default function LoginPage() {
  const { login, user, isLoading } = useAuth();
  const router = useRouter();
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  useEffect(() => { if (!isLoading && user) router.replace("/repos"); }, [isLoading, user, router]);

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault(); setError(null); setBusy(true);
    try { await login(email.trim(), password); router.replace("/repos"); }
    catch (cause) { setError(cause instanceof ApiError ? describeApiError(cause) : "Unable to sign in right now."); }
    finally { setBusy(false); }
  }

  if (isLoading || user) return <main className="min-h-screen bg-paper px-5 py-8 sm:px-8"><div className="mx-auto max-w-5xl"><Wordmark /><div className="mx-auto mt-20 max-w-[420px] space-y-4 rounded-2xl border border-line bg-surface p-9"><Skeleton className="h-5 w-24" /><Skeleton className="h-9 w-52" /><Skeleton className="h-12" /><Skeleton className="h-12" /></div></div></main>;
  return <main className="min-h-screen bg-paper px-5 py-8 sm:px-8"><div className="mx-auto max-w-5xl"><Link href="/" className="inline-flex items-center gap-2"><Wordmark /></Link><div className="mx-auto mt-12 max-w-[420px] rounded-2xl border border-line bg-surface p-6 shadow-[0_20px_65px_-50px_rgba(0,0,0,.3)] sm:mt-20 sm:p-9"><Link href="/" className="inline-flex items-center gap-1.5 text-xs font-medium text-muted hover:text-ink"><ArrowLeft size={14} /> Back home</Link><p className="mt-7 font-mono text-[10px] uppercase tracking-[.18em] text-accent">Welcome back</p><h1 className="mt-2 text-3xl font-semibold tracking-[-.04em]">Sign in to Margin</h1><p className="mt-2 text-sm leading-6 text-muted">Pick up where you left off with your review spaces.</p>
      <form className="mt-7 space-y-5" onSubmit={submit}>
        {error ? <Notice>{error}</Notice> : null}
        <Field id="email" label="Email address"><input id="email" className={inputClass} type="email" autoComplete="email" required maxLength={320} value={email} onChange={(event) => setEmail(event.target.value)} /></Field>
        <Field id="password" label="Password"><input id="password" className={inputClass} type="password" autoComplete="current-password" required maxLength={128} value={password} onChange={(event) => setPassword(event.target.value)} /></Field>
        <Button className="w-full" type="submit" disabled={busy}>{busy ? "Signing in…" : "Sign in"}<ArrowRight size={15} /></Button>
      </form>
      <p className="mt-6 text-center text-sm text-muted">New to Margin? <Link href="/register" className="font-semibold text-accent hover:underline">Create an account</Link></p>
    </div></div></main>;
}
