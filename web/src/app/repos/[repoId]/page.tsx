"use client";

import { useParams } from "next/navigation";
import { RepositoryWorkspace } from "@/components/repository-workspace";

export default function RepositoryPage() {
  const params = useParams<{ repoId: string }>();
  return <RepositoryWorkspace repoId={params.repoId} />;
}
