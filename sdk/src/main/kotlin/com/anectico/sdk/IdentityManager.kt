package com.anectico.sdk

internal class IdentityManager(
    private val store: KeyValueStore,
    private val newId: () -> String = Ids::uuid,
) {
    private var anonId: String
    private var distinctId: String
    private val groups = LinkedHashMap<String, String>()

    init {
        anonId = loadOrCreateAnonId()
        distinctId = anonId
    }

    @Synchronized
    fun getDistinctId(): String = distinctId

    @Synchronized
    fun getAnonId(): String = anonId

    @Synchronized
    fun identify(distinctId: String) {
        if (distinctId.isNotEmpty()) {
            if (distinctId != this.distinctId) groups.clear()
            this.distinctId = distinctId
        }
    }

    @Synchronized
    fun group(
        groupType: String,
        groupKey: String,
    ) {
        if (groupType.isNotEmpty() && groupKey.isNotEmpty()) {
            groups[groupType] = groupKey
        }
    }

    @Synchronized
    fun getGroups(): Map<String, String> = LinkedHashMap(groups)

    @Synchronized
    fun reset() {
        anonId = newId()
        store.putString(ANON_KEY, anonId)
        distinctId = anonId
        groups.clear()
    }

    private fun loadOrCreateAnonId(): String {
        store.getString(ANON_KEY)?.takeIf { it.isNotBlank() }?.let { return it }
        val id = newId()
        store.putString(ANON_KEY, id)
        return id
    }

    companion object {
        const val ANON_KEY = "anectico_anon_id"
    }
}
