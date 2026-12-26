package com.droiddeck.launcher.stores.epic

import org.json.JSONObject

object EpicApiClient {
    private fun request(token: String, namespace: String, catalogItemId: String) =
        JSONObject().put("accessToken", token).put("namespace", namespace).put("catalogItemId", catalogItemId)

    @JvmStatic
    fun getManifestApiJson(token: String, namespace: String, catalogItemId: String, appName: String): String? =
        EpicNative.call("build.info", request(token, namespace, catalogItemId).put("appName", appName))
            ?.optJSONObject("info")?.toString()

    @JvmStatic
    fun getCustomAttribute(token: String, namespace: String, catalogItemId: String, name: String): String? {
        val answer = EpicNative.call("catalog.attribute", request(token, namespace, catalogItemId).put("name", name)) ?: return null
        if (answer.optBoolean("unknown", false) || !answer.has("value")) return null
        return answer.optString("value", "")
    }

    fun getCustomAttributes(token: String, namespace: String, catalogItemId: String, names: List<String>): Map<String, String>? {
        val answer = EpicNative.call(
            "catalog.attributes",
            request(token, namespace, catalogItemId).put("names", org.json.JSONArray(names)),
        ) ?: return null
        if (answer.optBoolean("unknown", false)) return null
        val values = answer.optJSONObject("values") ?: return null
        return names.associateWith { values.optString(it, "") }
    }

    fun requiresOwnershipToken(token: String, namespace: String, catalogItemId: String): Boolean? =
        getCustomAttribute(token, namespace, catalogItemId, "OwnershipToken")?.trim()?.lowercase()?.let { it == "true" }

    fun ownershipToken(token: String, accountId: String, namespace: String, catalogItemId: String): ByteArray? =
        EpicNative.fetch("launch.ownershipToken", request(token, namespace, catalogItemId).put("accountId", accountId))
            ?.takeIf { it.isNotEmpty() }

    internal fun catalogDetails(token: String, namespace: String, catalogItemId: String): JSONObject? =
        EpicNative.call("catalog.details", request(token, namespace, catalogItemId))?.optJSONObject("details")

    internal fun storeUrl(namespace: String, catalogItemId: String, country: String): String? =
        EpicNative.call(
            "shop.storeUrl",
            JSONObject().put("namespace", namespace).put("catalogItemId", catalogItemId).put("country", country),
        )?.optString("url", "")?.ifEmpty { null }

    internal fun exchangeCode(token: String): String? =
        EpicNative.call("auth.exchange", JSONObject().put("accessToken", token))?.optString("code", "")?.ifEmpty { null }
}
