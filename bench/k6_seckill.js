import http from 'k6/http';
import exec from 'k6/execution';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import { SharedArray } from 'k6/data';

const baseUrl = __ENV.BASE_URL || 'http://localhost:18081';
const voucherId = __ENV.VOUCHER_ID;
const mode = __ENV.MODE || 'capacity';
const targetRps = Number(__ENV.TARGET_RPS || 100);
const durationSeconds = Number(__ENV.DURATION_SECONDS || 10);
const iterations = Number(__ENV.ITERATIONS || 1000);
const vus = Number(__ENV.VUS || 100);
const preAllocatedVUs = Number(__ENV.PRE_ALLOCATED_VUS || 200);
const maxVUs = Number(__ENV.MAX_VUS || 3000);
const userPoolSize = Number(__ENV.USER_POOL_SIZE || 0);
const finiteMaxDurationSeconds = Number(__ENV.FINITE_MAX_DURATION_SECONDS || 300);
const tokenFile = __ENV.TOKEN_FILE || '../tokens.txt';

if (!voucherId) throw new Error('VOUCHER_ID is required');
const tokens = new SharedArray('seckill-user-tokens', () =>
  open(tokenFile)
    .split(/\r?\n/)
    .map((token) => token.trim())
    .filter((token) => token.length > 0)
);
if (tokens.length === 0) throw new Error(`No tokens loaded from ${tokenFile}`);
if (userPoolSize < 0 || userPoolSize > tokens.length) {
  throw new Error(`USER_POOL_SIZE must be between 0 and ${tokens.length}`);
}

const accepted = new Counter('seckill_accepted');
const soldOut = new Counter('seckill_sold_out');
const duplicate = new Counter('seckill_duplicate');
const uncertain = new Counter('seckill_uncertain');
const authFailed = new Counter('seckill_auth_failed');
const businessFailed = new Counter('seckill_business_failed');
const malformed = new Counter('seckill_malformed_response');
const tokenExhausted = new Counter('seckill_token_exhausted');
const acceptedLatency = new Trend('seckill_accepted_latency', true);

const capacityScenario = {
  executor: 'constant-arrival-rate',
  rate: targetRps,
  timeUnit: '1s',
  duration: `${durationSeconds}s`,
  preAllocatedVUs,
  maxVUs,
};

const finiteScenario = {
  executor: 'shared-iterations',
  vus,
  iterations,
  maxDuration: `${Math.max(finiteMaxDurationSeconds, durationSeconds)}s`,
};

export const options = {
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'p(99.9)', 'max'],
  scenarios: {
    seckill: mode === 'finite' ? finiteScenario : capacityScenario,
  },
};

function classify(response) {
  if (response.status === 401 || response.status === 403) {
    authFailed.add(1);
    return;
  }
  if (response.status !== 200) {
    businessFailed.add(1);
    return;
  }

  let payload;
  try {
    payload = response.json();
  } catch (_) {
    malformed.add(1);
    return;
  }

  if (payload && payload.success === true && payload.data !== null && payload.data !== undefined) {
    accepted.add(1);
    acceptedLatency.add(response.timings.duration);
    return;
  }

  const message = payload && payload.errorMsg ? String(payload.errorMsg) : '';
  if (message.includes('已抢完')) soldOut.add(1);
  else if (message.includes('确认中')) uncertain.add(1);
  else if (message.includes('重复') || message.includes('不能重复购买')) duplicate.add(1);
  else businessFailed.add(1);
}

export default function () {
  const iterationIndex = Number(exec.scenario.iterationInTest);
  const tokenIndex = userPoolSize > 0 ? iterationIndex % userPoolSize : iterationIndex;
  if (tokenIndex >= tokens.length) {
    tokenExhausted.add(1);
    return;
  }

  const response = http.post(`${baseUrl}/voucher-order/seckill/${voucherId}`, null, {
    headers: { authorization: tokens[tokenIndex] },
    tags: { benchmark: 'seckill' },
  });
  classify(response);
  check(response, { 'HTTP response received': (r) => r.status > 0 });
}

export function handleSummary(data) {
  const output = { stdout: '' };
  if (__ENV.SUMMARY_JSON) output[__ENV.SUMMARY_JSON] = JSON.stringify(data, null, 2);
  return output;
}
