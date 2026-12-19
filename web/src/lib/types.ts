export type RepoRole = "OWNER" | "REVIEWER" | "SUBMITTER";
export type StudentAiMode = "OFF" | "CONCEPTS_ONLY" | "SOCRATIC_HINTS" | "FULL_REVIEW";
export type DocumentVisibility = "STUDENT_SAFE" | "RUBRIC" | "SOLUTION";
export type IngestionStatus = "UPLOADING" | "QUEUED" | "INDEXING" | "READY" | "FAILED";
export type ThreadStatus = "OPEN" | "CHANGES_REQUESTED" | "APPROVED" | "CLOSED";

export interface User {
  id: string;
  email: string;
  displayName: string;
}

export interface AuthResponse {
  accessToken: string;
  expiresInSeconds: number;
  user: User;
}

export interface CurrentUser extends User {
  createdAt: string;
}

export interface RepoSummary {
  id: string;
  ownerId: string;
  slug: string;
  title: string;
  description: string | null;
  taskPrompt: string;
  constraintsMarkdown: string | null;
  studentAiMode: StudentAiMode;
  role: RepoRole;
  createdAt: string;
  updatedAt: string;
}

export type RepoDetail = RepoSummary;

export interface RepoMember {
  userId: string;
  email: string;
  displayName: string;
  role: RepoRole;
  joinedAt: string;
}

export interface RepoDocument {
  id: string;
  repoId: string;
  originalFilename: string;
  contentType: string;
  byteSize: number;
  sha256Hex: string;
  visibility: DocumentVisibility;
  ingestionStatus: IngestionStatus;
  pageCount: number | null;
  createdAt: string;
  updatedAt: string;
}

export interface ThreadSummary {
  id: string;
  repoId: string;
  studentId: string;
  studentDisplayName: string;
  studentEmail: string;
  title: string;
  status: ThreadStatus;
  lastMessageAt: string;
  messageCount: number;
  aiReview: ThreadAiReview | null;
}

export interface ThreadResponse {
  id: string;
  repoId: string;
  studentId: string;
  studentDisplayName: string;
  studentEmail: string;
  title: string;
  status: ThreadStatus;
  lastMessageAt: string;
  createdAt: string;
  updatedAt: string;
  aiReview: ThreadAiReview | null;
}

export type ThreadAiReviewStatus = "QUEUED" | "RUNNING" | "READY" | "FAILED";
export type ThreadAiReviewVerdict = "CORRECT" | "WRONG";

export interface ThreadAiReviewSource {
  filename: string;
  pageNumber: number | null;
  visibility: DocumentVisibility;
}

export interface ThreadAiReview {
  status: ThreadAiReviewStatus;
  verdict: ThreadAiReviewVerdict | null;
  shortNote: string | null;
  sources: ThreadAiReviewSource[];
  updatedAt: string;
  errorMessage: string | null;
  isStale: boolean;
}

export interface QueuedAiReviewResponse {
  queuedCount: number;
  threadIds: string[];
}

export interface AttachmentSummary {
  id: string;
  originalFilename: string;
  contentType: string;
  byteSize: number;
  status: string;
}

export interface MessageResponse {
  id: string;
  threadId: string;
  senderId: string | null;
  senderDisplayName: string | null;
  senderType: "USER" | "AI_MENTOR_DRAFT" | "AI_STUDENT_HELPER";
  body: string;
  createdAt: string;
  attachments: AttachmentSummary[];
}

export interface MessagePage {
  items: MessageResponse[];
  nextCursor: string | null;
  hasMore: boolean;
}

export interface AttachmentPresignResponse {
  attachmentId: string;
  uploadUrl: string;
  expiresInSeconds: number;
  requiredHeaders: Record<string, string>;
}

export interface AttachmentResponse {
  id: string;
  threadId: string;
  originalFilename: string;
  contentType: string;
  byteSize: number;
  status: string;
  createdAt: string;
}

export interface RagSearchChunk {
  id: string;
  documentId: string;
  visibility: DocumentVisibility;
  content: string;
  pageNumber: number | null;
  tokenCount: number | null;
  sourceFilename: string;
  score: number;
}

export interface RagSearchResponse {
  chunks: RagSearchChunk[];
  strategy: "hybrid" | "vector_only";
  latencyMs: number;
}

export interface AiSource {
  chunkId: string;
  documentId: string;
  visibility: DocumentVisibility;
  filename: string;
  pageNumber: number | null;
}

export interface AiSourcesEvent {
  sources: AiSource[];
}

export interface AiTokenEvent {
  text: string;
}

export interface AiVerdictCriterion {
  criterion: string;
  verdict: string;
  evidence: Array<{ chunkId: string; visibility: DocumentVisibility; excerpt: string }>;
  suggestion: string;
}

export interface AiVerdict {
  overallStatus: string;
  criteria: AiVerdictCriterion[];
}

export interface AiVerdictEvent {
  verdict: AiVerdict;
}

export interface AiDoneEvent {
  ok: boolean;
  refused?: boolean;
}

export interface AiErrorEvent {
  message?: string;
  detail?: string;
  status?: number;
}

export interface AiResponseHeaders {
  rateLimitLimit: number | null;
  rateLimitRemaining: number | null;
  traceId: string | null;
}

export interface ProblemDetail {
  type?: string;
  title?: string;
  status?: number;
  detail?: string;
  instance?: string;
  errors?: Record<string, string>;
}

export interface PresignedUpload {
  documentId: string;
  uploadUrl: string;
  expiresInSeconds: number;
  requiredHeaders: Record<string, string>;
}

export interface DownloadUrl {
  downloadUrl: string;
  expiresInSeconds: number;
}
