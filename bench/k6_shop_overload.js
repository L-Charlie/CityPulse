import http from 'k6/http';
import exec from 'k6/execution';
import { check } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';

const baseUrl = __ENV.BASE_URL || 'http://localhost:8081';
const capacity = Number(__ENV.BASELINE_CAPACITY || 10000);
const stageSeconds = Number(__ENV.STAGE_SECONDS || 30);
const rampSeconds = Number(__ENV.RAMP_SECONDS || 20);
const transitionSeconds = Number(__ENV.TRANSITION_SECONDS || 10);
const preAllocatedVUs = Number(__ENV.PRE_ALLOCATED_VUS || 500);
const maxVUs = Number(__ENV.MAX_VUS || 3000);
const highOverloadFactor = Number(__ENV.HIGH_OVERLOAD_FACTOR || 3.0);

const acceptedLatency = new Trend('accepted_latency', true);
const rejectedLatency = new Trend('rejected_latency', true);
const accepted = new Counter('accepted_requests');
const rejected = new Counter('rejected_requests');
const unexpected = new Rate('unexpected_responses');

export const options = {
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'p(99.9)', 'max'],
  scenarios: {
    overload: {
      executor: 'ramping-arrival-rate',
      startRate: Math.min(1000, Math.round(capacity * 0.5)),
      timeUnit: '1s',
      preAllocatedVUs,
      maxVUs,
      stages: [
        { duration: `${rampSeconds}s`, target: Math.round(capacity * 0.5) },
        { duration: `${stageSeconds}s`, target: Math.round(capacity * 0.5) },
        { duration: `${transitionSeconds}s`, target: Math.round(capacity * 0.9) },
        { duration: `${stageSeconds}s`, target: Math.round(capacity * 0.9) },
        { duration: `${transitionSeconds}s`, target: Math.round(capacity * 1.5) },
        { duration: `${stageSeconds}s`, target: Math.round(capacity * 1.5) },
        { duration: `${transitionSeconds}s`, target: Math.round(capacity * highOverloadFactor) },
        { duration: `${stageSeconds}s`, target: Math.round(capacity * highOverloadFactor) },
        { duration: `${transitionSeconds}s`, target: Math.round(capacity * 0.5) },
        { duration: `${stageSeconds}s`, target: Math.round(capacity * 0.5) },
      ],
    },
  },
  thresholds: {
    accepted_latency: ['p(99)<100'],
    'accepted_latency{load_stage:baseline_0_5}': ['p(99)<100'],
    'accepted_latency{load_stage:near_capacity_0_9}': ['p(99)<100'],
    'accepted_latency{load_stage:overload_1_5}': ['p(99)<100'],
    'accepted_latency{load_stage:overload_high}': ['p(99)<100'],
    'accepted_latency{load_stage:recovery_0_5}': ['p(99)<100'],
    'rejected_latency{load_stage:baseline_0_5}': ['p(99)<1000'],
    'rejected_latency{load_stage:near_capacity_0_9}': ['p(99)<1000'],
    'rejected_latency{load_stage:overload_1_5}': ['p(99)<1000'],
    'rejected_latency{load_stage:overload_high}': ['p(99)<1000'],
    'rejected_latency{load_stage:recovery_0_5}': ['p(99)<1000'],
    'accepted_requests{load_stage:baseline_0_5}': ['count>=0'],
    'accepted_requests{load_stage:near_capacity_0_9}': ['count>=0'],
    'accepted_requests{load_stage:overload_1_5}': ['count>=0'],
    'accepted_requests{load_stage:overload_high}': ['count>=0'],
    'accepted_requests{load_stage:recovery_0_5}': ['count>=0'],
    'rejected_requests{load_stage:baseline_0_5}': ['count>=0'],
    'rejected_requests{load_stage:near_capacity_0_9}': ['count>=0'],
    'rejected_requests{load_stage:overload_1_5}': ['count>=0'],
    'rejected_requests{load_stage:overload_high}': ['count>=0'],
    'rejected_requests{load_stage:recovery_0_5}': ['count>=0'],
    unexpected_responses: ['rate<0.001'],
  },
};

function steadyStage(elapsedSeconds) {
  let cursor = rampSeconds;
  if (elapsedSeconds < cursor) return null;
  if (elapsedSeconds < cursor + stageSeconds) return 'baseline_0_5';
  cursor += stageSeconds + transitionSeconds;
  if (elapsedSeconds < cursor) return null;
  if (elapsedSeconds < cursor + stageSeconds) return 'near_capacity_0_9';
  cursor += stageSeconds + transitionSeconds;
  if (elapsedSeconds < cursor) return null;
  if (elapsedSeconds < cursor + stageSeconds) return 'overload_1_5';
  cursor += stageSeconds + transitionSeconds;
  if (elapsedSeconds < cursor) return null;
  if (elapsedSeconds < cursor + stageSeconds) return 'overload_high';
  cursor += stageSeconds + transitionSeconds;
  if (elapsedSeconds < cursor) return null;
  if (elapsedSeconds < cursor + stageSeconds) return 'recovery_0_5';
  return null;
}

export default function () {
  const id = 1 + Math.floor(Math.random() * 100);
  const response = http.get(`${baseUrl}/shop/${id}`);
  const elapsedSeconds = (Date.now() - exec.scenario.startTime) / 1000;
  const loadStage = steadyStage(elapsedSeconds);
  const tags = loadStage ? { load_stage: loadStage } : null;

  if (tags && response.status === 200) {
    accepted.add(1, tags);
    acceptedLatency.add(response.timings.duration, tags);
  } else if (tags && response.status === 429) {
    rejected.add(1, tags);
    rejectedLatency.add(response.timings.duration, tags);
  }
  if (tags) unexpected.add(response.status !== 200 && response.status !== 429, tags);

  check(response, {
    'status is accepted or rate-limited': (r) => r.status === 200 || r.status === 429,
  });
}

export function handleSummary(data) {
  const output = { stdout: '' };
  if (__ENV.SUMMARY_JSON) output[__ENV.SUMMARY_JSON] = JSON.stringify(data, null, 2);
  return output;
}
