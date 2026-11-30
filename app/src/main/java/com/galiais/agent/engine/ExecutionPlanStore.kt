package com.galiais.agent.engine

import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** Provider histories do not consistently retain progress events. Keep final snapshots locally. */
internal class ExecutionPlanStore(private val directory: File) {
    private fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }
    private fun conversation(key: ConversationKey) = File(directory, hash(key.route))
    private fun file(key: ConversationKey, id: String) = File(conversation(key), "${hash(id)}.json")

    fun restore(key: ConversationKey, message: TimelineItem.UserMessage): TimelineItem.UserMessage {
        if (message.executionPlan != null) return message
        val output = runCatching {
            val json = JSONObject(file(key, message.id).readText())
            ExecutionPlanOutput(parsePlanSteps(json.getJSONArray("steps")), json.str("explanation"))
        }.getOrNull()?.takeIf { it.steps.isNotEmpty() } ?: return message
        return message.copy(executionPlan = output)
    }

    fun save(key: ConversationKey, message: TimelineItem.UserMessage) {
        val output = message.executionPlan ?: return
        val json = JSONObject().put("explanation", output.explanation).put("steps", JSONArray().apply {
            output.steps.forEach { step -> put(JSONObject().put("step", step.step).put("status", step.status)
                .put("id", step.id).put("activeForm", step.activeForm).put("priority", step.priority)) }
        })
        val target = file(key, message.id)
        check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs()) { "Unable to create execution history directory" }
        val temporary = File.createTempFile("plan-", ".tmp", target.parentFile)
        try {
            temporary.outputStream().use { it.write(json.toString().toByteArray()); it.fd.sync() }
            check(temporary.renameTo(target)) { "Unable to save execution history" }
        } finally { temporary.delete() }
    }

    fun delete(key: ConversationKey) { conversation(key).deleteRecursively() }
}
