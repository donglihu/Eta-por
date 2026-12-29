package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.runtime.AgentRunController
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import org.json.JSONException
import org.json.JSONObject

/**
 * 解析一帧 SSE data。坏包（截断、网关插入的非 JSON 行等）不是编程错误：
 * 收敛为可重试的流中断，交给 Loop 的重试预算，而不是以未分类 JSONException 整轮失败。
 */
internal fun parseProviderSseObject(payload: String): JSONObject = try {
    JSONObject(payload)
} catch (error: JSONException) {
    throw AgentModelFailure.incompleteStream("模型接口 SSE 数据格式无效，流已中断。", error)
}

/** 只处理 SSE 分帧；各协议自行解释事件并在终态返回 false，不等待服务端关闭连接。 */
internal fun readProviderSse(
    stream: InputStream,
    runController: AgentRunController,
    onEvent: (event: String, data: String) -> Boolean,
) {
    var event = ""
    val dataLines = mutableListOf<String>()

    fun dispatch(): Boolean {
        val name = event
        val payload = dataLines.joinToString("\n")
        event = ""
        dataLines.clear()
        if (payload.isBlank()) return true
        runController.throwIfCancelled()
        return onEvent(name, payload)
    }

    BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
        while (true) {
            runController.throwIfCancelled()
            val line = reader.readLine()
            if (line == null) {
                dispatch()
                break
            }
            when {
                line.isEmpty() -> if (!dispatch()) break
                line.startsWith("event:") -> event = line.removePrefix("event:").trim()
                line.startsWith("data:") -> dataLines += line.removePrefix("data:").removePrefix(" ")
            }
        }
    }
}
