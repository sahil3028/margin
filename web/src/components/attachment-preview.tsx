"use client";

import Image from "next/image";
import { useState } from "react";
import { ArrowDownToLine, FileText, Image as ImageIcon, LoaderCircle, RefreshCw } from "lucide-react";
import { Badge, Button, Modal } from "@/components/ui";
import { apiFetch } from "@/lib/api";
import type { AttachmentSummary, DownloadUrl } from "@/lib/types";

function humanSize(bytes: number) {
  return bytes < 1024 * 1024 ? `${(bytes / 1024).toFixed(0)} KB` : `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

function isImage(contentType: string) {
  return ["image/jpeg", "image/png", "image/webp"].includes(contentType);
}

export function AttachmentPreview({ attachment }: { attachment: AttachmentSummary }) {
  const [open, setOpen] = useState(false);
  const [url, setUrl] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [failed, setFailed] = useState(false);
  const image = isImage(attachment.contentType);

  async function getFreshUrl() {
    setLoading(true);
    setFailed(false);
    try {
      const response = await apiFetch<DownloadUrl>(`/api/v1/attachments/${attachment.id}/download-url`);
      setUrl(response.downloadUrl);
      return response.downloadUrl;
    } catch {
      setFailed(true);
      return null;
    } finally { setLoading(false); }
  }

  async function openPreview() {
    const fresh = await getFreshUrl();
    if (fresh) setOpen(true);
  }

  async function download() {
    const fresh = await getFreshUrl();
    if (!fresh) return;
    const anchor = document.createElement("a");
    anchor.href = fresh;
    anchor.target = "_blank";
    anchor.rel = "noreferrer";
    anchor.download = attachment.originalFilename;
    anchor.click();
  }

  return <>
    <div className="flex min-w-0 items-center gap-3 rounded-lg border border-line bg-white p-3">
      <div className="grid size-9 shrink-0 place-items-center rounded-lg bg-[#f1f0ea] text-muted">{image ? <ImageIcon size={17} /> : <FileText size={17} />}</div>
      <div className="min-w-0 flex-1"><p className="truncate text-xs font-semibold">{attachment.originalFilename}</p><p className="mt-1 flex items-center gap-1.5 text-[10px] text-muted">{humanSize(attachment.byteSize)} <span>·</span><Badge>{attachment.contentType.split("/").at(-1)?.toUpperCase()}</Badge></p></div>
      {image ? <Button type="button" variant="quiet" className="min-h-8 px-2.5 text-xs" disabled={loading} onClick={() => void openPreview()}>{loading ? <LoaderCircle className="animate-spin" size={14} /> : "Preview"}</Button> : <Button type="button" variant="quiet" className="min-h-8 px-2.5" title="Download attachment" aria-label={`Download ${attachment.originalFilename}`} disabled={loading} onClick={() => void download()}>{loading ? <LoaderCircle className="animate-spin" size={14} /> : <ArrowDownToLine size={15} />}</Button>}
    </div>
    {failed ? <p role="alert" className="mt-1 text-[11px] text-rose-700">A fresh secure file link could not be created. Try again.</p> : null}
    {image ? <Modal open={open} onOpenChange={setOpen} title={attachment.originalFilename} description={`Secure preview · ${humanSize(attachment.byteSize)}`}>
      <div className="relative grid min-h-64 place-items-center overflow-hidden rounded-xl bg-[#242722] sm:min-h-[55vh]">
        {url && !failed ? <Image src={url} alt={attachment.originalFilename} fill unoptimized sizes="(max-width: 800px) 92vw, 760px" className="object-contain" onError={() => setFailed(true)} /> : <div className="px-5 text-center text-white"><p className="text-sm">This preview link may have expired.</p><Button type="button" variant="secondary" className="mt-3" disabled={loading} onClick={() => void getFreshUrl()}><RefreshCw size={14} /> Refresh preview</Button></div>}
      </div>
    </Modal> : null}
  </>;
}
