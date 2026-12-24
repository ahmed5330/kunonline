import commerceV22 from './index-commerce-v22.js';

const json=(d,s=200,h={})=>new Response(JSON.stringify(d),{status:s,headers:{'Content-Type':'application/json; charset=utf-8','Cache-Control':'no-store',...h}});

async function fetchV23(request,env,ctx){
  const u=new URL(request.url);
  if(u.pathname==='/api/preview-admin-recovery'){
    return json({error:'تم إيقاف مسار استعادة الأدمن نهائيًا لأسباب أمنية',code:'ADMIN_RECOVERY_DISABLED'},410);
  }
  return commerceV22.fetch(request,env,ctx);
}

export default {fetch:fetchV23,scheduled(controller,env,ctx){return commerceV22.scheduled?.(controller,env,ctx);}};
