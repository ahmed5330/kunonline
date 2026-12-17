const realFetch = globalThis.fetch;
const manifestOk = () => new Response(JSON.stringify({
  versionCode: 164, versionName: '2.9.33',
  sha256: '7cf9ab278a5a85d2723c0ea56ac4e01938ea2f78b7ea197dfa83478b1a0b3882'
}), {status: 200, headers: {'Content-Type': 'application/json'}});

const req = () => new Request('https://app.kun-online.com/api/mobile/app-update');

// A: manifest always fails, nothing was ever resolved -> bridge release, but labelled.
globalThis.fetch = async (u, i) => {
  if (String(u).includes('Kun-Online-Mobile-latest.json')) throw new Error('down');
  return realFetch(u, i);
};
const A = await import('../src/mobile-app-update.js?case=a');
const a = await A.handleMobileAppUpdate(req());
const ab = await a.json();
console.log('manifest down ->', ab.versionCode, ab.versionName, 'sha="' + ab.sha256 + '"', 'source=' + a.headers.get('X-Kun-Feed-Source'), 'stale=' + ab.stale);

// B: manifest healthy -> real release, not stale.
globalThis.fetch = async (u, i) => {
  if (String(u).includes('Kun-Online-Mobile-latest.json')) return manifestOk();
  return realFetch(u, i);
};
const B = await import('../src/mobile-app-update.js?case=b');
const b = await B.handleMobileAppUpdate(req());
const bb = await b.json();
console.log('manifest ok   ->', bb.versionCode, bb.versionName, bb.sha256.slice(0, 8), 'source=' + b.headers.get('X-Kun-Feed-Source'), 'stale=' + bb.stale);

const pass = ab.versionCode === 126 && ab.stale === true && a.headers.get('X-Kun-Feed-Source') === 'fallback'
  && bb.versionCode === 164 && bb.stale === false && b.headers.get('X-Kun-Feed-Source') === 'manifest';
console.log(pass ? 'PASS' : 'FAIL');
process.exit(pass ? 0 : 1);
