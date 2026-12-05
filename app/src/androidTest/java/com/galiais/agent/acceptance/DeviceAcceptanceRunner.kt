package com.galiais.agent.acceptance

import android.app.Application
import android.os.Build
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnitRunner
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

class DeviceAcceptanceRunner : AndroidJUnitRunner() {
    // Tests drive the real adapters with protocol fixtures and must not boot a Linux runtime.
    override fun callApplicationOnCreate(app: Application) {
        if (InstrumentationRegistry.getArguments().getString("liveRuntime") == "true") super.callApplicationOnCreate(app)
    }

    override fun finish(resultCode: Int, results: Bundle) {
        val report = JSONObject().put("resultCode", resultCode)
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("android", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT)
        for (key in results.keySet()) report.put(key, results.get(key)?.toString())
        DeviceEvidence.write("result.json", report.toString(2).toByteArray(), "application/json")
        super.finish(resultCode, results)
    }
}

object DeviceEvidence {
    fun write(name: String, bytes: ByteArray, mime: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val dir = File(instrumentation.targetContext.getExternalFilesDir(null), "device-acceptance").apply { mkdirs() }
        File(dir, name).writeBytes(bytes)
        val endpoint = InstrumentationRegistry.getArguments().getString("reportUrl").orEmpty()
        if (endpoint.isBlank()) return
        runCatching {
            val connection = URL("$endpoint/$name").openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.connectTimeout = 5000
                connection.readTimeout = 5000
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", mime)
                connection.outputStream.use { it.write(bytes) }
                check(connection.responseCode == 200)
            } finally { connection.disconnect() }
        }
    }
}
