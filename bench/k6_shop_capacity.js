import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';

const baseUrl = __ENV.BASE_URL || 'http://localhost:8081';
const targetRps = Number(__ENV.TARGET_RPS || 500);
const duration = __ENV.DURATION || '60s';
const preAllocatedVUs = Number(__ENV.PRE_ALLOCATED_VUS || 200);
const maxVUs = Number(__ENV.MAX_VUS || 2000);
const workload = __ENV.WORKLOAD || 'hotset';

const non2xx3xx = new Counter('non_2xx_3xx');

export const options = {
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(99)', 'p(99.9)', 'max'],
  scenarios: {
    capacity: {
      executor: 'constant-arrival-rate',
      rate: targetRps,
      timeUnit: '1s',
      duration,
      preAllocatedVUs,
      maxVUs,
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
  if (response.status < 200 || response.status >= 400) non2xx3xx.add(1);
  check(response, { 'status is 2xx or 3xx': (r) => r.status >= 200 && r.status < 400 });
}

export function handleSummary(data) {
  const output = { stdout: '' };
  if (__ENV.SUMMARY_JSON) output[__ENV.SUMMARY_JSON] = JSON.stringify(data, null, 2);
  return output;
}
