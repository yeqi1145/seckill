// 并发压测：模拟 N 个不同用户同时抢券
// 用法: node load-test.mjs [总数] [并发数] [券id]
// 例如: node load-test.mjs 1000 100 1
// 说明：现在接口要登录，token 会先批量拿好（不计入耗时），再同时发起抢购

const TOTAL = Number(process.argv[2] ?? 1000);
const CONCURRENCY = Number(process.argv[3] ?? 100);
const COUPON_ID = Number(process.argv[4] ?? 1);
const BASE = process.env.BASE_URL ?? 'http://localhost:8080';

const tokens = new Array(TOTAL);
let next = 0;
let ok = 0;
let soldOut = 0;
let other = 0;
const errors = new Map();

async function loginAll() {
  let cursor = 0;
  async function worker() {
    while (true) {
      const i = cursor++;
      if (i >= TOTAL) return;
      const res = await fetch(`${BASE}/api/login?userId=${100000 + i}`, { method: 'POST' });
      tokens[i] = (await res.text()).trim();
    }
  }
  await Promise.all(Array.from({ length: 20 }, () => worker()));
}

function recordError(key) {
  other++;
  errors.set(key, (errors.get(key) || 0) + 1);
}

function task(i) {
  const url = `${BASE}/api/seckill/${COUPON_ID}`;
  return fetch(url, { method: 'POST', headers: { Authorization: `Bearer ${tokens[i]}` } })
    .then(async (res) => {
      const text = await res.text();
      let body;
      try {
        body = JSON.parse(text);
      } catch (e) {
        recordError(`HTTP ${res.status} ${text.slice(0, 60)}`);
        return;
      }
      if (res.status !== 200 || body.code !== 0) {
        recordError(`HTTP ${res.status} code=${body.code} ${body.message}`);
        return;
      }
      const data = String(body.data);
      if (data.includes('抢到了')) ok++;
      else if (data.includes('抢光')) soldOut++;
      else recordError(data.slice(0, 60));
    })
    .catch((e) => recordError('ERR ' + e.message));
}

await loginAll();
const begin = Date.now();

async function worker() {
  while (true) {
    const i = next++;
    if (i >= TOTAL) return;
    await task(i);
  }
}

await Promise.all(Array.from({ length: CONCURRENCY }, () => worker()));

const ms = Date.now() - begin;
console.log(`总数 ${TOTAL}  并发 ${CONCURRENCY}`);
console.log(`抢到 ${ok}  抢光 ${soldOut}  其他 ${other}`);
console.log(`耗时 ${ms}ms  QPS ${(TOTAL / (ms / 1000)).toFixed(1)}`);
if (errors.size) {
  console.log('异常明细:');
  for (const [k, v] of errors) console.log(`  ${v}  x  ${k}`);
}
