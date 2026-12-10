package com.alk.simswitch

import android.content.res.Resources
import android.net.Network
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.IOException
import java.io.OutputStreamWriter
import java.net.CookieHandler
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets

class AlkApi(
    private val baseUrl: String,
    private val password: String,
    private val network: Network? = null,
    private val res: Resources
) {
    enum class SimTarget(val cardSwitchValue: Int) {
        EXTERNAL(0),
        INTERNAL(1)
    }

    enum class StepId { LOGIN, SWITCH_CARD, RF_OFF, RF_ON }

    enum class StepState { PENDING, RUNNING, OK, FAIL, SKIPPED }

    data class StepResult(
        val id: StepId,
        val state: StepState,
        val detail: String = ""
    )

    enum class FailKind { BAD_PASSWORD, UNREACHABLE, AT_FAILED, UNKNOWN }

    sealed class Outcome {
        data class Success(val steps: List<StepResult>, val target: SimTarget) : Outcome()
        data class Failure(
            val kind: FailKind,
            val steps: List<StepResult>,
            val target: SimTarget,
            val message: String? = null
        ) : Outcome()
    }

    suspend fun switchSim(
        target: SimTarget,
        onLog: (String) -> Unit,
        onSteps: (List<StepResult>) -> Unit
    ): Outcome = withContext(Dispatchers.IO) {
        ensureCookies()
        val steps = mutableListOf(
            StepResult(StepId.LOGIN, StepState.PENDING),
            StepResult(StepId.SWITCH_CARD, StepState.PENDING),
            StepResult(StepId.RF_OFF, StepState.PENDING),
            StepResult(StepId.RF_ON, StepState.PENDING)
        )

        fun publish() = onSteps(steps.toList())

        fun mark(id: StepId, state: StepState, detail: String = "") {
            val i = steps.indexOfFirst { it.id == id }
            if (i >= 0) steps[i] = StepResult(id, state, detail)
            publish()
        }

        fun skipRemaining(fromExclusive: StepId) {
            val order = StepId.entries
            val start = order.indexOf(fromExclusive) + 1
            for (i in start until order.size) {
                mark(order[i], StepState.SKIPPED)
            }
        }

        val root = baseUrl.trimEnd('/')
        val switchCmd = "ZCARDSWITCH=${target.cardSwitchValue}"
        val switchLabel = if (target == SimTarget.EXTERNAL) {
            res.getString(R.string.log_label_switch_ext)
        } else {
            res.getString(R.string.log_label_switch_int)
        }

        onLog(res.getString(R.string.log_step_login))
        mark(StepId.LOGIN, StepState.RUNNING)
        val login = try {
            val b64 = Base64.encodeToString(
                password.toByteArray(StandardCharsets.UTF_8),
                Base64.NO_WRAP
            )
            post(root, "isTest=false&goformId=LOGIN&password=$b64")
        } catch (e: Exception) {
            val detail = e.message ?: e.javaClass.simpleName
            onLog(res.getString(R.string.log_fail, detail))
            mark(StepId.LOGIN, StepState.FAIL, detail)
            skipRemaining(StepId.LOGIN)
            return@withContext Outcome.Failure(FailKind.UNREACHABLE, steps.toList(), target, detail)
        }

        onLog(res.getString(R.string.log_http, login.code, login.body))
        val loginOk = login.code == 200 &&
            Regex("\"result\"\\s*:\\s*\"0\"").containsMatchIn(login.body)
        if (!loginOk) {
            mark(StepId.LOGIN, StepState.FAIL, "HTTP ${login.code} ${login.body}")
            skipRemaining(StepId.LOGIN)
            onLog(res.getString(R.string.log_login_fail))
            val kind = when {
                isUnreachable(login) -> FailKind.UNREACHABLE
                login.code == 200 -> FailKind.BAD_PASSWORD
                else -> FailKind.UNREACHABLE
            }
            return@withContext Outcome.Failure(kind, steps.toList(), target)
        }
        mark(StepId.LOGIN, StepState.OK, "HTTP ${login.code}")
        onLog(res.getString(R.string.log_login_ok))

        val ats = listOf(
            Quad(StepId.SWITCH_CARD, switchCmd, switchLabel, 1000L),
            Quad(StepId.RF_OFF, "CFUN=0", res.getString(R.string.log_label_rf_off), 2000L),
            Quad(StepId.RF_ON, "CFUN=1", res.getString(R.string.log_label_rf_on), 3000L)
        )

        ats.forEachIndexed { index, item ->
            onLog(res.getString(R.string.log_step_n, index + 2, item.label))
            onLog(res.getString(R.string.log_send_at, item.cmd))
            mark(item.stepId, StepState.RUNNING)
            val resp = try {
                val enc = URLEncoder.encode(item.cmd, "UTF-8")
                post(root, "isTest=false&goformId=ALK_EXC_AT_CMD1&AT_CMD1=$enc")
            } catch (e: Exception) {
                val detail = e.message ?: e.javaClass.simpleName
                onLog(res.getString(R.string.log_fail, detail))
                mark(item.stepId, StepState.FAIL, detail)
                skipRemaining(item.stepId)
                return@withContext Outcome.Failure(FailKind.UNREACHABLE, steps.toList(), target, detail)
            }
            onLog(res.getString(R.string.log_http, resp.code, resp.body))
            val ok = resp.code == 200 && resp.body.contains("success")
            if (!ok) {
                mark(item.stepId, StepState.FAIL, "HTTP ${resp.code} ${resp.body}")
                skipRemaining(item.stepId)
                onLog(res.getString(R.string.log_cmd_fail))
                return@withContext Outcome.Failure(FailKind.AT_FAILED, steps.toList(), target)
            }
            mark(item.stepId, StepState.OK, "HTTP ${resp.code}")
            onLog(res.getString(R.string.log_done_step))
            delay(item.waitMs)
        }

        onLog(res.getString(R.string.log_all_done))
        Outcome.Success(steps.toList(), target)
    }

    suspend fun probeReachable(): Boolean = withContext(Dispatchers.IO) {
        try {
            val root = baseUrl.trimEnd('/')
            val url = URL("$root/reqproc/proc_get?isTest=false&cmd=Language")
            val conn = open(url).apply {
                requestMethod = "GET"
                connectTimeout = 2500
                readTimeout = 2500
                instanceFollowRedirects = true
            }
            try {
                val code = conn.responseCode
                val text = conn.inputStream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
                code == 200 && text.contains("Language", ignoreCase = true)
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            false
        }
    }

    private data class Quad(
        val stepId: StepId,
        val cmd: String,
        val label: String,
        val waitMs: Long
    )

    private data class HttpResult(val code: Int, val body: String)

    private fun isUnreachable(login: HttpResult): Boolean =
        login.code == 0 || login.code >= 500 || login.body.isBlank()

    private fun open(url: URL): HttpURLConnection =
        (network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection

    private fun post(root: String, body: String): HttpResult {
        val url = URL("$root/reqproc/proc_post")
        val conn = open(url).apply {
            requestMethod = "POST"
            connectTimeout = 8000
            readTimeout = 15000
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            setRequestProperty("X-Requested-With", "XMLHttpRequest")
            instanceFollowRedirects = true
        }
        try {
            OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write(body) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use(BufferedReader::readText).orEmpty().trim()
            return HttpResult(code, text)
        } catch (e: UnknownHostException) {
            throw IOException(e.message ?: "Unknown host", e)
        } catch (e: SocketTimeoutException) {
            throw IOException(e.message ?: "Timeout", e)
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        @Volatile
        private var cookiesReady = false

        fun ensureCookies() {
            if (cookiesReady) return
            synchronized(this) {
                if (!cookiesReady) {
                    CookieHandler.setDefault(CookieManager(null, CookiePolicy.ACCEPT_ALL))
                    cookiesReady = true
                }
            }
        }
    }
}
