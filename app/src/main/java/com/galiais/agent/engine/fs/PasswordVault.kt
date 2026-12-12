package com.galiais.agent.engine.fs

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class PasswordVault(private val storageFile: File) {
    private val initial = if (storageFile.exists()) JSONObject(storageFile.readText()) else JSONObject()
    private val state = MutableStateFlow(initial.optJSONArray("passwords")?.let { array ->
        List(array.length()) { array.getString(it) }.distinct()
    }.orEmpty())
    val passwords = state.asStateFlow()

    @Volatile
    var lastMatchedPassword: String? = if (initial.isNull("lastMatchedPassword")) null
        else initial.getString("lastMatchedPassword")
        private set

    @Synchronized
    fun add(pw: String) {
        if (pw.isNotEmpty() && pw !in state.value) save(state.value + pw, lastMatchedPassword)
    }

    @Synchronized
    fun remove(pw: String) = save(state.value - pw, lastMatchedPassword?.takeUnless { it == pw })

    @Synchronized
    fun move(from: Int, to: Int) {
        val list = state.value.toMutableList()
        require(from in list.indices && to in list.indices)
        list.add(to, list.removeAt(from))
        save(list, lastMatchedPassword)
    }

    @Synchronized
    fun recordMatch(pw: String) {
        require(pw.isNotEmpty())
        save(if (pw in state.value) state.value else state.value + pw, pw)
    }

    private fun save(list: List<String>, matched: String?) {
        val obj = JSONObject().put("passwords", JSONArray(list)).put("lastMatchedPassword", matched)
        writeFsAtomically(storageFile) { it.writeText(obj.toString()) }
        lastMatchedPassword = matched
        state.value = list
    }
}
