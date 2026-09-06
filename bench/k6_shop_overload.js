import http from 'k6/http';
import { check } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';

const baseUrl = __ENV.BASE_URL || 'http://localhost:8081';
const capacity = Number(__ENV.BASELINE_CAPACITY || 10000);
const stageSeconds = Number(__ENV.STAGE_SECONDS || 30);
const stageDuration = `${stageSeconds}s`;
const preAllocatedVUs = Number(__ENV.PRE_ALLOCATED_VUS || 500);
const maxVUs = Number(__ENV.MAX_VUS || 3000);
const highOverloadFactor = Number(__ENV.HIGH_OVERLOAD_FACTOR || 3.0);

const acceptedLatency = new Trend('accepted_latency', true);
const rejectedLatency = new Trend('rejected_latency', true);
const accepted = new Counter('accepted_requests');
const rejected = new Counter('rejected_requests');
const unexpected = new Rate('unexpected_responses');

function stage(rateFactor, startFactor, name) {
  return {
      executor: 'constant-arrival-rate',
      rate: Math.round(capacity * rateFactor),
      timeUnit: '1s',
      duration: stageDuration,
      startTime: `${stageSeconds * startFactor}s`,
      preAllocatedVUs,
      maxVUs,
      tags: { load_stage: name },
  };
}

export const options = {
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'p(99.9)', 'max'],
  scenarios: {
    baseline_0_5: stage(0.5, 0, 'baseline_0_5'),
    near_capacity_0_9: stage(0.9, 1, 'near_capacity_0_9'),
    overload_1_5: stage(1.5, 2, 'overload_1_5'),
    overload_high: stage(highOverloadFactor, 3, 'overload_high'),
    recovery_0_5: stage(0.5, 4, 'recovery_0_5'),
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

export default function () {
  const id = 1 + Math.floor(Math.random() * 100);
  const response = http.get(`${baseUrl}/shop/${id}`);

  if (response.status === 200) {
    accepted.add(1);
    acceptedLatency.add(response.timings.duration);
  } else if (response.status === 429) {
    rejected.add(1);
    rejectedLatency.add(response.timings.duration);
  }
  unexpected.add(response.status !== 200 && response.status !== 429);

  check(response, {
    'status is accepted or rate-limited': (r) => r.status === 200 || r.status === 429,
  });
}

export function handleSummary(data) {
  const output = { stdout: '' };
  if (__ENV.SUMMARY_JSON) output[__ENV.SUMMARY_JSON] = JSON.stringify(data, null, 2);
  return output;
}
