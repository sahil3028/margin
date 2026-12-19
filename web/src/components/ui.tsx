"use client";

import * as Dialog from "@radix-ui/react-dialog";
import * as AlertDialog from "@radix-ui/react-alert-dialog";
import { clsx, type ClassValue } from "clsx";
import { twMerge } from "tailwind-merge";
import { X } from "lucide-react";
import type { ReactNode } from "react";

export function cn(...values: ClassValue[]) {
  return twMerge(clsx(values));
}

export function Button({ className, variant = "primary", ...props }: React.ButtonHTMLAttributes<HTMLButtonElement> & { variant?: "primary" | "secondary" | "quiet" | "danger" }) {
  const variants = {
    primary: "bg-accent text-white hover:bg-[#17372d] disabled:bg-[#8d9b91]",
    secondary: "border border-line bg-white text-ink hover:bg-[#f6f5f1] disabled:opacity-50",
    quiet: "text-muted hover:bg-[#f0efe9] hover:text-ink disabled:opacity-50",
    danger: "bg-[#a33732] text-white hover:bg-[#862d29] disabled:opacity-50",
  };
  return <button className={cn("inline-flex min-h-10 items-center justify-center gap-2 rounded-lg px-4 py-2 text-sm font-semibold transition-colors disabled:cursor-not-allowed", variants[variant], className)} {...props} />;
}

export function Badge({ children, tone = "neutral", mono = false }: { children: ReactNode; tone?: "neutral" | "green" | "amber" | "rose" | "blue"; mono?: boolean }) {
  const tones = {
    neutral: "border-zinc-200 bg-zinc-100 text-zinc-700",
    green: "border-emerald-200 bg-emerald-50 text-emerald-800",
    amber: "border-amber-200 bg-amber-50 text-amber-800",
    rose: "border-rose-200 bg-rose-50 text-rose-800",
    blue: "border-sky-200 bg-sky-50 text-sky-800",
  };
  return <span className={cn("inline-flex items-center rounded-md border px-2 py-1 text-[11px] font-semibold", tones[tone], mono && "font-mono tracking-wide")}>{children}</span>;
}

export function Field({ label, hint, error, id, children }: { label: string; hint?: string; error?: string; id: string; children: ReactNode }) {
  return <div className="space-y-1.5">
    <label htmlFor={id} className="block text-sm font-semibold text-ink">{label}</label>
    {children}
    {error ? <p className="text-xs text-rose-700">{error}</p> : hint ? <p className="text-xs leading-5 text-muted">{hint}</p> : null}
  </div>;
}

export const inputClass = "w-full rounded-lg border border-line bg-white px-3.5 py-2.5 text-sm text-ink placeholder:text-[#a3a39c] outline-none transition focus:border-[#88a495] focus:ring-2 focus:ring-[#d9e7dd]";
export const textareaClass = `${inputClass} min-h-28 resize-y leading-6`;

export function Notice({ children, tone = "error" }: { children: ReactNode; tone?: "error" | "info" | "success" }) {
  const styles = { error: "border-rose-200 bg-rose-50 text-rose-900", info: "border-sky-200 bg-sky-50 text-sky-900", success: "border-emerald-200 bg-emerald-50 text-emerald-900" };
  return <div role={tone === "error" ? "alert" : "status"} className={cn("rounded-lg border px-4 py-3 text-sm leading-6", styles[tone])}>{children}</div>;
}

export function Modal({ open, onOpenChange, title, description, children, trigger }: { open: boolean; onOpenChange: (open: boolean) => void; title: string; description?: string; children: ReactNode; trigger?: ReactNode }) {
  return <Dialog.Root open={open} onOpenChange={onOpenChange}>
    {trigger ? <Dialog.Trigger asChild>{trigger}</Dialog.Trigger> : null}
    <Dialog.Portal>
      <Dialog.Overlay className="fixed inset-0 z-40 bg-zinc-950/35 backdrop-blur-[2px]" />
      <Dialog.Content className="fixed left-1/2 top-1/2 z-50 max-h-[90vh] w-[min(94vw,620px)] -translate-x-1/2 -translate-y-1/2 overflow-y-auto rounded-2xl border border-line bg-surface p-6 shadow-2xl focus:outline-none sm:p-8">
        <div className="mb-6 flex items-start justify-between gap-4">
          <div><Dialog.Title className="text-xl font-semibold tracking-tight">{title}</Dialog.Title>{description ? <Dialog.Description className="mt-1 text-sm leading-6 text-muted">{description}</Dialog.Description> : null}</div>
          <Dialog.Close aria-label="Close dialog" className="rounded-md p-1.5 text-muted hover:bg-paper"><X size={18} /></Dialog.Close>
        </div>
        {children}
      </Dialog.Content>
    </Dialog.Portal>
  </Dialog.Root>;
}

export function ConfirmDialog({ open, onOpenChange, title, description, confirmLabel = "Delete", onConfirm, busy = false }: { open: boolean; onOpenChange: (open: boolean) => void; title: string; description: string; confirmLabel?: string; onConfirm: () => void; busy?: boolean }) {
  return <AlertDialog.Root open={open} onOpenChange={onOpenChange}>
    <AlertDialog.Portal>
      <AlertDialog.Overlay className="fixed inset-0 z-40 bg-zinc-950/35 backdrop-blur-[2px]" />
      <AlertDialog.Content className="fixed left-1/2 top-1/2 z-50 w-[min(92vw,440px)] -translate-x-1/2 -translate-y-1/2 rounded-2xl border border-line bg-surface p-6 shadow-2xl focus:outline-none">
        <AlertDialog.Title className="text-lg font-semibold">{title}</AlertDialog.Title>
        <AlertDialog.Description className="mt-2 text-sm leading-6 text-muted">{description}</AlertDialog.Description>
        <div className="mt-6 flex justify-end gap-2">
          <AlertDialog.Cancel asChild><Button variant="secondary">Cancel</Button></AlertDialog.Cancel>
          <AlertDialog.Action asChild><Button variant="danger" disabled={busy} onClick={(event) => { event.preventDefault(); onConfirm(); }}>{busy ? "Working…" : confirmLabel}</Button></AlertDialog.Action>
        </div>
      </AlertDialog.Content>
    </AlertDialog.Portal>
  </AlertDialog.Root>;
}

export function Wordmark({ compact = false }: { compact?: boolean }) {
  return <span className="inline-flex items-center gap-2.5 font-semibold tracking-[-0.04em] text-ink">
    <span className="grid size-8 place-items-center rounded-lg bg-accent text-sm font-bold text-white">M</span>
    {!compact ? <span className="text-lg">Margin</span> : null}
  </span>;
}

export function Skeleton({ className = "" }: { className?: string }) {
  return <div className={cn("animate-pulse rounded-md bg-[#e9e7e0]", className)} aria-hidden="true" />;
}
