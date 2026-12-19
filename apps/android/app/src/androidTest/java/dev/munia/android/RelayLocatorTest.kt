package dev.munia.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayLocatorTest {
    @Test fun importedLocatorsSurviveSavingWithoutPairingToken() {
        val primary = "192.168.1.20:42179"
        val tail = "100.64.0.10:42179"
        val payload = JSONObject().put("transport", "lan").put("version", 2)
            .put("hostEndpointId", "a".repeat(64)).put("hostName", "Mac")
            .put("pairingToken", RelayPairingPayload.encodeToken(ByteArray(16))).put("locator", primary)
        assertEquals(primary, RelayPairingPayload.parse(payload.toString()).device.nativeLocators)
        payload.put("extraLocators", JSONArray().put(tail))
        val saved = RelayPairingPayload.parse(payload.toString()).device.toJson()
        assertTrue(!JSONObject(saved).has("pairingToken"))
        assertEquals("$primary,$tail", RelayDevice.parse(saved).nativeLocators)
    }
}
