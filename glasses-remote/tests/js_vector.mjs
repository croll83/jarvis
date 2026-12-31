// Verifica che web/app.js firmi come glasses_remote/auth.py (vettore condiviso).
// Uso: node tests/js_vector.mjs <app.js> <hmac_vector.json>
import fs from 'node:fs';
import vm from 'node:vm';

const [appPath, vecPath] = process.argv.slice(2);
const v = JSON.parse(fs.readFileSync(vecPath, 'utf8'));
const ctx = vm.createContext({ crypto: globalThis.crypto, TextEncoder, btoa, atob });
vm.runInContext(fs.readFileSync(appPath, 'utf8'), ctx, { filename: 'app.js' });
const key = await ctx.importKey(ctx.b64uDec(v.key));
const sig = await ctx.signCmd(key, v.ts, v.nonce, v.body);
if (sig !== v.sig) {
  console.error(`firma diversa: ${sig} != ${v.sig}`);
  process.exit(1);
}
if (ctx.b64u(ctx.b64uDec(v.nonce)) !== v.nonce) {
  console.error('base64url non reversibile');
  process.exit(1);
}
console.log('ok');
