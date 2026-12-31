// 限流验证：同一个用户在同一秒里连发 N 次请求，看有多少次被限流挡住
// 用法: node rate-test.mjs [次数] [用户id]
// 例如: node rate-test.mjs 20 777777

const N = Number(process.argv[2] ?? 20);
const USER_ID = Number(process.argv[3] ?? 777777);
const COUPON_ID = Number(process.argv[4] ?? 1);
const BASE = process.env.BASE_URL ?? 'http://localhost:8080';

const token = (await (await fetch(`${BASE}/api/login?userId=${USER_ID}`, { method: 'POST' })).text()).trim();

let pass = 0;
let limited = 0;
let other = 0;
const details = [];

for (let i = 0; i < N; i++) {
  const res = await fetch(`${BASE}/api/seckill/${COUPON_ID}`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${token}` },
  });
  const text = (await res.text()).trim();
  let body;
  try {
    body = JSON.parse(text);
  } catch (e) {
    body = { code: res.status, message: text.slice(0, 40), data: null };
  }
  if (body.code === 429) {
    limited++;
  } else if (res.status === 200 && body.code === 0) {
    pass++;
  } else {
    other++;
  }
  details.push(`${i + 1}. ${res.status} code=${body.code} ${String(body.data ?? body.message).slice(0, 30)}`);
}

console.log(`同一用户连发 ${N} 次`);
console.log(`放行 ${pass}  被限流 ${limited}  其他 ${other}`);
console.log('明细:');
for (const d of details) console.log('  ' + d);
