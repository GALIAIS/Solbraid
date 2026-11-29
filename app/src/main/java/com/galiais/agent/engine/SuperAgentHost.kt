package com.galiais.agent.engine

import android.util.Log
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

/** The coordinator uses the same engine adapters as chat; this boundary also permits lifecycle tests. */
internal interface SuperAgentHost {
    val settingsState: StateFlow<SettingsState>
    val snapshot: StateFlow<RuntimeSnapshot>
    val requests: StateFlow<List<PendingRequest>>
    val conversations: StateFlow<Map<ConversationKey, ConversationState>>
    val hubAvailable: Boolean
    suspend fun hubRequest(method: String, params: JSONObject, timeoutMs: Long): JSONObject
    suspend fun create(engine: EngineKind, cwd: String, options: CreateOptions): ConversationKey
    suspend fun runTask(key: ConversationKey, prompt: String): String
    suspend fun interrupt(key: ConversationKey)
    suspend fun setEffort(key: ConversationKey, effort: String)
    fun title(key: ConversationKey, title: String)
    fun trust(cwd: String)
    fun untrust(cwd: String)
    fun notify(message: String)
    fun warn(message: String, error: Exception)
    fun state(key: ConversationKey): ConversationState? = conversations.value[key]
}

internal class RepositorySuperAgentHost(
    private val repo: ConversationRepository,
    private val runtime: RuntimeClient,
    private val settings: AppSettings,
) : SuperAgentHost {
    override val settingsState get() = settings.state
    override val snapshot get() = runtime.snapshot
    override val requests get() = repo.requests
    override val conversations get() = repo.conversations
    override val hubAvailable get() = runtime.hubAvailable
    override suspend fun hubRequest(method: String, params: JSONObject, timeoutMs: Long) = runtime.hubRequest(method, params, timeoutMs = timeoutMs)
    override suspend fun create(engine: EngineKind, cwd: String, options: CreateOptions) = repo.create(engine, cwd, options)
    override suspend fun runTask(key: ConversationKey, prompt: String): String {
        ensureLoaded(key)
        return repo.adapter(key.engine).runTask(key, prompt)
    }
    override suspend fun interrupt(key: ConversationKey) = repo.adapter(key.engine).interrupt(key)
    private suspend fun ensureLoaded(key: ConversationKey) {
        if (repo.state(key)?.loaded != true) repo.withEngineOperation(key.engine.id) { repo.adapter(key.engine).load(key) }
    }
    override suspend fun setEffort(key: ConversationKey, effort: String) {
        ensureLoaded(key)
        repo.adapter(key.engine).setEffort(key, effort)
    }
    override fun title(key: ConversationKey, title: String) { repo.update(key) { it.copy(summary = it.summary.copy(title = title)) } }
    override fun trust(cwd: String) = settings.trust(cwd)
    override fun untrust(cwd: String) = settings.untrust(cwd)
    override fun notify(message: String) = repo.notify(message)
    override fun warn(message: String, error: Exception) { Log.w("GALIAIS", message, error) }
}
