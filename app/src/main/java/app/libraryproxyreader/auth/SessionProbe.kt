package app.libraryproxyreader.auth

import app.libraryproxyreader.util.UrlUtils
import org.json.JSONObject
import java.net.URI

/**
 * Reads one HTTP response of the session check. O'Reilly's search API answers 401 to anyone who
 * isn't signed in, and an expired library proxy redirects to its own login page instead.
 */
object SessionProbe {

    /** From the probe, SIGNED_OUT is only a suspicion until [SessionConfirmer] agrees. */
    enum class Status { SIGNED_IN, SIGNED_OUT, UNKNOWN }

    /** Either a final [status], or the URL to [follow] next. */
    data class Step(val status: Status? = null, val follow: String? = null)

    fun read(url: String, code: Int, location: String?, body: () -> String): Step = when (code) {
        in 300..399 -> redirect(url, location)
        401 -> Step(Status.SIGNED_OUT)
        in 200..299 -> Step(if (hasResults(body())) Status.SIGNED_IN else Status.SIGNED_OUT)
        // 403, 429 and 5xx can be bot protection or an outage: never sign the user out for those.
        else -> Step(Status.UNKNOWN)
    }

    private fun redirect(url: String, location: String?): Step {
        val target = location?.let { runCatching { URI(url).resolve(it) }.getOrNull() }
            ?: return Step(Status.UNKNOWN)
        // No host means java.net.URI could not parse it (e.g. an underscore): can't tell.
        val host = target.host ?: return Step(Status.UNKNOWN)
        val path = target.path.orEmpty().lowercase()
        val leftOreilly = !UrlUtils.isOreillyHost(host)
        return if (leftOreilly || "/login" in path || "temporary-access" in path) {
            Step(Status.SIGNED_OUT)
        } else {
            Step(follow = target.toString())
        }
    }

    private fun hasResults(body: String): Boolean =
        runCatching { JSONObject(body).optJSONArray("results") != null }.getOrDefault(false)
}
