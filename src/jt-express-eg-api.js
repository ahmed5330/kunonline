import {__jtValidationInternals} from './jt-express-eg-validation.js';

const {md5Hex,md5Base64,LIVE_BASE}=__jtValidationInternals;
const ADD_ORDER_PATH='/webopenplatformapi/api/order/addOrder';
const GET_ORDERS_PATH='/webopenplatformapi/api/order/getOrders';
const TRACE_PATH='/webopenplatformapi/api/logistics/trace';
const PASSWORD_SALT='jadada236t2';
const clean=(value,max=2000)=>String(value??'').trim().slice(0,max);
const number=value=>Number.isFinite(Number(value))?Number(value):0;
const integer=value=>Math.max(1,Math.floor(number(value)||1));
const compact=value=>value&&typeof value==='object'&&!Array.isArray(value)?Object.fromEntries(Object.entries(value).filter(([,v])=>v!==undefined&&v!==null&&v!=='')):value;
const b64url=value=>String(value||'').replace(/\+/g,'-').replace(/\//g,'_').replace(/=+$/,'');

export function jtCredentials(secrets={}){
  const fields={
    apiAccount:clean(secrets.api_account||secrets.apiAccount,240),
    privateKey:clean(secrets.private_key||secrets.privateKey,500),
    sourceCode:clean(secrets.source_code||secrets.sourceCode,240),
    customerCode:clean(secrets.customer_code||secrets.customerCode,240),
    customerPassword:clean(secrets.customer_password||secrets.customer_pwd||secrets.customerPassword,500),
    senderName:clean(secrets.sender_name||secrets.senderName,220),
    senderMobile:clean(secrets.sender_mobile||secrets.senderMobile,80),
    senderPhone:clean(secrets.sender_phone||secrets.senderPhone,80),
    senderCompany:clean(secrets.sender_company||secrets.senderCompany,220),
    senderProv:clean(secrets.sender_prov||secrets.senderProvince||secrets.senderProv,160),
    senderCity:clean(secrets.sender_city||secrets.senderCity,160),
    senderArea:clean(secrets.sender_area||secrets.senderArea,220),
    senderStreet:clean(secrets.sender_street||secrets.senderStreet,900)
  };
  const senderReady=Boolean(fields.senderName&&fields.senderMobile&&fields.senderProv&&fields.senderCity&&fields.senderArea&&fields.senderStreet);
  return {fields,missing:['apiAccount','privateKey','sourceCode'].filter(key=>!fields[key]),enterpriseReady:Boolean(fields.customerCode&&fields.customerPassword),senderReady};
}

function businessDigest(customerCode,password,privateKey){
  const hashedPassword=md5Hex(password+PASSWORD_SALT).toUpperCase();
  return md5Base64(customerCode+hashedPassword+privateKey);
}

function withEnterprise(payload,fields){
  return {...payload,customerCode:fields.customerCode,digest:businessDigest(fields.customerCode,fields.customerPassword,fields.privateKey)};
}

export function jtWebhookToken(connectionId,secrets={}){
  const {fields,missing}=jtCredentials(secrets);
  if(missing.length)throw Object.assign(new Error('بيانات J&T الأساسية غير مكتملة'),{code:'JT_CREDENTIALS_MISSING'});
  return b64url(md5Base64(`kun-jt-webhook:${clean(connectionId,240)}:${fields.apiAccount}:${fields.sourceCode}:${fields.privateKey}`));
}

function normalizePhone(value){
  let raw=clean(value,80).replace(/[\s()\-]/g,'');
  if(raw.startsWith('+20'))raw='0'+raw.slice(3);
  else if(raw.startsWith('20')&&raw.length>=12)raw='0'+raw.slice(2);
  return raw;
}

function egyptCountry(value){
  const v=clean(value,30);
  return v==='100000'||v==='+20'||v==='20'?'EGY':(v||'EGY');
}

function mapGoodsType(value){
  const v=clean(value,120).toLowerCase();
  if(/clothes|cloth|apparel|fashion|ملابس/.test(v))return 'ITN1';
  if(/document|docs|مستند/.test(v))return 'ITN2';
  if(/food|طعام|غذ/.test(v))return 'ITN3';
  if(/digital|رقمي/.test(v))return 'ITN5';
  if(/daily|necessit|احتياجات/.test(v))return 'ITN6';
  if(/fragile|قابل للكسر/.test(v))return 'ITN7';
  if(/tool|أدوات/.test(v))return 'ITN8';
  if(/stationery|قرطاسية/.test(v))return 'ITN9';
  if(/furniture|أثاث/.test(v))return 'ITN10';
  if(/certificate|شهادة/.test(v))return 'ITN11';
  if(/machine|parts|قطع غيار/.test(v))return 'ITN12';
  if(/handicraft|حرف/.test(v))return 'ITN13';
  if(/production|materials|خامات/.test(v))return 'ITN14';
  if(/book|كتاب/.test(v))return 'ITN15';
  return 'ITN16';
}

function missingSenderFields(fields){
  const missing=[];
  if(!fields.senderName)missing.push('اسم الراسل');
  if(!fields.senderMobile)missing.push('رقم موبايل الراسل');
  if(!fields.senderProv)missing.push('محافظة الراسل');
  if(!fields.senderCity)missing.push('مدينة/حي الراسل');
  if(!fields.senderArea)missing.push('منطقة الراسل');
  if(!fields.senderStreet)missing.push('عنوان/شارع الراسل');
  return missing;
}

function requireSenderSetup(fields,senderReady){
  if(senderReady)return;
  const missing=missingSenderFields(fields);
  throw Object.assign(new Error(`بيانات الراسل المطلوبة لـ J&T ناقصة: ${missing.join('، ')}. افتح مركز التكاملات → J&T وأكمل بيانات شركتك/المخزن مرة واحدة ثم أعد إرسال الطلب.`),{status:409,code:'JT_SENDER_INFO_MISSING',missingSenderFields:missing});
}

function missingBusinessFields(fields){
  const missing=[];
  if(!fields.customerCode)missing.push('رقم حساب J&T / Customer Code');
  if(!fields.customerPassword)missing.push('Customer Password / API Password');
  return missing;
}

function requireCreateBusinessCredentials(fields,enterpriseReady){
  if(enterpriseReady)return;
  const missing=missingBusinessFields(fields);
  throw Object.assign(new Error(`إنشاء بوليصة J&T يحتاج بيانات Business Info بالإضافة إلى Developer Info: ${missing.join('، ')}. أدخل القيم التي سلّمتها J&T للحساب من مركز التكاملات؛ لا تستخدم Private Key بدل Customer Password.`),{status:409,code:'JT_BUSINESS_CREDENTIALS_MISSING',enterpriseCredentialsRequired:true,missingBusinessFields:missing});
}

function senderFrom(fields){
  const mobile=normalizePhone(fields.senderMobile),phone=normalizePhone(fields.senderPhone)||mobile;
  return compact({name:fields.senderName,company:fields.senderCompany||fields.senderName,mobile,phone,countryCode:'EGY',prov:fields.senderProv,city:fields.senderCity,area:fields.senderArea,street:fields.senderStreet});
}

export function buildJtCreatePayload(shipment={},secrets={},options={}){
  const {fields,missing,enterpriseReady,senderReady}=jtCredentials(secrets);
  if(missing.length)throw Object.assign(new Error('J&T Express يحتاج API Account وPrivate Key وSource Code'),{status:409,code:'JT_CREDENTIALS_MISSING'});
  requireSenderSetup(fields,senderReady);
  if(options?.requireBusiness===true)requireCreateBusinessCredentials(fields,enterpriseReady);
  const txlogisticId=clean(shipment.customerOrderNo||shipment.txlogisticId||shipment.orderRef||shipment.orderId,120),receiverName=clean(shipment.receiverName,220),mobile=normalizePhone(shipment.receiverPhone),phone2=normalizePhone(shipment.receiverPhone2)||mobile,province=clean(shipment.province,160),city=clean(shipment.city,160),area=clean(shipment.area,220),street=clean(shipment.street,900);
  if(!txlogisticId||!receiverName||!mobile||!province||!city||!area||!street)throw Object.assign(new Error('أكمل رقم الطلب واسم وهاتف وعنوان المستلم قبل إرسال الشحنة'),{status:400,code:'JT_SHIPMENT_FIELDS_MISSING'});
  const weight=Math.max(.01,number(shipment.weight)||1),quantity=integer(shipment.quantity),codAmount=Math.max(0,number(shipment.codAmount)),itemName=clean(shipment.itemName,500)||'Goods',currency=clean(shipment.currency,12)||'EGP',goodsType=mapGoodsType(shipment.itemType);
  const receiver=compact({name:receiverName,company:receiverName,mobile,phone:phone2,countryCode:egyptCountry(shipment.countryCode),prov:province,city,area,street,provCode:clean(shipment.provinceCode,80)||undefined,cityCode:clean(shipment.cityCode,80)||undefined,areaCode:clean(shipment.districtCode||shipment.areaCode,100)||undefined,countryAreaCode:clean(shipment.addressCountryCode,80)||undefined});
  const item={itemType:goodsType,itemName,chineseName:itemName,englishName:itemName,number:quantity,itemValue:codAmount,priceCurrency:currency,desc:itemName,itemUrl:''};
  let payload=compact({sourceCode:fields.sourceCode,txlogisticId,orderType:'1',serviceType:'01',deliveryType:'04',payType:codAmount>0?'PP_CASH':'PP_PM',expressType:'EZ',goodsType,invoceNumber:txlogisticId,weight,totalQuantity:quantity,itemsValue:codAmount,priceCurrency:currency,operateType:1,remark:clean(shipment.notes||shipment.pickupInfo,500),receiver,sender:senderFrom(fields),items:[item]});
  if((options?.includeEnterprise===true||options?.requireBusiness===true)&&enterpriseReady)payload=withEnterprise(payload,fields);
  return payload;
}

async function readResponse(response){
  const text=await response.text().catch(()=>''),data=(()=>{try{return text?JSON.parse(text):{};}catch{return {raw:text};}})(),raw=clean(data?.raw||text,700);
  return {response,data,code:clean(data?.code??data?.resultCode??data?.statusCode,80),message:clean(data?.msg||data?.message||data?.error||raw,700)};
}

async function signedPost(path,payload,secrets,{fetcher=fetch}={}){
  const {fields,missing}=jtCredentials(secrets);
  if(missing.length)throw Object.assign(new Error('بيانات J&T الأساسية غير مكتملة'),{status:409,code:'JT_CREDENTIALS_MISSING'});
  const bizContent=JSON.stringify(payload),timestamp=String(Date.now());
  let response;
  try{
    response=await fetcher(`${LIVE_BASE}${path}`,{method:'POST',headers:{Accept:'application/json','Content-Type':'application/x-www-form-urlencoded',apiAccount:fields.apiAccount,digest:md5Base64(bizContent+fields.privateKey),timestamp},body:new URLSearchParams({bizContent}).toString(),signal:AbortSignal.timeout(15000)});
  }catch(error){
    throw Object.assign(new Error(`تعذر الاتصال بـ J&T: ${clean(error?.message,300)||'network error'}`),{status:502,code:'JT_NETWORK_ERROR',cause:error});
  }
  return {...await readResponse(response),path,bizContent};
}

function dataCandidates(data){
  const roots=[data?.data,data?.result,data?.response,data],out=[];
  for(const root of roots){if(Array.isArray(root))out.push(...root);else if(root&&typeof root==='object')out.push(root);}
  return out;
}

function firstValue(data,keys){
  for(const row of dataCandidates(data))for(const key of keys){const value=row?.[key];if(value!==undefined&&value!==null&&clean(value))return clean(value,300);}
  return '';
}

export function parseJtShipmentResult(data={}){
  return {
    awb:firstValue(data,['billCode','bill_code','waybillCode','waybillNo','waybillNumber','trackingNumber','logisticsNo','mailNo','awb','awbNo','awb_no']),
    txlogisticId:firstValue(data,['txlogisticId','txLogisticId','customerOrderNo','orderNo','serialNumber']),
    sortingCode:firstValue(data,['sortingCode','sortCode','sorting_code','shortAddress']),
    lastCenterName:firstValue(data,['lastCenterName','centerName','dispatchCenterName'])
  };
}

function success(result){
  return result.response.ok&&(result.code==='1'||result.code==='200'||result.data?.success===true||result.data?.ok===true);
}

function duplicateLike(result){
  return /duplicate|already|exist|repeat|repeated|exists|duplicat|مكرر|موجود بالفعل/i.test(`${result.code} ${result.message}`);
}

function enterpriseCredentialHint(result){
  return /(customer\s*code|customer\s*password|customer\s*pwd|business.*digest|parameter.*digest|customer.*digest|signature verification failed)/i.test(`${result.code} ${result.message}`);
}

async function recoverExisting(txlogisticId,secrets,options={}){
  if(!txlogisticId)return null;
  try{
    const {fields,enterpriseReady}=jtCredentials(secrets),base={sourceCode:fields.sourceCode,command:1,serialNumber:[txlogisticId]};
    let result=await signedPost(GET_ORDERS_PATH,enterpriseReady?withEnterprise(base,fields):base,secrets,options);
    if(!success(result)&&enterpriseReady&&!enterpriseCredentialHint(result))result=await signedPost(GET_ORDERS_PATH,base,secrets,options);
    if(!success(result))return null;
    const parsed=parseJtShipmentResult(result.data);
    return parsed.awb?{...parsed,recovered:true,raw:result.data}:null;
  }catch{return null;}
}

// Read-only recovery for an uncertain prior addOrder response. Never create a
// second shipment for an outstanding server-side claim. Require an explicit
// matching provider reference before attaching its AWB to a Kun order.
export async function lookupJtShipmentByReference({txlogisticId,secrets,fetcher=fetch}){
  const ref=clean(txlogisticId,120);
  if(!ref)throw Object.assign(new Error('مرجع J&T مطلوب للمطابقة'),{status:400,code:'JT_RECOVERY_REFERENCE_REQUIRED'});
  const found=await recoverExisting(ref,secrets,{fetcher});
  if(!found)return null;
  if(!found.txlogisticId||clean(found.txlogisticId,120)!==ref)
    throw Object.assign(new Error('J&T أعادت شحنة دون مرجع مطابق بصورة مؤكدة. لن تُربط بالأوردر.'),{status:409,code:'JT_RECOVERY_REFERENCE_MISMATCH'});
  return found;
}

async function postCreate(payload,secrets,{fetcher=fetch}={}){
  return signedPost(ADD_ORDER_PATH,payload,secrets,{fetcher});
}

export async function createJtShipment({shipment,secrets,fetcher=fetch}){
  const {fields,enterpriseReady}=jtCredentials(secrets);
  requireCreateBusinessCredentials(fields,enterpriseReady);
  const payload=buildJtCreatePayload(shipment,secrets,{requireBusiness:true}),txlogisticId=payload.txlogisticId;
  let result;
  try{
    result=await postCreate(payload,secrets,{fetcher});
  }catch(error){
    const recovered=await recoverExisting(txlogisticId,secrets,{fetcher});
    if(recovered)return {ok:true,...recovered,txlogisticId:recovered.txlogisticId||txlogisticId,payload,businessAuthUsed:true};
    throw error;
  }
  if(success(result)){
    const parsed=parseJtShipmentResult(result.data);
    if(!parsed.awb){
      const recovered=await recoverExisting(txlogisticId,secrets,{fetcher});
      if(recovered)return {ok:true,...recovered,txlogisticId:recovered.txlogisticId||txlogisticId,payload,path:result.path,businessAuthUsed:true};
      throw Object.assign(new Error('J&T قبلت الطلب لكن لم ترجع Bill Code (رقم البوليصة) في الاستجابة، ولم يظهر الرقم بعد في Get Orders. لم ننقل الأوردر إلى جاري الشحن حتى لا نفقد رقم التتبع.'),{status:502,code:'JT_AWB_MISSING',jtResponse:result.data});
    }
    return {ok:true,...parsed,txlogisticId:parsed.txlogisticId||txlogisticId,payload,raw:result.data,path:result.path,businessAuthUsed:true,enterpriseRetried:false};
  }
  if(duplicateLike(result)){
    const recovered=await recoverExisting(txlogisticId,secrets,{fetcher});
    if(recovered)return {ok:true,...recovered,txlogisticId:recovered.txlogisticId||txlogisticId,payload,businessAuthUsed:true};
  }
  const businessRejected=enterpriseCredentialHint(result);
  const hint=businessRejected?' راجع رقم حساب J&T / Customer Code وCustomer Password (API Password) من بيانات التكامل؛ لا تستخدم Private Key مكان كلمة المرور.':'';
  throw Object.assign(new Error(`J&T رفضت إنشاء الشحنة${result.code?` (${result.code})`:''}: ${result.message||`HTTP ${result.response.status}`}.${hint}`),{status:result.response.status>=500?502:422,code:businessRejected?'JT_BUSINESS_CREDENTIALS_REJECTED':'JT_CREATE_REJECTED',jtCode:result.code,httpStatus:result.response.status,jtResponse:result.data,enterpriseCredentialsRequired:businessRejected,businessAuthUsed:true});
}

export async function trackJtShipment({awb,secrets,fetcher=fetch}){
  const code=clean(awb,160);
  if(!code)throw Object.assign(new Error('رقم البوليصة / Bill Code مطلوب للتتبع'),{status:400,code:'JT_AWB_REQUIRED'});
  const {fields,enterpriseReady}=jtCredentials(secrets),base={sourceCode:fields.sourceCode,billCodes:code};
  let result=await signedPost(TRACE_PATH,base,secrets,{fetcher});
  if(!success(result)&&enterpriseReady&&enterpriseCredentialHint(result))result=await signedPost(TRACE_PATH,withEnterprise(base,fields),secrets,{fetcher});
  if(!success(result))throw Object.assign(new Error(`تعذر جلب تتبع J&T${result.code?` (${result.code})`:''}: ${result.message||`HTTP ${result.response.status}`}`),{status:result.response.status>=500?502:422,code:'JT_TRACK_REJECTED',jtCode:result.code,jtResponse:result.data});
  return {ok:true,awb:code,data:result.data};
}

export const __jtApiInternals={ADD_ORDER_PATH,GET_ORDERS_PATH,TRACE_PATH,LIVE_BASE,businessDigest,signedPost,success,parseJtShipmentResult,senderFrom,missingSenderFields,missingBusinessFields,requireCreateBusinessCredentials,enterpriseCredentialHint,withEnterprise};
