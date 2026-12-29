// 并发压测：模拟 N 个不同用户同时抢券
// 用法: node load-test.mjs [总数] [并发数] [券id]
// 例如: node load-test.mjs 1000 100 1

const TOTAL = Number(process.argv[2] ?? 1000);
const CONCURRENCY = Number(process.argv[3] ?? 100);
const COUPON_ID = Number(process.argv[4] ?? 1);
const BASE = process.env.BASE_URL ?? 'http://localhost:8080';

let next = 0;
let ok = 0;
let soldOut = 0;
let other = 0;
const errors = new Map();
const begin = Date.now();

function task(userId) {
  const url = `${BASE}/api/seckill/${COUPON_ID}?userId=${userId}`;
  return fetch(url, { method: 'POST' })
    .then(async (res) => {
      const body = await res.text();
      if (res.status !== 200) {
        other++;
        const key = `HTTP ${res.status} ${body.slice(0, 60)}`;
        errors.set(key, (errors.get(key) || 0) + 1);
        return;
      }
      if (body.includes('抢到了')) ok++;
      else if (body.includes('抢光')) soldOut++;
      else {
        other++;
        errors.set(body.slice(0, 60), (errors.get(body.slice(0, 60)) || 0) + 1);
      }
    })
    .catch((e) => {
      other++;
      const key = 'ERR ' + e.message;
      errors.set(key, (errors.get(key) || 0) + 1);
    });
}

async function worker() {
  while (true) {
    const i = next++;
    if (i >= TOTAL) return;
    await task(100000 + i);
  }
}

const workers = Array.from({ length: CONCURRENCY }, () => worker());
await Promise.all(workers);

const ms = Date.now() - begin;
console.log(`总数 ${TOTAL}  并发 ${CONCURRENCY}`);
console.log(`抢到 ${ok}  抢光 ${soldOut}  其他 ${other}`);
console.log(`耗时 ${ms}ms  QPS ${(TOTAL / (ms / 1000)).toFixed(1)}`);
if (errors.size) {
  console.log('异常明细:');
  for (const [k, v] of errors) console.log(`  ${v}  x  ${k}`);
}
