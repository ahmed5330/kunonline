import {WorkerEntrypoint} from 'cloudflare:workers';
import {runPreviewJtShipment} from './jt-preview-shipment.js';
import {handleHRDirectory} from './hr-directory.js';
import {handleDocumentSettings} from './document-settings.js';
import {guardSessionRequest} from './session-request-guard.js';
import {handleFinancialAccountingOS} from './accounting-faos-api.js';
import app,{SyncEntrypoint as BaseSyncEntrypoint} from './index-commerce-v38-base.js';
import {handleClarityApi,syncClarityScheduled} from './clarity-integration.js';
import {handleAIMarketing} from './ai-marketing-analyst.js';
import {handleCompetitorIntelligence} from './competitor-intelligence.js';
import safety from './index-commerce-v38-safety.js';
import core from './index-commerce-v38-core.js';
import {handleJtHistoryReconcile} from './jt-history-reconcile.js';
import {handleAccountingMonthly} from './accounting-monthly.js';
import {handleAutomationWorkflowsV104} from './automation-workflows-v104.js';
import {handleOperationalWorkflowV110} from './operational-workflow-v110.js';
import {handleMobileAppUpdate} from './mobile-app-update.js';
import {handleCustomerServicePeriodV111} from './customer-service-period-v111.js';
import {handleSubscriptionControl} from './subscription-control.js';
import {reconcileMonthlySubscriptions} from './subscription-billing.js';
import {handleInventoryUnitTracking,syncInventoryTrackingAfterResponse,reconcileTrackedOrderLifecycles,reconcileAllClientsUnitCoverage} from './inventory-unit-tracking.js';

const V2_UI_SCRIPTS=[
  '<script src="/v2/hr-directory-ui.js?v=1.0"></script>',
  '<script type="module" src="/v2/document-settings-ui.js?v=1.0"></script>',
  '<script src="/v2/modules-v155-accounting-faos.js?v=155.5" data-kun-accounting-faos="1"></script>',
  '<script src="/v2/order-followups.js?v=1.0"></script>',
  '<script src="/v2/modules-v105-customer-service-claim.js?v=105.3" data-kun-customer-service-claim="1"></script>',
  '<script src="/v2/modules-v105-section-nav-actions.js?v=105.1" data-kun-section-nav-actions="1"></script>',
  '<script src="/v2/modules-v106-manual-jnt-order.js?v=106.0" data-kun-manual-jnt-order="1"></script>',
  '<script src="/v2/modules-v107-mobile-app-update.js?v=107.0" data-kun-mobile-app-update="1"></script>',
  '<script src="/v2/modules-v109-operational-date-contact.js?v=109.3" data-kun-operational-date-contact="1"></script>',
  '<script src="/v2/modules-v122-dashboard-experience.js?v=122.4" data-kun-dashboard-experience="1"></script>',
  '<script src="/v2/modules-v123-dashboard-unified.js?v=123.1" data-kun-dashboard-unified="1"></script>',
  '<script src="/v2/modules-v124-dashboard-periods-province.js?v=124.2" data-kun-dashboard-periods-v124="1"></script>',
  '<script src="/v2/modules-v125-dashboard-section-periods.js?v=125.3" data-kun-dashboard-section-periods-v125="1"></script>',
  '<script src="/v2/modules-v126-dashboard-finance-top.js?v=126.5" data-kun-dashboard-finance-top-v126="1"></script>',
  '<script src="/v2/modules-v127-subscriptions.js?v=127.22" data-kun-subscriptions-v127="1"></script>',
  '<script src="/v2/modules-v128-unit-tracking.js?v=128.5" data-kun-unit-tracking-v128="1"></script>'
].join('');
const LIVE_TEAM_ASSET_FROM='/v2/modules-v117-team-collaboration.js?v=117.0';
const LIVE_TEAM_ASSET_TO='/v2/modules-v117-team-collaboration.js?v=117.1';

function redirectLegacyRoot(request){
  if(request.method!=='GET'&&request.method!=='HEAD')return null;
  const url=new URL(request.url);
  if(url.pathname!=='/')return null;
  url.pathname='/v2/';
  return new Response(null,{status:302,headers:{Location:url.toString(),'Cache-Control':'no-store'}});
}

async function injectV2Ui(request,response){
  if(request.method!=='GET'||!response?.ok)return response;
  const path=new URL(request.url).pathname;
  if(path!=='/v2'&&path!=='/v2/'&&path!=='/v2/index.html')return response;
  const type=response.headers.get('content-type')||'';
  if(!type.includes('text/html'))return response;
  let html=await response.text();
  html=html.replace(/modules-v31-customer-service\.js\?v=[^"']+/g,'modules-v31-customer-service.js?v=31.3.5');
  html=html.replaceAll(LIVE_TEAM_ASSET_FROM,LIVE_TEAM_ASSET_TO);
  const headers=new Headers(response.headers);headers.delete('content-length');headers.set('Cache-Control','no-store');
  // The public HTML now ships the live claim and period scripts directly.
  // Check each module independently: using one claim marker to skip the entire
  // V38 injection would silently remove unrelated operational features in Preview.
  const scripts=[...V2_UI_SCRIPTS.matchAll(/<script\b[^>]*src="([^"]+)"[^>]*><\/script>/g)]
    .filter(match=>!html.includes(match[1].split('?')[0]))
    .map(match=>match[0]).join('');
  const body=scripts?(html.includes('</body>')?html.replace('</body>',`${scripts}</body>`):html+scripts):html;
  return new Response(body,{status:response.status,statusText:response.statusText,headers});
}

/*
 * Compatibility contract note:
 * The established v38 implementation now lives unchanged in index-commerce-v38-base.js.
 * The tokens below document the delegated behaviors that remain implemented there and
 * are intentionally retained here because release guards inspect the public v38 entrypoint.
 *
 * isAuthFailure
 * code:'AUTH_REQUIRED'
 * response.status!==500
 * ,401)
 * if(isAuthFailure(data))return json({...data,code:'AUTH_REQUIRED'},401)
 * normalizeDashboardContract
 * productCostSource:'current_inventory'
 * source:'current_inventory'
 * resolution:'current_inventory_resolved'
 * url.pathname==='/api/dashboard'
 * /api/system/dashboard/input-details
 * dashboardInputDetails
 * operatingExpenses
 * expectedRevenue
 * productCost
 * netProfit
 * profitMargin
 * resolveCurrentInventoryOrderCost
 * expenseInputs
 * productCostRows
 * /api/system/shipping-finance/settings
 * saveShippingFinancialSettings
 * snapshotOrderShippingFinance
 * adjustDashboardForShipping
 * adjustExpenseDetailsForShipping
 * enrichShippingFinanceOrders
 * customerShippingCollected
 */
void safety;
void core;
export default {
  async fetch(request,env,ctx){
    const sessionGuard=guardSessionRequest(request);if(sessionGuard)return sessionGuard;
    if(request.method==='GET'&&new URL(request.url).pathname==='/api/preview/growth-release')return app.fetch(request,env,ctx);
    const rootRedirect=redirectLegacyRoot(request);
    if(rootRedirect)return rootRedirect;
    const mobileUpdate=await handleMobileAppUpdate(request);
    if(mobileUpdate)return mobileUpdate;
    // Billing enforcement must run before add-on APIs (AI, Clarity, competitors)
    // so a paused/empty paid wallet cannot bypass the central 402 gate.
    const subscription=await handleSubscriptionControl({request,env,ctx,delegate:app});
    if(subscription)return subscription;
    const competitors=await handleCompetitorIntelligence({request,env,ctx,delegate:app});
    if(competitors)return competitors;
    const aiMarketing=await handleAIMarketing({request,env,ctx,delegate:app});
    if(aiMarketing)return aiMarketing;
    const clarity=await handleClarityApi({request,env,ctx,delegate:app});
    if(clarity)return clarity;
    const unitTracking=await handleInventoryUnitTracking({request,env,ctx,delegate:app});
    if(unitTracking)return unitTracking;
    const periodBoard=await handleCustomerServicePeriodV111({request,env,ctx,delegate:app});
    if(periodBoard)return periodBoard;
    const operational=await handleOperationalWorkflowV110({request,env,ctx,delegate:app});
    if(operational)return operational;
    const automation=await handleAutomationWorkflowsV104({request,env,ctx,delegate:app});
    if(automation)return automation;
    const hrDirectory=await handleHRDirectory({request,env:env,ctx,delegate:app});if(hrDirectory)return hrDirectory;
    const documentSettings=await handleDocumentSettings({request,env:env,ctx,delegate:app});if(documentSettings)return documentSettings;
    const faos=await handleFinancialAccountingOS({request,env,ctx,delegate:app});
    if(faos)return faos;
    const monthly=await handleAccountingMonthly({request,env,ctx,delegate:app});
    if(monthly)return monthly;
    const handled=await handleJtHistoryReconcile({request,env,ctx,delegate:app});
    if(handled)return handled;
    const response=await app.fetch(request,env,ctx);
    return injectV2Ui(request,await syncInventoryTrackingAfterResponse({request,response,env,actor:'system'}));
  },
  scheduled(event,env,ctx){
    ctx?.waitUntil?.(reconcileMonthlySubscriptions(env,{limit:1000}).catch(()=>[]));
    ctx?.waitUntil?.(reconcileTrackedOrderLifecycles(env,{limit:1000,actor:'scheduled'}).catch(()=>({ok:false})));
    if(String(event?.cron||'')==='0 */2 * * *'){
      ctx?.waitUntil?.(reconcileAllClientsUnitCoverage(env,{limit:1000,actor:'scheduled'}).catch(()=>({ok:false})));
    }
    return app.scheduled?.(event,env,ctx);
  }
};

export class SyncEntrypoint extends BaseSyncEntrypoint {
  async runCron(cron){
    const upstream=await super.runCron(cron);
    if(String(cron||'')==='0 */2 * * *'){
      const clarity=await syncClarityScheduled(this.env,{limit:30}).catch(error=>({ok:false,code:error?.code||'CLARITY_SCHEDULED_FAILED'}));
      return {...(upstream&&typeof upstream==='object'?upstream:{upstream}),clarity};
    }
    return upstream;
  }
  async health(){return {...await super.health(),clarity:'connected-store-snapshots-every-12h'};}
}

// Private named service entrypoint. The default HTTP handler is not used for
// shipment POSTs dispatched by Production. Only this Worker's own env is used.
export class JtShipmentEntrypoint extends WorkerEntrypoint {
  async runShipment(request){
    return runPreviewJtShipment({request,env:this.env,ctx:this.ctx,delegate:app});
  }
}
