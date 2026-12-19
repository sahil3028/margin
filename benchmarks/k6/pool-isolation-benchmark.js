import http from 'k6/http';
import { check, fail, sleep } from 'k6';
import { Trend } from 'k6/metrics';
import { sha256 } from 'k6/crypto';
import exec from 'k6/execution';

const BASE_URL = (__ENV.BASE_URL || 'http://host.docker.internal:8080').replace(/\/$/, '');
const READ_LATENCY = new Trend('core_read_latency_ms', true);
const WRITE_LATENCY = new Trend('core_write_latency_ms', true);
const AI_STREAM_DURATION = new Trend('ai_stream_duration_ms', true);
const PASSWORD = 'Benchmark-Only-Password-7391';

export const options = {
  setupTimeout: '5m',
  teardownTimeout: '30s',
  scenarios: {
    concurrent_ai_streams: {
      executor: 'constant-vus',
      vus: 30,
      duration: '30s',
      exec: 'streamAi',
      gracefulStop: '10s',
    },
    core_thread_traffic: {
      executor: 'constant-vus',
      vus: 20,
      duration: '30s',
      exec: 'threadTraffic',
      gracefulStop: '10s',
    },
  },
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)'],
  thresholds: {
    http_req_failed: ['rate<0.01'],
    core_read_latency_ms: ['p(95)<200'],
    core_write_latency_ms: ['p(95)<250'],
  },
};

function api(method, path, token, body, extraHeaders = {}) {
  const headers = { 'Content-Type': 'application/json', ...extraHeaders };
  if (token) headers.Authorization = `Bearer ${token}`;
  const response = http.request(method, `${BASE_URL}${path}`, body ? JSON.stringify(body) : null, {
    headers,
    timeout: '70s',
  });
  if (response.status < 200 || response.status >= 300) {
    fail(`${method} ${path} returned ${response.status}: ${String(response.body).slice(0, 400)}`);
  }
  return response;
}

function parseJson(response) {
  try {
    return response.json();
  } catch (error) {
    fail(`Expected JSON response: ${error}`);
  }
}

function register(email, displayName) {
  const response = api('POST', '/api/v1/auth/register', null, {
    email,
    displayName,
    password: PASSWORD,
  });
  const body = parseJson(response);
  return { token: body.accessToken, email };
}

function hostReachableUploadTarget(url) {
  const hostMatch = url.match(/^https?:\/\/([^/]+)/);
  const signedHost = hostMatch ? hostMatch[1] : '';
  const reachableUrl = url.replace(
    /^http:\/\/(?:127\.0\.0\.1|localhost):9000(?=\/)/,
    'http://host.docker.internal:9000',
  );
  return { url: reachableUrl, signedHost };
}

export function setup() {
  const runId = `${Date.now()}-${Math.floor(Math.random() * 1e9)}`;
  const mentor = register(`bench-mentor-${runId}@example.test`, 'Benchmark Mentor');
  const repoResponse = api('POST', '/api/v1/repos', mentor.token, {
    slug: `bench-${runId}`,
    title: 'k6 pool isolation benchmark',
    description: 'Disposable load-test repository.',
    taskPrompt: 'Explain the evidence and reason through the response.',
    constraintsMarkdown: 'Private benchmark rubric.',
    studentAiMode: 'SOCRATIC_HINTS',
  });
  const repoId = parseJson(repoResponse).id;
  const students = [];

  for (let index = 0; index < 25; index += 1) {
    const student = register(`bench-student-${index}-${runId}@example.test`, `Benchmark Student ${index + 1}`);
    api('POST', `/api/v1/repos/${repoId}/members`, mentor.token, {
      email: student.email,
      role: 'SUBMITTER',
    });
    const thread = parseJson(api('POST', `/api/v1/repos/${repoId}/threads`, student.token, {
      title: `Benchmark submission ${index + 1}`,
      initialMessage: 'I have started the task and would like a question-led hint.',
    }, { 'Idempotency-Key': `bench-thread-${runId}-${index}` }));
    students.push({ token: student.token, threadId: thread.id });
  }

  const documentBytes = 'A safe reference explains that strong evidence supports a clear claim and a stated limitation.\n';
  const documentResponse = api('POST', `/api/v1/repos/${repoId}/documents/presign`, mentor.token, {
    originalFilename: 'benchmark-student-safe.txt',
    contentType: 'text/plain',
    byteSize: documentBytes.length,
    sha256Hex: sha256(documentBytes, 'hex'),
    visibility: 'STUDENT_SAFE',
  });
  const presign = parseJson(documentResponse);
  const uploadTarget = hostReachableUploadTarget(presign.uploadUrl);
  const upload = http.put(uploadTarget.url, documentBytes, {
    // Keep the signed Host value while resolving the container's host-gateway address.
    headers: { ...presign.requiredHeaders, Host: uploadTarget.signedHost },
    timeout: '30s',
  });
  if (![200, 201, 204].includes(upload.status)) {
    fail(`Reference upload returned ${upload.status}: ${String(upload.body).slice(0, 400)}`);
  }
  api('POST', `/api/v1/repos/${repoId}/documents/${presign.documentId}/finalize`, mentor.token, null);

  const deadline = Date.now() + 180000;
  let ready = false;
  while (Date.now() < deadline) {
    const docs = parseJson(api('GET', `/api/v1/repos/${repoId}/documents`, mentor.token, null));
    if (docs.some((item) => item.id === presign.documentId && item.ingestionStatus === 'READY')) {
      ready = true;
      break;
    }
    if (docs.some((item) => item.id === presign.documentId && item.ingestionStatus === 'FAILED')) {
      fail('Benchmark reference document ingestion failed.');
    }
    sleep(2);
  }
  if (!ready) fail('Timed out waiting for the benchmark reference document to become READY.');
  return { students, repoId };
}

function studentForVuholder(data) {
  const index = (exec.vu.idInTest - 1) % data.students.length;
  return data.students[index];
}

export function streamAi(data) {
  const student = studentForVuholder(data);
  const started = Date.now();
  const response = api('POST', `/api/v1/threads/${student.threadId}/ai/student-helper/stream`, student.token, {
    question: 'Can you give me one question-led hint about how to support my claim?',
    persistReply: false,
  });
  const ok = check(response, { 'AI stream completed with HTTP 200': (result) => result.status === 200 });
  if (!ok) fail(`AI stream returned ${response.status}`);
  AI_STREAM_DURATION.add(Date.now() - started);
  // Keep each user below the default per-user quota while 30 VUs hold streams concurrently.
  sleep(2.5);
}

export function threadTraffic(data) {
  const student = studentForVuholder(data);
  const read = api('GET', `/api/v1/threads/${student.threadId}/messages?limit=20`, student.token, null);
  READ_LATENCY.add(read.timings.duration);
  const write = api(
    'POST',
    `/api/v1/threads/${student.threadId}/messages`,
    student.token,
    { body: `Concurrent benchmark note from VU ${__VU}, iteration ${__ITER}.` },
    { 'Idempotency-Key': `bench-message-${__VU}-${__ITER}` },
  );
  WRITE_LATENCY.add(write.timings.duration);
  check(read, { 'thread messages are readable': (response) => response.status === 200 });
  check(write, { 'thread message write succeeds': (response) => response.status === 201 });
  sleep(0.05);
}
