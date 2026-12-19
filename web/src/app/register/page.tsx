"use client";

import Link from "next/link";
import { useRouter } from "next/navigation";
import { useEffect, useState, type FormEvent } from "react";
import { ArrowLeft, ArrowRight } from "lucide-react";
import { useAuth } from "@/components/auth-provider";
import { ApiError, describeApiError } from "@/lib/api";
import { Button, Field, inputClass, Notice, Skeleton, Wordmark } from "@/components/ui";

export default function RegisterPage() {
  const { register, user, isLoading } = useAuth();
  const router = useRouter();
  const [email, setEmail] = useState("");
  const [displayName, setDisplayName] = useState("");
  const [password, setPassword] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  useEffect(() => { if (!isLoading && user) router.replace("/repos"); }, [isLoading, user, router]);

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault(); setError(null);
    if (displayName.trim().length < 1 || displayName.trim().length > 100) { setError("Display name must be between 1 and 100 characters."); return; }
    if (password.length < 10 || password.length > 128) { setError("Password must be between 10 and 128 characters."); return; }
    setBusy(true);
    try { await register(email.trim(), displayName.trim(), password); router.replace("/repos"); }
    catch (cause) { setError(cause instanceof ApiError ? describeApiError(cause) : "Unable to create your account right now."); }
    finally { setBusy(false); }
  }

  if (isLoading || user) return <main className="min-h-screen bg-paper px-5 py-8 sm:px-8"><div className="mx-auto max-w-5xl"><Wordmark /><div className="mx-auto mt-16 max-w-[440px] space-y-4 rounded-2xl border border-line bg-surface p-9"><Skeleton className="h-5 w-24" /><Skeleton className="h-9 w-52" /><Skeleton className="h-12" /><Skeleton className="h-12" /><Skeleton className="h-12" /></div></div></main>;
  return <main className="min-h-screen bg-paper px-5 py-8 sm:px-8"><div className="mx-auto max-w-5xl"><Link href="/" className="inline-flex items-center gap-2"><Wordmark /></Link><div className="mx-auto mt-10 max-w-[440px] rounded-2xl border border-line bg-surface p-6 shadow-[0_20px_65px_-50px_rgba(0,0,0,.3)] sm:mt-14 sm:p-9"><Link href="/" className="inline-flex items-center gap-1.5 text-xs font-medium text-muted hover:text-ink"><ArrowLeft size={14} /> Back home</Link><p className="mt-7 font-mono text-[10px] uppercase tracking-[.18em] text-accent">Make room for good feedback</p><h1 className="mt-2 text-3xl font-semibold tracking-[-.04em]">Create your account</h1><p className="mt-2 text-sm leading-6 text-muted">Your private review spaces start here.</p>
      <form className="mt-7 space-y-5" onSubmit={submit}>
        {error ? <Notice>{error}</Notice> : null}
        <Field id="displayName" label="Your name"><input id="displayName" className={inputClass} autoComplete="name" required maxLength={100} value={displayName} onChange={(event) => setDisplayName(event.target.value)} /></Field>
        <Field id="email" label="Email address"><input id="email" className={inputClass} type="email" autoComplete="email" required maxLength={320} value={email} onChange={(event) => setEmail(event.target.value)} /></Field>
        <Field id="password" label="Password" hint="Use 10–128 characters. A password manager works well here."><input id="password" className={inputClass} type="password" autoComplete="new-password" required minLength={10} maxLength={128} value={password} onChange={(event) => setPassword(event.target.value)} /></Field>
        <Button className="w-full" type="submit" disabled={busy}>{busy ? "Creating account…" : "Create account"}<ArrowRight size={15} /></Button>
      </form>
      <p className="mt-6 text-center text-sm text-muted">Already have an account? <Link href="/login" className="font-semibold text-accent hover:underline">Sign in</Link></p>
    </div></div></main>;
}
