"use client";

import Link from "next/link";
import { useRouter } from "next/navigation";
import { LogOut } from "lucide-react";
import { useAuth } from "@/components/auth-provider";
import { Button, Wordmark } from "@/components/ui";

export function AppShell({ children, current = "Spaces" }: { children: React.ReactNode; current?: string }) {
  const { user, isLoading, logout } = useAuth();
  const router = useRouter();
  const signOut = async () => {
    try { await logout(); }
    finally { router.replace("/"); }
  };

  if (isLoading) return <div className="min-h-screen bg-paper"><div className="mx-auto max-w-6xl px-5 py-6"><Wordmark /></div><div className="mx-auto max-w-6xl px-5 pt-16"><div className="h-8 w-56 animate-pulse rounded bg-[#e9e7e0]" /></div></div>;
  if (!user) return <div className="grid min-h-[70vh] place-items-center text-sm text-muted">Returning to sign in…</div>;

  return <div className="min-h-screen bg-paper">
    <header className="sticky top-0 z-20 border-b border-line bg-paper/90 backdrop-blur">
      <div className="mx-auto flex h-[68px] max-w-6xl items-center justify-between gap-4 px-5 sm:px-8">
        <div className="flex items-center gap-7"><Link href="/repos" aria-label="Margin home"><Wordmark /></Link><Link href="/repos" className={`hidden text-sm sm:block ${current === "Spaces" ? "font-semibold text-ink" : "text-muted hover:text-ink"}`}>Spaces</Link></div>
        <div className="flex min-w-0 items-center gap-3">
          <div className="hidden text-right sm:block"><p className="max-w-48 truncate text-sm font-medium">{user.displayName}</p><p className="max-w-48 truncate text-xs text-muted">{user.email}</p></div>
          <Button variant="quiet" onClick={() => { void signOut().catch(() => router.replace("/")); }} className="px-2.5"><LogOut size={16} /><span className="hidden sm:inline">Sign out</span></Button>
        </div>
      </div>
    </header>
    <main className="mx-auto max-w-6xl px-5 py-9 sm:px-8 sm:py-12">{children}</main>
  </div>;
}
