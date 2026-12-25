package com.kunonline.callerid

import android.content.Context
import android.telecom.Call
import android.telecom.CallScreeningService
import kotlin.concurrent.thread

class KunCallScreeningService : CallScreeningService() {
    private fun observed(customer: CallerCustomer, number: String, incoming: Boolean) {
        val app = applicationContext
        val orderId = customer.orderId
        if (!CallActivityStore.markObserved(app, orderId, number, incoming)) return
        if (!KunApi.hasSession(app)) return
        thread(name = "kun-observed-call-log") {
            val id = orderId ?: return@thread
            runCatching {
                KunCustomerServiceApi.claimContact(app, id, selectedClientId = customer.clientId, selectedStoreId = customer.storeId)
            }
            runCatching {
                KunCustomerServiceApi.logContact(
                    app, id, "phone", "screened",
                    if (incoming) "incoming" else "outgoing",
                    selectedClientId = customer.clientId,
                    selectedStoreId = customer.storeId
                )
            }
        }
    }

    override fun onScreenCall(callDetails: Call.Details) {
        val app = applicationContext
        val incoming = callDetails.callDirection == Call.Details.DIRECTION_INCOMING
        val number = PhoneNormalizer.normalize(callDetails.handle?.schemeSpecificPart)
        val callToken = "$number:${System.nanoTime()}"

        // Android requires a fast screening response. Never wait for network here.
        if (incoming) {
            respondToCall(callDetails, CallResponse.Builder().build())
        }

        if (number.isBlank()) return
        val cached = CustomerCache.lookup(app, number)
        if (cached != null) {
            observed(cached, number, incoming)
            CallerOverlay.show(app, cached, incoming, callToken = callToken)
        }

        // A live lookup restores details when newer APKs have an empty/stale
        // order-list cache. Network calls never block Android's screening response
        // and never resurrect a card the agent already dismissed.
        if (!KunApi.hasSession(app)) return
        thread(name = "kun-call-live-lookup") {
            val fresh = KunApi.lookupCallerLive(app, number)
            if (fresh != null) {
                observed(fresh, number, incoming)
                if (fresh != cached) {
                    CallerOverlay.show(app, fresh, incoming, callToken = callToken, onlyIfNotDismissed = true)
                }
            }
        }
    }
}
