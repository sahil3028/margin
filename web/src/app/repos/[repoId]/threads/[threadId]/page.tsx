"use client";

import { useParams } from "next/navigation";
import { ThreadWorkspace } from "@/components/thread-workspace";

export default function ThreadWorkspacePage() {
  const params = useParams<{ repoId: string; threadId: string }>();
  return <ThreadWorkspace repoId={params.repoId} threadId={params.threadId} />;
}
