/* Added for AEmulator-Plus-MCP, 2026-12-07: long operations (firmware import, archive export) get an id and run off
 * the request thread, so a model is not left waiting on a ten-minute import. GPL-3.0; see NOTICE.md. */
package app.aemu.mcp

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class McpJob(val id: String, val kind: String, val title: String) {
    @Volatile var state: String = "running"          // running | done | error
    @Volatile var progress: Float = -1f
    @Volatile var message: String = ""
    @Volatile var result: JSONObject? = null
    @Volatile var error: String? = null
    val startedAt: Long = System.currentTimeMillis()
    @Volatile var finishedAt: Long = 0

    fun json(): JSONObject {
        val j = JSONObject()
            .put("id", id).put("kind", kind).put("title", title).put("state", state)
            .put("progress", if (progress < 0) JSONObject.NULL else progress.toDouble())
            .put("message", message)
            .put("startedAt", startedAt)
            .put("finishedAt", finishedAt)
        result?.let { j.put("result", it) }
        error?.let { j.put("error", it) }
        return j
    }
}

object McpJobs {
    private val jobs = ConcurrentHashMap<String, McpJob>()
    private val seq = AtomicInteger(0)
    // one at a time: an import and an export of the same machine must never overlap
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "mcp-jobs").apply { isDaemon = true } }

    fun submit(kind: String, title: String, block: (McpJob) -> JSONObject): McpJob {
        val id = "j" + System.currentTimeMillis().toString(36) + "-" + seq.incrementAndGet()
        val job = McpJob(id, kind, title)
        jobs[id] = job
        worker.execute {
            try {
                job.result = block(job)
                job.state = "done"
                job.progress = 1f
            } catch (t: Throwable) {
                job.state = "error"
                job.error = "${t.javaClass.simpleName}: ${t.message ?: "failed"}"
            } finally {
                job.finishedAt = System.currentTimeMillis()
                // keep the table small: the last 40 operations are plenty
                if (jobs.size > 40) jobs.entries.sortedBy { it.value.startedAt }.take(jobs.size - 40).forEach { jobs.remove(it.key) }
            }
        }
        return job
    }

    fun get(id: String): McpJob? = jobs[id]

    fun list(): List<McpJob> = jobs.values.sortedByDescending { it.startedAt }

    fun array(): JSONArray = JSONArray(list().map { it.json() })
}
