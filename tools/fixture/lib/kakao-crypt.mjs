// KakaoDecrypt.kt 와 같은 알고리즘의 암호화·복호화 (Node.js, 의존성 없음).
//
// 픽스처가 "카카오톡이 쓴 것처럼 암호화된 행"을 만들 때 씁니다. 데몬의 KakaoDecrypt.decrypt 가
// 이 결과를 그대로 풀어야 하므로, 키 유도(PKCS#12 방식, SHA-1, 2회)와 salt 규칙을 Kotlin 쪽과
// 똑같이 옮겼습니다. 알고리즘이 바뀌면 여기와 test/kakao-crypt.test.mjs 를 함께 고칩니다.
import { createCipheriv, createDecipheriv, createHash } from 'node:crypto';

const KEY = Buffer.from('1608096f02172b0821210a1003030706', 'hex');
const IV = Buffer.from('0f080100194725dc15f517e0e1150c35', 'hex');

// KakaoDecrypt.genSalt 의 prefixes. 30번은 incept(830819) 의 결과입니다.
const PREFIXES = [
  '', '', '12', '24', '18', '30', '36', '12', '48', '7', '35', '40', '17', '23', '29',
  'isabel', 'kale', 'sulli', 'van', 'merry', 'kyle', 'james', 'maddux',
  'tony', 'hayden', 'paul', 'elijah', 'dorothy', 'sally', 'bran',
  'extr.ursra', 'veil',
];

export function genSalt(userId, encType) {
  const id = BigInt(userId);
  if (id <= 0n) return Buffer.alloc(16);
  const prefix = PREFIXES[encType];
  if (prefix === undefined) throw new Error(`Unsupported encoding type ${encType}`);
  const salt = Buffer.alloc(16);
  salt.write((prefix + id.toString()).slice(0, 16), 'utf8');
  return salt;
}

function pkcs16adjust(a, aOff, b) {
  let x = b[b.length - 1] + a[aOff + b.length - 1] + 1;
  a[aOff + b.length - 1] = x & 0xff;
  x >>= 8;
  for (let i = b.length - 2; i >= 0; i--) {
    x += b[i] + a[aOff + i];
    a[aOff + i] = x & 0xff;
    x >>= 8;
  }
}

const sha1 = (...parts) => {
  const h = createHash('sha1');
  for (const p of parts) h.update(p);
  return h.digest();
};

/** PKCS#12 방식 키 유도 (KakaoDecrypt.deriveKey 와 같음). */
export function deriveKey(password, salt, iterations, dkeySize) {
  // 비밀번호는 끝에 NUL 을 붙인 UTF-16BE 입니다.
  const pw = Buffer.alloc((password.length + 1) * 2);
  for (let i = 0; i < password.length; i++) pw[i * 2 + 1] = password[i];

  const block = 64;
  const D = Buffer.alloc(block, 1);
  const S = Buffer.alloc(block * Math.ceil(salt.length / block));
  for (let i = 0; i < S.length; i++) S[i] = salt[i % salt.length];
  const P = Buffer.alloc(block * Math.ceil(pw.length / block));
  for (let i = 0; i < P.length; i++) P[i] = pw[i % pw.length];
  const I = Buffer.concat([S, P]);

  const digestSize = 20;
  const rounds = Math.ceil(dkeySize / digestSize);
  const out = Buffer.alloc(dkeySize);
  const B = Buffer.alloc(block);
  for (let i = 1; i <= rounds; i++) {
    let A = sha1(D, I);
    for (let j = 1; j < iterations; j++) A = sha1(A);
    for (let j = 0; j < block; j++) B[j] = A[j % A.length];
    for (let j = 0; j < I.length / block; j++) pkcs16adjust(I, j * block, B);
    const start = (i - 1) * digestSize;
    A.copy(out, start, 0, Math.min(digestSize, dkeySize - start));
  }
  return out;
}

const keyCache = new Map();
function keyFor(userId, encType) {
  const salt = genSalt(userId, encType);
  const cacheKey = salt.toString('hex');
  if (!keyCache.has(cacheKey)) keyCache.set(cacheKey, deriveKey(KEY, salt, 2, 32));
  return keyCache.get(cacheKey);
}

/** 평문 → base64 암호문. encType 0 은 "암호화 안 함"이라 그대로 돌려줍니다 (데몬도 그대로 통과시킵니다). */
export function encrypt(encType, plaintext, userId) {
  if (encType === 0) return plaintext;
  const cipher = createCipheriv('aes-256-cbc', keyFor(userId, encType), IV);
  return Buffer.concat([cipher.update(plaintext, 'utf8'), cipher.final()]).toString('base64');
}

/** base64 암호문 → 평문. */
export function decrypt(encType, ciphertext, userId) {
  if (encType === 0) return ciphertext;
  const decipher = createDecipheriv('aes-256-cbc', keyFor(userId, encType), IV);
  return Buffer.concat([decipher.update(Buffer.from(ciphertext, 'base64')), decipher.final()]).toString('utf8');
}
