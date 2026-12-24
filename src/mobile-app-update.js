/* Production Android update feed for Kun Online. No database access or mutation. */
const json=(data,status=200,extraHeaders={})=>new Response(JSON.stringify(data),{status,headers:{'Content-Type':'application/json; charset=utf-8','Cache-Control':'no-store',...extraHeaders}});

const RELEASE_MANIFEST_URL='https://github.com/ahmed5330/kunonline/releases/download/android-latest/Kun-Online-Mobile-latest.json';
const RELEASE_DOWNLOAD_ROOT='https://github.com/ahmed5330/kunonline/releases/download/android-latest';
const APK_ENDPOINT='https://app.kun-online.com/api/mobile/app-update/apk';
const FALLBACK_RELEASE={
  versionCode:126,
  versionName:'2.8.5',
  downloadUrl:`${RELEASE_DOWNLOAD_ROOT}/Kun-Online-Mobile-v2.8.5-c126.apk`,
  sha256:''
};
const MIN_SUPPORTED_VERSION_CODE=106;
const RELEASE_CACHE_MS=300_000;
/* How long a failed manifest read may serve the last release we did resolve. The bridge release
   below is six months old: advertising it because GitHub hiccuped reads like a rollback. */
const LAST_GOOD_RETRY_MS=30_000;
let cachedRelease=null;
let cachedReleaseUntil=0;
let lastGoodRelease=null;
let cachedSource='manifest';

function normalizeDigest(value){
  const digest=String(value||'').trim().replace(/^sha256:/i,'').toLowerCase();
  return /^[0-9a-f]{64}$/.test(digest)?digest:'';
}

function safeVersionName(value){
  const name=String(value||'').trim();
  return /^[0-9A-Za-z._-]{1,64}$/.test(name)?name:'';
}

function normalizeRelease(value){
  const versionCode=Number(value?.versionCode);
  const versionName=safeVersionName(value?.versionName);
  const sha256=normalizeDigest(value?.sha256);
  if(!Number.isInteger(versionCode)||versionCode<=0||!versionName)return null;
  const canonicalUrl=`${RELEASE_DOWNLOAD_ROOT}/Kun-Online-Mobile-v${encodeURIComponent(versionName)}-c${versionCode}.apk`;
  return {versionCode,versionName,downloadUrl:canonicalUrl,sha256};
}

async function readManifest(bust){
  const response=await fetch(RELEASE_MANIFEST_URL+(bust?`?t=${Date.now()}`:''),{
    redirect:'follow',
    signal:AbortSignal.timeout(8000),
    headers:{
      'Accept':'application/json, text/plain;q=0.9, */*;q=0.8',
      'Cache-Control':'no-cache',
      'User-Agent':'Kun-Online-Android-Release-Resolver/2.0'
    }
  });
  if(!response.ok)return null;
  return normalizeRelease(await response.json());
}

async function resolveReleaseWithSource(){
  if(cachedRelease&&Date.now()<cachedReleaseUntil)return {release:cachedRelease,source:cachedSource};
  for(const bust of [false,true]){
    try{
      const release=await readManifest(bust);
      if(release){
        cachedRelease=release;
        cachedSource='manifest';
        cachedReleaseUntil=Date.now()+RELEASE_CACHE_MS;
        lastGoodRelease=release;
        return {release,source:'manifest'};
      }
    }catch(_error){
      // Try again once with a cache-buster before deciding the manifest is really unavailable.
    }
  }
  // The manifest is unreachable right now. Keep advertising the release we last resolved instead
  // of dropping back to the bridge build; the app ignores anything not newer than itself, but a
  // stale version with an empty digest still reads like a rollback to anyone looking at the feed.
  if(lastGoodRelease){
    cachedRelease=lastGoodRelease;
    cachedSource='last-good';
    cachedReleaseUntil=Date.now()+LAST_GOOD_RETRY_MS;
    return {release:lastGoodRelease,source:'last-good'};
  }
  cachedRelease=FALLBACK_RELEASE;
  cachedSource='fallback';
  cachedReleaseUntil=Date.now()+LAST_GOOD_RETRY_MS;
  return {release:FALLBACK_RELEASE,source:'fallback'};
}

async function resolveRelease(){
  return (await resolveReleaseWithSource()).release;
}

function pinnedRelease(versionCodeValue,versionNameValue){
  return normalizeRelease({versionCode:versionCodeValue,versionName:versionNameValue,sha256:''});
}

function updateMetadata(release){
  const query=new URLSearchParams({
    versionCode:String(release.versionCode),
    versionName:release.versionName
  });
  return {
    versionCode:release.versionCode,
    versionName:release.versionName,
    minSupportedVersionCode:MIN_SUPPORTED_VERSION_CODE,
    required:false,
    // The file URL is pinned to the exact advertised version. That makes the
    // update atomic even while a newer release is being published.
    apkUrl:`${APK_ENDPOINT}?${query.toString()}`,
    sha256:release.sha256||'',
    notes:[
      'تنزيل تحديثات كن أونلاين تلقائيًا بعد السماح بالتثبيت من التطبيق مرة واحدة.',
      'فتح شاشة تثبيت Android تلقائيًا فور اكتمال التنزيل.',
      'التحقق من سلامة ملف APK قبل تمريره إلى شاشة التثبيت.',
      'ربط الإصدارات القادمة تلقائيًا بأحدث نسخة منشورة دون تغيير رابط التحديث.'
    ]
  };
}

async function directApkDownload(release){
  try{
    const upstream=await fetch(release.downloadUrl,{
      redirect:'follow',
      signal:AbortSignal.timeout(30000),
      headers:{
        'Accept':'application/octet-stream',
        'Accept-Encoding':'identity',
        'User-Agent':'Kun-Online-Android-Updater/3.0'
      }
    });
    if(!upstream.ok)return json({ok:false,error:'تعذر تحميل ملف التطبيق من مصدر الإصدار.'},502);

    const headers=new Headers();
    headers.set('Content-Type','application/vnd.android.package-archive');
    headers.set('Content-Disposition',`attachment; filename="Kun-Online-Mobile-v${release.versionName}.apk"`);
    headers.set('Cache-Control','private, no-store');
    headers.set('X-Kun-Online-Android-Version',String(release.versionCode));
    if(release.sha256)headers.set('X-Kun-Online-Android-Sha256',release.sha256);

    return new Response(upstream.body,{status:200,headers});
  }catch(_error){
    return json({ok:false,error:'تعذر تجهيز تحميل التطبيق حاليًا.'},502);
  }
}

export async function handleMobileAppUpdate(request){
  const url=new URL(request.url);
  if(request.method!=='GET')return null;
  if(url.pathname!=='/api/mobile/app-update'&&url.pathname!=='/api/mobile/app-update/apk'&&url.pathname!=='/download/android')return null;

  if(url.pathname==='/api/mobile/app-update'){
    const {release,source}=await resolveReleaseWithSource();
    // Say where the answer came from, so a stale-looking feed can be diagnosed from the response.
    return json(
      {ok:true,...updateMetadata(release),stale:source!=='manifest'},
      200,
      {'X-Kun-Feed-Source':source}
    );
  }

  const requestedCode=url.searchParams.get('versionCode');
  const requestedName=url.searchParams.get('versionName');
  const release=(requestedCode&&requestedName)
    ? pinnedRelease(requestedCode,requestedName)
    : await resolveRelease();
  if(!release){
    return json({ok:false,error:'إصدار التطبيق المطلوب غير صالح.'},400);
  }
  return directApkDownload(release);
}
