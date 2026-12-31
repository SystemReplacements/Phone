package org.sysreplace.phone

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.telecom.Call
import android.telecom.CallScreeningService
import android.telecom.TelecomManager
import org.sysreplace.common.SRSettings

/**
 * Makes Phone choosable as the "Caller ID & spam" app. Calls are only stopped when the user turned
 * that on in settings: from numbers that aren't in contacts, or from hidden numbers. Nothing leaves the phone.
 */
class ScreeningService : CallScreeningService() {
    override fun onScreenCall(details: Call.Details) {
        SRSettings.init(this)
        val incoming = Build.VERSION.SDK_INT < 29 || details.callDirection == Call.Details.DIRECTION_INCOMING
        val number = details.handle?.schemeSpecificPart.orEmpty()
        val hidden = number.isBlank() || (Build.VERSION.SDK_INT >= 30 && details.handlePresentation != TelecomManager.PRESENTATION_ALLOWED)
        val block = incoming && when {
            hidden -> SRSettings.bool("ph_block_hidden", false)
            SRSettings.bool("ph_block_unknown", false) ->
                checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED && Contacts.idOf(this, number) == null
            else -> false
        }
        val r = CallResponse.Builder()
        if (block) r.setDisallowCall(true).setRejectCall(true).setSkipNotification(false).setSkipCallLog(false)
        respondToCall(details, r.build())
    }
}
