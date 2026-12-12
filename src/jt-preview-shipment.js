import {guardSessionRequest} from './session-request-guard.js';
import {handleSubscriptionControl} from './subscription-control.js';
import {handleJtPrintWorkflowV2} from './jt-print-workflow-v2.js';

const json=(body,status)=>new Response(JSON.stringify(body),{status,headers:{
  'Content-Type':'application/json; charset=utf-8','Cache-Control':'no-store'
}});
const unavailable=()=>json({error:'خدمة شحن J&T غير متاحة الآن. تحقق من حالة الطلب قبل إعادة المحاولة.',code:'JT_PREVIEW_SHIPMENT_UNAVAILABLE'},503);

export function isJtShipmentPost(request){
  return request.method==='POST'&&/^\/api\/jt\/shipments\/[^/]+(?:\/(?:print|void))?$/.test(new URL(request.url).pathname);
}

// One dispatch only. Never call the public Preview handler or the local
// workflow, even when the named entrypoint is missing or the RPC reply is lost.
export async function dispatchPreviewJtShipment(request,env){
  if(!isJtShipmentPost(request))return null;
  try{
    const binding=env?.PREVIEW_JT_SHIPMENTS;
    if(!binding||typeof binding.runShipment!=='function')return unavailable();
    const response=await binding.runShipment(request);
    return response instanceof Response?response:unavailable();
  }catch{return unavailable();}
}

// Run inside the Preview Worker, not with a Production env whose DB was swapped.
// The caller supplies only the original request, never an identity, DB or key.
export async function runPreviewJtShipment({request,env,ctx,delegate}){
  if(!isJtShipmentPost(request))return json({error:'المسار غير مدعوم',code:'JT_ROUTE_NOT_FOUND'},404);
  if(env?.APP_ENV!=='preview'||!env.DB)return unavailable();
  const sessionGuard=guardSessionRequest(request);if(sessionGuard)return sessionGuard;
  try{
    const identityUrl=new URL('/api/me',request.url);
    const identityResponse=await delegate.fetch(new Request(identityUrl.toString(),{method:'GET',headers:request.headers}),env,ctx);
    const me=await identityResponse.json().catch(()=>({}));
    if(!identityResponse.ok||!me?.role)return json({error:'محتاج تسجّل دخول',code:'AUTH_REQUIRED'},401);
    // Apply the same central subscription gate at the private boundary as well
    // as the existing Production gate; reuse only this verified identity.
    const identityDelegate={fetch:async identityRequest=>{
      if(identityRequest.method!=='GET'||new URL(identityRequest.url).pathname!=='/api/me')throw new Error('Unexpected J&T identity request');
      return json(me,200);
    }};
    const subscription=await handleSubscriptionControl({request,env,ctx,delegate:identityDelegate});
    if(subscription)return subscription;
    const result=await handleJtPrintWorkflowV2({request,env,ctx,delegate,me});
    return result||json({error:'المسار غير مدعوم',code:'JT_ROUTE_NOT_FOUND'},404);
  }catch(error){
    return json({error:error?.message||'تعذر تنفيذ إجراء J&T',code:error?.code||'JT_SHIPPING_WORKFLOW_ERROR'},
      Number(error?.status)>=400&&Number(error.status)<600?Number(error.status):500);
  }
}
