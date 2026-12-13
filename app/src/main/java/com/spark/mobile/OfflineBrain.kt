package com.spark.mobile

import com.llamatik.library.platform.LlamaBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

object OfflineBrain {
    private val lock = Mutex()
    @Volatile
    var loadedModelName: String? = null
        private set

    suspend fun loadModel(file: File): Result<String> = withContext(Dispatchers.IO) {
        lock.withLock {
            runCatching {
                require(file.isFile && file.length() > 1_000_000L) {
                    "Invalid GGUF model file: ${file.name}"
                }
                LlamaBridge.initGenerateModel(file.absolutePath)
                loadedModelName = file.name
                file.name
            }
        }
    }

    suspend fun chat(system: String, user: String): String = withContext(Dispatchers.IO) {
        lock.withLock {
            check(loadedModelName != null) { "No offline GGUF model loaded." }
            val prompt = buildString {
                appendLine("<|im_start|>system")
                appendLine(system.trim())
                appendLine("<|im_end|>")
                appendLine("<|im_start|>user")
                appendLine(user.trim())
                appendLine("<|im_end|>")
                appendLine("<|im_start|>assistant")
            }
            LlamaBridge.generate(prompt)
                .substringBefore("<|im_end|>")
                .trim()
        }
    }
}
