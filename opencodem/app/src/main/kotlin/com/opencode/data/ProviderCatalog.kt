package com.opencode.data

import org.json.JSONObject

internal fun JSONObject.customProviderIds(): Set<String> = keys().asSequence().filter { id ->
    optJSONObject(id)?.let { it.has("package") || it.has("npm") } == true
}.toSet()

internal fun JSONObject.disabledProviderIds() = optJSONArray("policies").objects()
    .filter { it.str("action") == "provider.use" && it.str("effect") == "deny" }
    .mapNotNull { it.str("resource") }.toSet()

/** A full response replaces the previous catalog. Only disabled entries may be
 * missing by design. A partial refresh carries the last full catalog forward. */
internal fun catalogModels(
    previous: Collection<Model>, fetched: List<Model>?, selected: Model?,
    providers: JSONObject, available: Set<String>, disabled: Set<String>,
): List<Model> {
    val custom = providers.customProviderIds()
    val pool = linkedMapOf<String, Model>()
    fun entry(m: Model) = providers.optJSONObject(m.provider)?.optJSONObject("models")?.optJSONObject(m.id)
    for (m in previous) {
        if (fetched == null || m.provider in disabled || entry(m)?.optBoolean("disabled") == true)
            pool[m.ref] = m
    }
    for (m in fetched.orEmpty()) pool[m.ref] = m
    if (selected != null) pool.putIfAbsent(selected.ref, selected)
    for (id in providers.keys()) {
        val config = providers.optJSONObject(id) ?: continue
        val models = config.optJSONObject("models") ?: continue
        for (key in models.keys()) {
            val o = models.optJSONObject(key) ?: continue
            val ref = "$id/$key"
            val old = pool[ref]
            if (id !in custom && !o.optBoolean("disabled") && old == null) continue
            val base = old ?: Model(key, id, key, emptyList(), false, 0, null, null, 0)
            val inputs = o.optJSONObject("capabilities")?.optJSONArray("input")
            pool[ref] = base.copy(
                name = o.str("name") ?: base.name,
                images = inputs?.let { "image" in it.strings() } ?: base.images,
                context = o.optJSONObject("limit")?.optLong("context", base.context) ?: base.context,
            )
        }
    }
    return pool.values.filter { m ->
        val config = providers.optJSONObject(m.provider)
        val explicit = config?.str("package") == "@opencode/ai/providers/openai-compatible" &&
            config.has("models")
        (m.provider in available || m.provider in custom || m.provider in disabled) &&
            (!explicit || entry(m) != null)
    }.map { it.copy(enabled = entry(it)?.optBoolean("disabled") != true) }
}

/** Keep unrelated policies, even if they happen to use the same resource ID. */
internal fun JSONObject.removeProviderReferences(id: String, replacement: String? = null) {
    optJSONObject("providers")?.remove(id)
    optJSONObject("provider")?.remove(id)
    optJSONArray("policies")?.let { rules ->
        for (i in rules.length() - 1 downTo 0) {
            val rule = rules.optJSONObject(i) ?: continue
            if (rule.str("action") != "provider.use" || rule.str("resource") != id) continue
            if (replacement == null) rules.remove(i) else rule.put("resource", replacement)
        }
    }
    fun changeSelection(owner: JSONObject) {
        val selection = owner.opt("model")
        if (selection is JSONObject && selection.str("providerID") == id) {
            if (replacement == null) owner.remove("model") else selection.put("providerID", replacement)
        } else if (selection is String && selection.startsWith("$id/")) {
            if (replacement == null) owner.remove("model") else owner.put("model", replacement + selection.removePrefix(id))
        }
    }
    changeSelection(this)
    optJSONObject("agents")?.let { agents ->
        for (name in agents.keys()) agents.optJSONObject(name)?.let(::changeSelection)
    }
}
