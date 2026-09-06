import http from 'k6/http';
import exec from 'k6/execution';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const baseUrl = __ENV.BASE_URL || 'http://localhost:8081';
const targetRps = Number(__ENV.TARGET_RPS || 500);
const startRps = Number(__ENV.START_RPS || 1000);
const rampSeconds = Number(__ENV.RAMP_SECONDS || 20);
const duration = __ENV.DURATION || '60s';
const preAllocatedVUs = Number(__ENV.PRE_ALLOCATED_VUS || 2000);
const maxVUs = Number(__ENV.MAX_VUS || 10000);
const workload = __ENV.WORKLOAD || 'hotset';

const steadyRequests = new Counter('steady_http_reqs');
const steadyNon2xx3xx = new Counter('steady_non_2xx_3xx');
const steadyDuration = new Trend('steady_http_req_duration', true);

export const options = {
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(99)', 'p(99.9)', 'max'],
  scenarios: {
    capacity: {
      executor: 'ramping-arrival-rate',
      startRate: Math.min(startRps, targetRps),
      timeUnit: '1s',
      preAllocatedVUs,
      maxVUs,
      stages: [
        { duration: `${rampSeconds}s`, target: targetRps },
        { duration, target: targetRps },
      ],
    },
  },
};

function nextShopId() {
  if (workload === 'hotspot') return Number(__ENV.HOTSPOT_ID || 1);
  if (workload === 'nonexist50') return 1 + Math.floor(Math.random() * 20000);
  if (workload === 'random') return 1 + Math.floor(Math.random() * 10000);
  if (workload === 'mixed') {
    const bucket = 1 + Math.floor(Math.random() * 100);
    if (bucket <= 80) return 1 + Math.floor(Math.random() * 100);
    if (bucket <= 95) return 101 + Math.floor(Math.random() * 9900);
    return 10001 + Math.floor(Math.random() * 10000);
  }
  return 1 + Math.floor(Math.random() * 100);
}

export default function () {
  const response = http.get(`${baseUrl}/shop/${nextShopId()}`);
  const successful = response.status >= 200 && response.status < 400;
  const elapsedMs = Date.now() - exec.scenario.startTime;
  if (elapsedMs >= rampSeconds * 1000) {
    steadyRequests.add(1);
    steadyDuration.add(response.timings.duration);
    if (!successful) steadyNon2xx3xx.add(1);
  }
  check(response, { 'status is 2xx or 3xx': () => successful });
}

export function handleSummary(data) {
  const output = { stdout: '' };
  if (__ENV.SUMMARY_JSON) output[__ENV.SUMMARY_JSON] = JSON.stringify(data, null, 2);
  return output;
}
