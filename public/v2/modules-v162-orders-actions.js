/* Kun Online v162 — ترتيب إجراءات شاشة الطلبات (الجولة الثانية).
   إجراء أساسي واحد فوق الجدول، والباقي جوّه قائمة «أدوات». تغييرات واجهة بس. */
(function(){
  if(window.KunOrdersActionsV162)return;
  // ظاهر دايماً: «+ طلب جديد» و«تحديث». الباقي جوّه «أدوات». أزرار الرجوع المكرّرة بتتخفي.
  const LABELS=['مزامنة الطلبات','إصلاح مزامنة Easy Orders','بانتظار تأكيد رقم الطلب التالي','استيراد شيت'];
  const HIDE_STRAY=/رجوع|السابق/;
  const norm=t=>String(t||'').replace(/\s+/g,' ').trim();
  let queued=false;
  const root=()=>document.getElementById('root');
  const head=()=>{const r=root();return r?r.querySelector(':scope > .page-head'):null};
  function ensureStyle(){if(document.getElementById('kunOrdersActions162Style'))return;const s=document.createElement('style');s.id='kunOrdersActions162Style';s.textContent=`
    .orders-tools{position:relative;display:inline-block;margin-inline-start:8px}
    .orders-tools>summary{list-style:none;cursor:pointer;user-select:none}
    .orders-tools>summary::-webkit-details-marker{display:none}
    .orders-tools>summary::after{content:"⌄";font-size:11px;margin-inline-start:6px;opacity:.7}
    .orders-tools[open]>summary::after{content:"⌃"}
    .orders-tools-menu{position:absolute;inset-inline-start:0;top:calc(100% + 6px);z-index:45;min-width:250px;background:var(--card,#fff);border:1px solid var(--line,#E6EAF0);border-radius:12px;box-shadow:0 18px 44px rgba(15,23,42,.18);padding:6px;display:grid;gap:4px}
    .orders-tools-menu>*{width:100%!important;text-align:right;justify-content:flex-start;margin:0!important;white-space:normal;line-height:1.5}
    #root .page-head .orders-primary{box-shadow:0 6px 16px rgba(14,80,149,.22)}
    #root .page-head .orders-tools-hidden{display:none!important}
    body[data-theme="dark"] .orders-tools-menu{background:#192537;border-color:#314256;box-shadow:0 18px 44px rgba(0,0,0,.45)}
    body[data-theme="dark"] #root .orders-tools>summary{background:#22334A;color:#CFE0F2;border-color:#314256}
  `;document.head.appendChild(s)}
  function ensureMenu(h){
    let m=h.querySelector('.orders-tools');
    if(!m){m=document.createElement('details');m.className='orders-tools';m.innerHTML='<summary class="btn soft orders-tools-btn">أدوات</summary><div class="orders-tools-menu"></div>'}
    return m;
  }
  function organize(){
    const h=head();if(!h)return;
    if(!h.querySelector('#newOrder'))return;
    ensureStyle();
    const primary=h.querySelector('#newOrder');if(primary)primary.classList.add('orders-primary');
    const menu=ensureMenu(h),box=menu.querySelector('.orders-tools-menu');
    const matches=label=>LABELS.some(l=>label.includes(l));
    const candidates=[...h.querySelectorAll('button,a,[role="button"],.chip,span')].filter(el=>!el.closest('.orders-tools')&&el.id!=='newOrder'&&el.children.length<=2&&matches(norm(el.textContent)));
    for(const el of [...h.querySelectorAll('button,a,[role="button"]')]){
      if(el.closest('.orders-tools')||el.id==='newOrder')continue;
      const t=norm(el.textContent);
      if(t&&(HIDE_STRAY.test(t)||matches(t)))el.classList.add('orders-tools-hidden');
    }
    for(const el of candidates){
      const label=norm(el.textContent);
      if([...box.children].some(x=>norm(x.textContent)===label)){el.classList.add('orders-tools-hidden');continue}
      box.appendChild(el);
    }
    if(box.children.length&&!menu.isConnected){const spacer=h.querySelector('.spacer');if(spacer&&spacer.parentElement===h)spacer.insertAdjacentElement('afterend',menu);else h.appendChild(menu)}
    if(!box.children.length&&menu.isConnected)menu.remove();
    if(menu.isConnected&&!h.classList.contains('orders-head-v162'))h.classList.add('orders-head-v162');
  }
  function schedule(){if(queued)return;queued=true;setTimeout(()=>{queued=false;try{organize()}catch(e){}},120)}
  new MutationObserver(schedule).observe(document.getElementById('root')||document.body,{childList:true,subtree:true});
  document.addEventListener('click',e=>{const s=e.target.closest?.('.orders-tools');if(s)return;document.querySelectorAll('.orders-tools[open]').forEach(d=>d.open=false)});
  window.KunOrdersActionsV162={version:'162.0',organize};schedule();
})();
