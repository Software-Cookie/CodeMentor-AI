// TypeScript mirrors of the backend's JSON responses (records in dev.codementor.*).

export interface Session {
  token: string;
  email: string;
  role: "USER" | "ADMIN";
}

export interface Repo {
  id: number;
  ownerId: number;
  name: string;
  source: "GITHUB" | "UPLOAD";
  githubOwner?: string;
  githubName?: string;
  gitRef?: string;
  commitSha?: string;
  shared: boolean;
  status: "NEW" | "INDEXING" | "READY" | "FAILED";
  indexVersion: number;
  fileCount: number;
  chunkCount: number;
  updatedAt?: string;
}

export interface IngestionJob {
  id: number;
  repoId: number;
  status: "QUEUED" | "RUNNING" | "SUCCEEDED" | "FAILED";
  totalFiles: number;
  processedFiles: number;
  skippedFiles: number;
  deletedFiles: number;
  chunksCreated: number;
  chunksPerSecond?: number;
  errorMessage?: string;
}

export interface Citation {
  raw: string;
  path: string;
  startLine: number;
  endLine: number;
  valid: boolean;
}

export interface SourceRef {
  chunkId: number;
  path: string;
  startLine: number;
  endLine: number;
  symbol?: string;
  language?: string;
  score: number;
}

export interface ChatAnswer {
  conversationId: string;
  answer: string;
  citations: Citation[];
  sources: SourceRef[];
  cached: boolean;
  cacheSimilarity?: number;
  provider?: string;
  strategy?: string;
  queries?: string[];
  timingsMs?: Record<string, number>;
  totalMs: number;
}

export interface Snippet {
  path: string;
  language: string;
  startLine: number;
  endLine: number;
  totalLines: number;
  lines: string[];
}

export interface AgentStep {
  stepNo: number;
  kind: "TOOL" | "ANSWER" | "ERROR";
  toolName?: string;
  arguments?: string;
  resultPreview?: string;
  latencyMs: number;
  promptTokens: number;
  completionTokens: number;
}

export interface AgentResult {
  runId: number;
  answer: string;
  status: string;
  citations: Citation[];
  steps: AgentStep[];
  promptTokens: number;
  completionTokens: number;
  provider?: string;
}

export interface AgentRun {
  id: number;
  repoId: number;
  question: string;
  answer?: string;
  status: string;
  steps: number;
  promptTokens: number;
  completionTokens: number;
  provider?: string;
  createdAt: string;
}

export interface StrategyResult {
  strategy: string;
  label: string;
  recallAt5: number;
  recallAt10: number;
  mrr: number;
  p50Ms: number;
  p95Ms: number;
}

export interface EvalResults {
  generatedAt: string;
  datasetVersion: number;
  examples: number;
  repos: { slug: string; commit: string; files: number; chunks: number }[];
  config: Record<string, unknown>;
  strategies: StrategyResult[];
  generation?: {
    sample: number;
    judged: number;
    provider: string;
    faithfulness: number;
    relevance: number;
    citationAccuracy: number;
    expectedFileCitedRate: number;
    refusalRate: number;
  };
  latency?: {
    samples: number;
    uncachedP50Ms: number;
    uncachedP95Ms: number;
    cachedP50Ms: number;
    cachedP95Ms: number;
    cacheHitRate: number;
  };
  ingestionChunksPerSecond?: number;
  gate: { strategy: string; baselineRecallAt5?: number; currentRecallAt5: number; maxDrop: number; passed: boolean; message: string };
}
