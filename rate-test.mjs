// 限流验证：同一个用户在同一秒里连发 N 次请求，看有多少次被限流挡住
// 用法: node rate-test.mjs [次数] [用户id]
// 例如: node rate-test.mjs 20 777777

const N = Number(process.argv[2] ?? 20);
const USER_ID = Number(process.argv[3] ?? 777777);
const COUPON_ID = Number(process.argv[4] ?? 1);
const BASE = process.env.BASE_URL ?? 'http://localhost:8080';

let pass = 0;
let limited = 0;
let other = 0;
const details = [];

for (let i = 0; i < N; i++) {
  const res = await fetch(`${BASE}/api/seckill/${COUPON_ID}?userId=${USER_ID}`, { method: 'POST' });
  const body = (await res.text()).trim();
  if (body.includes('手速太快')) {
    limited++;
  } else if (res.status === 200) {
    pass++;
  } else {
    other++;
  }
  details.push(`${i + 1}. ${res.status} ${body.slice(0, 40)}`);
}

console.log(`同一用户连发 ${N} 次`);
console.log(`放行 ${pass}  被限流 ${limited}  其他 ${other}`);
console.log('明细:');
for (const d of details) console.log('  ' + d);
