import {now,rid,round2,mirrorLegacyBalance,ensureWalletAccount,safeMirrorAfterLedgerCommit} from './wallet-core.js';

export async function adminCreditWallet(env,clientId,amount,actor='admin',note='Manual admin credit',options={}){
  amount=round2(amount);if(!Number.isFinite(amount)||amount<=0)throw Object.assign(new Error('المبلغ لازم يكون رقمًا صالحًا أكبر من صفر'),{status:400,code:'ADMIN_CREDIT_AMOUNT_INVALID'});
  const requestId=String(options?.requestId||'').trim();
  if(requestId&&!/^[a-zA-Z0-9:_-]{8,128}$/.test(requestId)){
    throw Object.assign(new Error('رمز عملية التصحيح غير صحيح'),{status:400,code:'ADMIN_CREDIT_KEY_INVALID'});
  }
  await ensureWalletAccount(env,clientId);
  const ts=now(),logId=rid('WLG'),key=requestId?`admin-credit:${clientId}:${requestId}`:`admin-credit:${crypto.randomUUID()}`;
  const existing=()=>env.DB.prepare('SELECT id,amount FROM wallet_log WHERE client_id=? AND idempotency_key=? LIMIT 1').bind(clientId,key).first();
  const result=async(prev)=>{
    if(round2(prev.amount)!==amount)throw Object.assign(new Error('رمز عملية التصحيح مستخدم بالفعل لمبلغ مختلف'),{status:409,code:'ADMIN_CREDIT_KEY_CONFLICT'});
    const row=await env.DB.prepare('SELECT balance FROM wallet_accounts WHERE client_id=?').bind(clientId).first();
    return {ok:true,alreadyCredited:true,clientId,balance:round2(row?.balance),walletLogId:prev.id,...await safeMirrorAfterLedgerCommit(env,clientId)};
  };
  const prior=requestId?await existing():null;
  if(prior)return result(prior);
  try{
    await env.DB.batch([
      env.DB.prepare('UPDATE wallet_accounts SET balance=ROUND(balance+?,2),updated_at=? WHERE client_id=?').bind(amount,ts,clientId),
      env.DB.prepare(`INSERT INTO wallet_log (id,client_id,store_id,type,amount,balance_after,note,created_at,created_by,reference_type,reference_id,idempotency_key,metadata_json)
        SELECT ?,?,NULL,'topup',?,balance,?,?,?,?,?,?,? FROM wallet_accounts WHERE client_id=?`)
        .bind(logId,clientId,amount,String(note||'Manual admin credit'),ts,actor,'admin_adjustment',logId,key,JSON.stringify({source:'admin_direct'}),clientId)
    ]);
  }catch(error){
    if(requestId&&/UNIQUE constraint failed|idx_wallet_log_idempotency/i.test(String(error?.message||error))){
      const credited=await existing();
      if(credited)return result(credited);
    }
    throw error;
  }
  const row=await env.DB.prepare('SELECT balance FROM wallet_accounts WHERE client_id=?').bind(clientId).first();
  const mirror=await safeMirrorAfterLedgerCommit(env,clientId);
  return {ok:true,alreadyCredited:false,clientId,balance:round2(row?.balance),walletLogId:logId,...mirror};
}

export async function sanitizeLegacyStateBilling(env,state){
  if(!state||!Array.isArray(state.clients))return state;
  const {results=[]}=await env.DB.prepare("SELECT client_id,balance FROM wallet_accounts WHERE billing_version='v27'").all();
  const map=new Map(results.map(x=>[String(x.client_id),x]));
  for(const c of state.clients||[]){const account=map.get(String(c.id));if(!account)continue;c.walletFeePerOrder=0;c.walletBalance=round2(account.balance);}
  return state;
}


export async function syncLegacyBillingMirrors(env){
  const {results=[]}=await env.DB.prepare("SELECT client_id,balance FROM wallet_accounts WHERE billing_version='v27'").all();
  const outcomes=[];for(const row of results){try{outcomes.push({clientId:row.client_id,ok:await mirrorLegacyBalance(env,row.client_id,row.balance,{disableLegacyFee:true})})}catch(error){outcomes.push({clientId:row.client_id,ok:false,error:String(error?.message||error)})}}return outcomes;
}
