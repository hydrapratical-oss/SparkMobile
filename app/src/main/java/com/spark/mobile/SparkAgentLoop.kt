package com.spark.mobile

import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

object SparkAgentLoop {
    @Volatile
    var stopRequested: Boolean = false

    private val actionPattern = Regex(
        """^(please\s+|can you\s+)?(open|launch|start|tap|click|press|type|search|scroll|swipe|enable|disable|turn on|turn off|go back|go home|back|home)\b"""
    )

    private val chatSystem = """
        You are Spark, a helpful offline AI assistant running on an Android phone.
        Answer the user directly in short, clear, plain text.
        Never output JSON or button actions.
    """.trimIndent()

    private val operatorSystem = """
        You control an Android phone one action at a time.
        Use ONLY an ID listed under VALID IDS. Never guess or invent an ID.
        Reply with ONE JSON object and nothing else.
        Allowed formats:
        - Tap an item: {"op":"tap_id","id":NUMBER}
        - Type text: {"op":"type","text":"WORDS"}
        - Scroll: {"op":"scroll_down"} or {"op":"scroll_up"}
        - Navigate: {"op":"back"} or {"op":"home"}
        - Open app: {"op":"open_app","package":"PACKAGE_NAME"}
        - Wait: {"op":"wait","seconds":1}
        - Done: {"op":"done","reason":"SHORT_RESULT"}
        - Failed: {"op":"fail","reason":"WHY"}
    """.trimIndent()

    private fun isPhoneAction(goal: String): Boolean =
        actionPattern.containsMatchIn(goal.trim().lowercase())

    suspend fun runTask(goal: String, proMode: Boolean, onLog: (String) -> Unit): String {
        stopRequested = false
        val cleanGoal = goal.trim()
        if (cleanGoal.isEmpty()) return "Please type a message or command."

        if (!isPhoneAction(cleanGoal)) {
            onLog("[CHAT] Thinking...")
            val reply = OfflineBrain.chat(chatSystem, cleanGoal)
            if (reply.isBlank()) {
                val err = "[ERROR] Model returned an empty response. Reload qwen2.5-1.5b.gguf and try again."
                onLog(err)
                return err
            }
            onLog("[SPARK] $reply")
            return reply
        }

        val svc = SparkAccessibilityService.instance
            ?: return "Accessibility Service is OFF. Enable Spark Mobile in Android Accessibility Settings first."

        val maxSteps = if (proMode) 12 else 6
        var plan = ""
        if (proMode) {
            onLog("[PRO] Planning steps...")
            val rawPlan = OfflineBrain.chat(
                """Return a JSON object with a "plan" array of 2 to 4 short steps.""",
                "Goal: $cleanGoal"
            )
            plan = extractJson(rawPlan)?.optJSONArray("plan")?.let { arr ->
                (0 until arr.length()).joinToString(" -> ") { arr.optString(it) }
            }.orEmpty()
            if (plan.isNotEmpty()) onLog("[PLAN] $plan")
        }

        val history = mutableListOf<String>()
        var verdict = "Reached max steps ($maxSteps)."
        var consecutiveMissing = 0

        for (step in 1..maxSteps) {
            if (stopRequested) return "Stopped by user."
            val snap = svc.observeScreen()
            val validIds = snap.elements.take(25).joinToString(", ") { it.id.toString() }.ifEmpty { "none" }
            if (snap.elements.isEmpty()) {
                onLog("[Step $step] Screen has 0 readable items (${snap.packageName}).")
            }

            val prompt = buildString {
                appendLine("GOAL: $cleanGoal")
                if (plan.isNotEmpty()) appendLine("PLAN: $plan")
                appendLine("HISTORY: ${history.takeLast(4).joinToString(" | ").ifEmpty { "none" }}")
                appendLine("APP: ${snap.packageName}")
                appendLine("VALID IDS: $validIds")
                appendLine("SCREEN:")
                append(snap.summary.take(1600))
            }

            val raw = OfflineBrain.chat(operatorSystem, prompt)
            if (raw.isBlank()) {
                val err = "[ERROR] Model returned an empty response. Reload qwen2.5-1.5b.gguf and try again."
                onLog(err)
                return err
            }

            val json = extractJson(raw)
            if (json == null) {
                onLog("[SPARK] $raw")
                return raw
            }

            val actions = json.optJSONArray("actions") ?: JSONArray().apply {
                if (json.has("op")) put(json)
            }
            if (actions.length() == 0) {
                onLog("[SPARK] $raw")
                return raw
            }

            val stepNotes = mutableListOf<String>()
            var finished = false
            var hitMissing = false
            val elMap = snap.elements.associateBy { it.id }

            for (i in 0 until minOf(actions.length(), 4)) {
                if (stopRequested) return "Stopped by user."
                val act = actions.optJSONObject(i) ?: continue
                when (act.optString("op").lowercase()) {
                    "done" -> {
                        verdict = "DONE: ${act.optString("reason", "Task completed.")}"
                        finished = true
                        break
                    }
                    "fail" -> {
                        verdict = "FAIL: ${act.optString("reason", "Task aborted.")}"
                        finished = true
                        break
                    }
                    "tap_id" -> {
                        val id = act.optInt("id", -1)
                        val target = elMap[id]
                        if (target != null) {
                            svc.tap(target.cx, target.cy)
                            stepNotes += "tap [$id] '${target.label}'"
                        } else {
                            stepNotes += "blocked missing [$id] (valid: $validIds)"
                            hitMissing = true
                            break
                        }
                    }
                    "tap_xy" -> {
                        val x = act.optInt("x", -1)
                        val y = act.optInt("y", -1)
                        if (x in 0..snap.width && y in 0..snap.height) {
                            svc.tap(x, y)
                            stepNotes += "tap ($x,$y)"
                        }
                    }
                    "type" -> {
                        val text = act.optString("text", "")
                        svc.typeText(text)
                        stepNotes += "type '$text'"
                    }
                    "scroll_down" -> {
                        svc.swipe(snap.width / 2, (snap.height * 0.75).toInt(), snap.width / 2, (snap.height * 0.28).toInt())
                        stepNotes += "scroll_down"
                    }
                    "scroll_up" -> {
                        svc.swipe(snap.width / 2, (snap.height * 0.28).toInt(), snap.width / 2, (snap.height * 0.75).toInt())
                        stepNotes += "scroll_up"
                    }
                    "back" -> {
                        svc.pressBack()
                        stepNotes += "back"
                    }
                    "home" -> {
                        svc.pressHome()
                        stepNotes += "home"
                    }
                    "open_app" -> {
                        val pkgName = act.optString("package", "").trim()
                        if (pkgName.isNotEmpty()) {
                            svc.openApp(pkgName)
                            stepNotes += "open $pkgName"
                        }
                    }
                    "wait" -> {
                        val ms = (act.optDouble("seconds", 1.0) * 1000).toLong().coerceIn(300L, 4000L)
                        delay(ms)
                        stepNotes += "wait ${ms}ms"
                    }
                    else -> {
                        stepNotes += "ignored op '${act.optString("op")}'"
                    }
                }
                delay(400)
            }

            val line = "Step $step [${snap.packageName}]: ${stepNotes.joinToString("; ")}"
            history += line
            onLog(line)

            if (finished) break

            if (hitMissing) {
                consecutiveMissing++
                if (consecutiveMissing >= 2) {
                    verdict = "Stopped: model picked missing ID twice (valid: $validIds)."
                    onLog(verdict)
                    break
                }
            } else {
                consecutiveMissing = 0
            }

            delay(700)
        }

        if (proMode && !stopRequested) {
            onLog("[PRO] Auditing final screen...")
            val finalSnap = svc.observeScreen()
            val auditRaw = OfflineBrain.chat(
                """Return a JSON object with boolean "pass" and short string "report".""",
                buildString {
                    appendLine("GOAL: $cleanGoal")
                    appendLine("HISTORY:")
                    history.forEach { appendLine(it) }
                    appendLine("FINAL SCREEN:")
                    append(finalSnap.summary.take(1400))
                }
            )
            val audit = extractJson(auditRaw)
            val badge = if (audit?.optBoolean("pass", false) == true) "PASS" else "FAIL"
            val result = "[PRO $badge] ${audit?.optString("report").orEmpty().ifEmpty { verdict }}"
            onLog(result)
            return result
        }

        val result = "[FLASH] $verdict"
        onLog(result)
        return result
    }

    private fun extractJson(raw: String): JSONObject? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start == -1 || end <= start) return null
        return runCatching { JSONObject(raw.substring(start, end + 1)) }.getOrNull()
    }
}
