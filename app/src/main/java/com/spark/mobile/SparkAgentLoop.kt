package com.spark.mobile

import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

object SparkAgentLoop {
    @Volatile
    var stopRequested: Boolean = false

    private val operatorSystem = """
        You are Spark Mobile Operator. Control Android using numbered UI elements.
        Emit an ACTION BURST (1 to 4 actions) as strict JSON:
        {"thought":"short","actions":[{"op":"tap_id","id":3},{"op":"type","text":"hello"}]}
        Valid ops: tap_id(id), tap_xy(x,y), type(text), scroll_down, scroll_up, back, home, open_app(package), wait(seconds), done(reason), fail(reason).
        Output JSON only.
    """.trimIndent()

    suspend fun runTask(goal: String, proMode: Boolean, onLog: (String) -> Unit): String {
        stopRequested = false
        val svc = SparkAccessibilityService.instance
            ?: return "Accessibility Service is OFF. Enable Spark Mobile in Android Accessibility Settings first."

        val maxSteps = if (proMode) 14 else 8
        var plan = ""
        if (proMode) {
            onLog("[PRO] Planning steps...")
            val rawPlan = OfflineBrain.chat(
                """Return strict JSON: {"plan":["step 1","step 2"]}""",
                buildString {
                    appendLine("Goal: $goal")
                    append("Write a 3-5 step Android UI plan.")
                }
            )
            plan = extractJson(rawPlan)?.optJSONArray("plan")?.let { arr ->
                (0 until arr.length()).joinToString(" -> ") { arr.optString(it) }
            }.orEmpty()
            if (plan.isNotEmpty()) onLog("[PLAN] $plan")
        }

        val history = mutableListOf<String>()
        var verdict = "Reached max steps ($maxSteps)."

        for (step in 1..maxSteps) {
            if (stopRequested) return "Stopped by user."
            val snap = svc.observeScreen()
            val prompt = buildString {
                appendLine("GOAL: $goal")
                if (plan.isNotEmpty()) appendLine("PLAN: $plan")
                appendLine("HISTORY: ${history.takeLast(4).joinToString(" | ").ifEmpty { "(start)" }}")
                appendLine("SCREEN (Step $step/$maxSteps):")
                append(snap.summary.take(1800))
            }

          val raw = OfflineBrain.chat(operatorSystem, prompt)
         if (raw.isBlank()) {
             return "[ERROR] Model returned an empty response. Reload qwen2.5-1.5b.gguf and try again."
         }
         val json = extractJson(raw)
         val actions = json?.optJSONArray("actions") ?: JSONArray()
         if (actions.length() == 0) {
             return "[REPLY] $raw"
         }

            val stepNotes = mutableListOf<String>()
            var finished = false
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
                            stepNotes += "blocked missing [$id]"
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
                }
                delay(400)
            }

            val line = "Step $step [${snap.packageName}]: ${stepNotes.joinToString("; ")}"
            history += line
            onLog(line)
            if (finished) break
            delay(700)
        }

        if (proMode && !stopRequested) {
            onLog("[PRO] Auditing final screen...")
            val finalSnap = svc.observeScreen()
            val auditRaw = OfflineBrain.chat(
                """Return strict JSON: {"pass":true,"report":"1 sentence"}""",
                buildString {
                    appendLine("GOAL: $goal")
                    appendLine("HISTORY:")
                    history.forEach { appendLine(it) }
                    appendLine("FINAL SCREEN:")
                    append(finalSnap.summary.take(1400))
                }
            )
            val audit = extractJson(auditRaw)
            val badge = if (audit?.optBoolean("pass", false) == true) "PASS" else "FAIL"
            return "[PRO $badge] ${audit?.optString("report").orEmpty().ifEmpty { verdict }}"
        }

        return "[FLASH] $verdict"
    }

    private fun extractJson(raw: String): JSONObject? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start == -1 || end <= start) return null
        return runCatching { JSONObject(raw.substring(start, end + 1)) }.getOrNull()
    }
}
