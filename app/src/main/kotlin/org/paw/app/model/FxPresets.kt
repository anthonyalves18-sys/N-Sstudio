package org.paw.app.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class FxPreset(val name: String, val effects: List<Effect>, val id: String = UUID.randomUUID().toString())

internal fun encodePresets(items: List<FxPreset>): String = JSONObject().apply {
    put("version", 1)
    put("items", JSONArray().apply {
        for (item in items) put(JSONObject().apply {
            put("name", item.name)
            put("id", item.id)
            put("effects", JSONArray(item.effects.map { it.toJson() }))
        })
    })
}.toString()

internal fun decodePresets(text: String): List<FxPreset> {
    val root = JSONObject(text)
    require(root.getInt("version") == 1)
    val items = root.getJSONArray("items")
    return List(items.length()) { i ->
        val item = items.getJSONObject(i)
        val chain = item.getJSONArray("effects")
        val effects = List(chain.length()) { j ->
            val effect = chain.getJSONObject(j)
            effect.getBoolean("bypass")
            effect.getDouble("mix")
            effectFromJson(effect)
        }
        FxPreset(item.getString("name"), effects, item.getString("id"))
    }.also { require(it.distinctBy { preset -> preset.id }.size == it.size) }
}

internal fun compatibleChain(chain: List<Effect>, catalog: List<PluginInfo>): Boolean =
    chain.isNotEmpty() && chain.all { effect ->
        val plugin = catalog.find { it.id == effect.pluginId } ?: return@all false
        effect.mix in 0f..1f && effect.values.size == plugin.ports.size &&
            plugin.ports.indices.all { i ->
                val port = plugin.ports[i]
                val v = effect.values[i]
                v.isFinite() && v in port.min..port.max &&
                    (!port.integer || v % 1f == 0f) && (!port.toggled || v == 0f || v == 1f)
            }
    }
